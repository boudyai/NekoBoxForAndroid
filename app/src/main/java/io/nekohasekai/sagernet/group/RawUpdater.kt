package io.nekohasekai.sagernet.group

import android.annotation.SuppressLint
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.*
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.http.HttpBean
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.fmt.tuic.TuicBean
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.isTLS
import io.nekohasekai.sagernet.fmt.v2ray.setTLS
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import io.nekohasekai.sagernet.ktx.*
import libcore.Libcore
import moe.matsuri.nb4a.Protocols
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import moe.matsuri.nb4a.utils.Util
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.YAMLException
import org.yaml.snakeyaml.nodes.Tag
import androidx.core.net.toUri

@Suppress("EXPERIMENTAL_API_USAGE")
object RawUpdater : GroupUpdater() {

    private const val XRAY_FALLBACK_USER_AGENT = "v2rayNG/1.9.30"
    private val UA_SENSITIVE_HTTP_STATUSES = Regex("""\bHTTP\s+(400|403|406|418|451)\b""")

    internal fun shouldRetryWithFallbackUa(primaryError: Throwable?): Boolean {
        if (primaryError == null) return true // HTTP 200 returned HTML or unparseable format
        val msg = primaryError.message ?: return false
        return UA_SENSITIVE_HTTP_STATUSES.containsMatchIn(msg)
    }

    private data class FetchedSubscription(
        val content: String,
        val userinfo: String?,
        val profileTitle: String?,
        val contentDisposition: String?,
        val updateIntervalHours: Int?,
    )

    private fun fetchSubscriptionHttp(
        url: String,
        subscription: SubscriptionBean,
        byUser: Boolean,
        userAgent: String,
    ): FetchedSubscription {
        val client = Libcore.newHttpClient().apply {
            if (subscription.updateWhenConnectedOnly && (!byUser || DataStore.serviceState.connected)) {
                strictSocks5(DataStore.mixedPort)
            } else {
                trySocks5(DataStore.mixedPort)
                tryH3Direct()
            }
            when (DataStore.appTLSVersion) {
                "1.3" -> restrictedTLS()
            }
        }
        return try {
            val response = client.newRequest().apply {
                if (DataStore.allowInsecureOnRequest) {
                    allowInsecure()
                }
                setURL(url)
                setUserAgent(userAgent)
            }.execute()
            FetchedSubscription(
                content = Util.getStringBox(response.contentString),
                userinfo = Util.getStringBox(response.getHeader("Subscription-Userinfo")).takeIf { it.isNotBlank() },
                profileTitle = SubscriptionLinkParser.decodeHeaderValue(
                    Util.getStringBox(response.getHeader("Profile-Title"))
                ),
                contentDisposition = Util.getStringBox(response.getHeader("content-disposition")).takeIf { it.isNotBlank() },
                updateIntervalHours = SubscriptionLinkParser.parseUpdateIntervalHours(
                    Util.getStringBox(response.getHeader("Profile-Update-Interval"))
                ),
            )
        } finally {
            runCatching { client.close() }
        }
    }

    @SuppressLint("Recycle")
    override suspend fun doUpdate(
        proxyGroup: ProxyGroup,
        subscription: SubscriptionBean,
        userInterface: GroupManager.Interface?,
        byUser: Boolean
    ) {

        val rawLink = subscription.link ?: ""
        val link = SubscriptionLinkParser.unwrapSubscriptionUrl(rawLink)
        if (link != rawLink && SubscriptionLinkParser.isAllowedSubscriptionUrl(link)) {
            subscription.link = link
        }

        var proxies: List<AbstractBean>
        if (link.startsWith("content://")) {
            val contentText = app.contentResolver.openInputStream(link.toUri())
                ?.bufferedReader()
                ?.readText()

            val parsed = contentText?.let { parseRawWithMeta(it) }
            proxies = parsed?.first
                ?: error(app.getString(R.string.no_proxies_found_in_subscription))
            applySubscriptionMetadata(proxyGroup, subscription, parsed.second, null)
        } else {
            io.nekohasekai.sagernet.SagerNet.ensureCoreInitialized()
            val hasCustomUa = !subscription.customUserAgent.isNullOrBlank()
            val primaryUa = subscription.customUserAgent.takeIf { !it.isNullOrBlank() } ?: USER_AGENT

            var fetched: FetchedSubscription? = null
            var parsed: Pair<List<AbstractBean>, InlineSubscriptionMeta>? = null
            var primaryError: Throwable? = null

            try {
                fetched = fetchSubscriptionHttp(link, subscription, byUser, primaryUa)
                parsed = try {
                    parseRawWithMeta(fetched.content)
                } catch (_: SubscriptionFoundException) {
                    // HTML dashboards may embed http(s):// or wrapper deep links; treat as unparseable
                    // so the Xray fallback User-Agent retry can fetch the real subscription payload.
                    null
                }
            } catch (e: Throwable) {
                primaryError = e
            }

            // If default UA returned HTTP 200 with unparseable/HTML body or a UA-sensitive 4xx rejection,
            // retry once with an Xray-compatible User-Agent (never retry on offline/DNS/TLS/timeout/5xx).
            if (parsed == null && !hasCustomUa && shouldRetryWithFallbackUa(primaryError)) {
                Logs.i("Primary subscription fetch yielded no proxies; retrying with Xray-compatible User-Agent")
                try {
                    val fallbackFetched = fetchSubscriptionHttp(link, subscription, byUser, XRAY_FALLBACK_USER_AGENT)
                    val fallbackParsed = try {
                        parseRawWithMeta(fallbackFetched.content)
                    } catch (_: SubscriptionFoundException) {
                        null
                    }
                    if (fallbackParsed != null) {
                        fetched = fallbackFetched
                        parsed = fallbackParsed
                        primaryError = null
                    }
                } catch (e: Throwable) {
                    Logs.w("Fallback Xray UA fetch also failed", e)
                }
            }

            if (parsed == null) {
                if (primaryError != null) throw primaryError
                error(app.getString(R.string.no_proxies_found))
            }

            proxies = parsed.first
            applySubscriptionMetadata(proxyGroup, subscription, parsed.second, fetched)
        }

        val proxiesMap = LinkedHashMap<String, AbstractBean>()
        for (proxy in proxies) {
            var index = 0
            var name = proxy.displayName()
            while (proxiesMap.containsKey(name)) {
                println("Exists name: $name")
                index++
                name = name.replace(" (${index - 1})", "")
                name = "$name ($index)"
                proxy.name = name
            }
            proxiesMap[proxy.displayName()] = proxy
        }
        proxies = proxiesMap.values.toList()

        if (subscription.forceResolve) forceResolve(proxies, proxyGroup.id)

        val exists = SagerDatabase.proxyDao.getByGroup(proxyGroup.id)
        val duplicate = ArrayList<String>()
        if (subscription.deduplication) {
            Logs.d("Before deduplication: ${proxies.size}")
            val uniqueProxies = LinkedHashSet<Protocols.Deduplication>()
            val uniqueNames = HashMap<Protocols.Deduplication, String>()
            for (_proxy in proxies) {
                val proxy = Protocols.Deduplication(_proxy, _proxy.javaClass.toString())
                if (!uniqueProxies.add(proxy)) {
                    val index = uniqueProxies.indexOf(proxy)
                    if (uniqueNames.containsKey(proxy)) {
                        val name = uniqueNames[proxy]!!.replace(" ($index)", "")
                        if (name.isNotBlank()) {
                            duplicate.add("$name ($index)")
                            uniqueNames[proxy] = ""
                        }
                    }
                    duplicate.add(_proxy.displayName() + " ($index)")
                } else {
                    uniqueNames[proxy] = _proxy.displayName()
                }
            }
            uniqueProxies.retainAll(uniqueNames.keys)
            proxies = uniqueProxies.toList().map { it.bean }
        }

        Logs.d("New profiles: ${proxies.size}")

        val nameMap = proxies.associateBy { bean ->
            bean.displayName()
        }

        Logs.d("Unique profiles: ${nameMap.size}")

        val toDelete = ArrayList<ProxyEntity>()
        val toReplace = exists.mapNotNull { entity ->
            val name = entity.displayName()
            if (nameMap.contains(name)) name to entity else let {
                toDelete.add(entity)
                null
            }
        }.toMap()

        Logs.d("toDelete profiles: ${toDelete.size}")
        Logs.d("toReplace profiles: ${toReplace.size}")

        val toInsert = ArrayList<ProxyEntity>()
        val toUpdate = ArrayList<ProxyEntity>()
        val added = mutableListOf<String>()
        val updated = mutableMapOf<String, String>()
        val deleted = toDelete.map { it.displayName() }

        var userOrder = 1L
        var changed = toDelete.size
        for ((name, bean) in nameMap.entries) {
            if (toReplace.contains(name)) {
                val entity = toReplace[name]!!
                val existsBean = entity.requireBean()
                preserveUserOverrides(existsBean, bean)
                when {
                    existsBean != bean -> {
                        changed++
                        entity.putBean(bean)
                        entity.userOrder = userOrder
                        toUpdate.add(entity)
                        updated[entity.displayName()] = name

                        Logs.d("Updated profile: $name")
                    }

                    entity.userOrder != userOrder -> {
                        entity.putBean(bean)
                        entity.userOrder = userOrder
                        toUpdate.add(entity)

                        Logs.d("Reordered profile: $name")
                    }

                    else -> {
                        Logs.d("Ignored profile: $name")
                    }
                }
            } else {
                changed++
                toInsert.add(
                    ProxyEntity(
                        groupId = proxyGroup.id, userOrder = userOrder
                    ).apply {
                        putBean(bean)
                    }
                )
                added.add(name)
                Logs.d("Inserted profile: $name")
            }
            userOrder++
        }

        SagerDatabase.instance.runInTransaction {
            if (toInsert.isNotEmpty()) {
                SagerDatabase.proxyDao.insert(toInsert)
            }
            if (toUpdate.isNotEmpty()) {
                SagerDatabase.proxyDao.updateProxy(toUpdate).also {
                    Logs.d("Updated profiles: $it")
                }
            }
            if (toDelete.isNotEmpty()) {
                SagerDatabase.proxyDao.deleteProxy(toDelete).also {
                    Logs.d("Deleted profiles: $it")
                }
            }
        }

        val existCount = SagerDatabase.proxyDao.countByGroup(proxyGroup.id).toInt()

        if (existCount != proxies.size) {
            Logs.e("Exist profiles: $existCount, new profiles: ${proxies.size}")
        }

        subscription.lastUpdated = (System.currentTimeMillis() / 1000).toInt()
        SagerDatabase.groupDao.updateGroup(proxyGroup)
        finishUpdate(proxyGroup)

        userInterface?.onUpdateSuccess(
            proxyGroup, changed, added, updated, deleted, duplicate, byUser
        )
    }

    private fun applySubscriptionMetadata(
        proxyGroup: ProxyGroup,
        subscription: SubscriptionBean,
        inlineMeta: InlineSubscriptionMeta,
        httpMeta: FetchedSubscription?,
    ) {
        val userinfo = httpMeta?.userinfo ?: inlineMeta.userinfo
        if (!userinfo.isNullOrBlank()) {
            subscription.subscriptionUserinfo = userinfo
        }

        val isDefaultName = proxyGroup.name.isNullOrBlank() ||
            proxyGroup.name?.startsWith("Subscription #") == true
        if (isDefaultName) {
            val remoteTitle = httpMeta?.profileTitle
                ?: inlineMeta.title
                ?: httpMeta?.contentDisposition?.let {
                    runCatching { Util.decodeFilename(it) }.getOrNull()?.takeIf { n -> n.isNotBlank() }
                }
            if (!remoteTitle.isNullOrBlank()) {
                proxyGroup.name = remoteTitle
            }
        }

        // Apply panel-suggested Profile-Update-Interval on initial update if still at default 1440 min
        val intervalHours = httpMeta?.updateIntervalHours ?: inlineMeta.updateIntervalHours
        if (intervalHours != null && subscription.lastUpdated == 0 && subscription.autoUpdateDelay == 1440) {
            subscription.autoUpdateDelay = (intervalHours * 60).coerceAtLeast(15)
        }
    }

    suspend fun parseRaw(text: String, fileName: String = ""): List<AbstractBean>? {
        return parseRawWithMeta(text, fileName)?.first
    }

    suspend fun parseRawWithMeta(
        text: String,
        fileName: String = "",
    ): Pair<List<AbstractBean>, InlineSubscriptionMeta>? {
        return parseRawInternal(text, fileName, depth = 0)
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun parseRawInternal(
        rawText: String,
        fileName: String,
        depth: Int,
    ): Pair<List<AbstractBean>, InlineSubscriptionMeta>? {
        val normalized = rawText.removePrefix("\uFEFF").trim()
        if (normalized.isEmpty()) return null

        val meta = SubscriptionLinkParser.extractInlineMetadata(normalized)
        val text = meta.bodyWithoutMeta.trim()
        if (text.isEmpty()) return null

        // 1. Clash / ClashMeta / Mihomo YAML (only claim when `proxies:` yields >= 1 valid node)
        if (text.contains("proxies:")) {
            try {
                val clashProxies = parseClashProxies(text)
                if (clashProxies.isNotEmpty()) {
                    return clashProxies to meta
                }
            } catch (e: YAMLException) {
                Logs.w(e)
            } catch (e: Exception) {
                Logs.w(e)
            }
        }

        // 2. WireGuard INI
        if (text.contains("[Interface]")) {
            try {
                val wgProxies = parseWireGuard(text).map {
                    if (fileName.isNotBlank()) it.name = fileName.removeSuffix(".conf")
                    it
                }
                if (wgProxies.isNotEmpty()) {
                    return wgProxies to meta
                }
            } catch (e: Exception) {
                Logs.w(e)
            }
        }

        // 3. JSON (Xray configs / config arrays / outbounds, sing-box outbounds+endpoints, SIP008, legacy single-node)
        val jsonProxies = XrayJsonParser.parseJsonText(text)
        if (!jsonProxies.isNullOrEmpty()) {
            return jsonProxies to meta
        }

        // 4. Plain URI list (check before base64 when input already contains scheme:// or is clearly URI lines)
        if (text.contains("://")) {
            try {
                val directProxies = parseProxies(text)
                if (directProxies.isNotEmpty()) {
                    return directProxies to meta
                }
            } catch (e: SubscriptionFoundException) {
                throw e
            } catch (ignored: Exception) {
            }
        }

        // 5. Base64-encoded payload of ANY format (URI list, Xray JSON, sing-box JSON, SIP008, Clash YAML, WireGuard INI)
        if (depth < 2) {
            val decoded = SubscriptionLinkParser.decodeBase64Flexible(text)
                ?.toString(Charsets.UTF_8)
                ?.removePrefix("\uFEFF")
                ?.trim()
            if (!decoded.isNullOrEmpty() && decoded != text) {
                val nested = parseRawInternal(decoded, fileName, depth + 1)
                if (nested != null) {
                    val mergedMeta = InlineSubscriptionMeta(
                        title = meta.title ?: nested.second.title,
                        userinfo = meta.userinfo ?: nested.second.userinfo,
                        updateIntervalHours = meta.updateIntervalHours ?: nested.second.updateIntervalHours,
                        webPageUrl = meta.webPageUrl ?: nested.second.webPageUrl,
                        bodyWithoutMeta = nested.second.bodyWithoutMeta,
                    )
                    return nested.first to mergedMeta
                }
            }
        }

        // 6. Final fallback URI parse (for non-scheme inputs like naive+... etc.)
        try {
            val directProxies = parseProxies(text)
            if (directProxies.isNotEmpty()) {
                return directProxies to meta
            }
        } catch (e: SubscriptionFoundException) {
            throw e
        } catch (ignored: Exception) {
        }

        return null
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseClashProxies(text: String): List<AbstractBean> {
        val proxies = mutableListOf<AbstractBean>()
        val yaml = parseClashYaml(text) ?: return emptyList()
        val globalClientFingerprint = yaml["global-client-fingerprint"]?.toString() ?: ""
        val rawProxies = yaml["proxies"] as? List<*> ?: return emptyList()

        for (rawProxy in rawProxies) {
            val proxy = rawProxy as? Map<String, Any?> ?: continue
            // Note: YAML numbers parsed as "Long"
            val proxyType = proxy["type"]?.toString()?.lowercase() ?: continue

            when (proxyType) {
                "socks5" -> {
                    val server = proxy["server"]?.toString() ?: continue
                    val port = proxy["port"]?.toString()?.toIntOrNull() ?: continue
                    proxies.add(SOCKSBean().apply {
                        serverAddress = server
                        serverPort = port
                        username = proxy["username"]?.toString()
                        password = proxy["password"]?.toString()
                        name = proxy["name"]?.toString()
                    })
                }

                "http" -> {
                    val server = proxy["server"]?.toString() ?: continue
                    val port = proxy["port"]?.toString()?.toIntOrNull() ?: continue
                    proxies.add(HttpBean().apply {
                        serverAddress = server
                        serverPort = port
                        username = proxy["username"]?.toString()
                        password = proxy["password"]?.toString()
                        setTLS(proxy["tls"]?.toString() == "true")
                        sni = proxy["sni"]?.toString()
                        name = proxy["name"]?.toString()
                        allowInsecure = proxy["skip-cert-verify"]?.toString() == "true"
                    })
                }

                "ss" -> {
                    val server = proxy["server"]?.toString() ?: continue
                    val port = proxy["port"]?.toString()?.toIntOrNull() ?: continue
                    val cipher = proxy["cipher"]?.toString() ?: continue
                    val ssPlugin = mutableListOf<String>()
                    val pluginName = proxy["plugin"]?.toString()
                    val opts = proxy["plugin-opts"] as? Map<String, Any?>
                    if (!pluginName.isNullOrBlank() && opts != null) {
                        when (pluginName) {
                            "obfs" -> {
                                ssPlugin.apply {
                                    add("obfs-local")
                                    add("obfs=" + (opts["mode"]?.toString() ?: ""))
                                    add("obfs-host=" + (opts["host"]?.toString() ?: ""))
                                }
                            }

                            "v2ray-plugin" -> {
                                ssPlugin.apply {
                                    add("v2ray-plugin")
                                    add("mode=" + (opts["mode"]?.toString() ?: ""))
                                    if (opts["tls"]?.toString() == "true") add("tls")
                                    add("host=" + (opts["host"]?.toString() ?: ""))
                                    add("path=" + (opts["path"]?.toString() ?: ""))
                                    if (opts["mux"]?.toString() == "true") add("mux=8")
                                }
                            }
                        }
                    }
                    proxies.add(ShadowsocksBean().apply {
                        serverAddress = server
                        serverPort = port
                        password = proxy["password"]?.toString()
                        method = clashCipher(cipher)
                        plugin = ssPlugin.joinToString(";")
                        name = proxy["name"]?.toString()
                    })
                }

                "vmess", "vless", "trojan" -> {
                    val bean = when (proxyType) {
                        "vmess" -> VMessBean()
                        "vless" -> VMessBean().apply {
                            alterId = -1 // make it VLESS
                            packetEncoding = 2 // clash meta default XUDP
                            packetEncodingImplicit = true
                        }

                        "trojan" -> TrojanBean().apply {
                            security = "tls"
                        }

                        else -> error("impossible")
                    }

                    bean.serverAddress = proxy["server"]?.toString() ?: continue
                    bean.serverPort = proxy["port"]?.toString()?.toIntOrNull() ?: continue

                    for (opt in proxy) {
                        when (opt.key) {
                            "name" -> bean.name = opt.value?.toString()
                            "password" -> if (bean is TrojanBean) bean.password =
                                opt.value?.toString()

                            "uuid" -> if (bean is VMessBean) bean.uuid =
                                opt.value?.toString()

                            "alterId" -> if (bean is VMessBean && !bean.isVLESS) bean.alterId =
                                opt.value?.toString()?.toIntOrNull()

                            "cipher" -> if (bean is VMessBean && !bean.isVLESS) bean.encryption =
                                (opt.value as? String)

                            "flow" -> if (bean is VMessBean && bean.isVLESS) {
                                (opt.value as? String)?.let {
                                    if (it.contains("xtls-rprx-vision")) {
                                        bean.encryption = "xtls-rprx-vision"
                                    }
                                }
                            }

                            "packet-encoding" -> if (bean is VMessBean) {
                                bean.packetEncoding = when ((opt.value as? String)) {
                                    "packetaddr", "packet" -> 1
                                    "xudp" -> 2
                                    else -> 0
                                }
                                bean.packetEncodingImplicit = false
                            }

                            "tls" -> if (bean is VMessBean) {
                                bean.security =
                                    if (opt.value?.toString() == "true") "tls" else ""
                            }

                            "servername", "sni" -> bean.sni = opt.value?.toString()

                            "alpn" -> bean.alpn =
                                (opt.value as? List<Any?>)?.mapNotNull { it?.toString() }?.joinToString("\n")

                            "skip-cert-verify" -> bean.allowInsecure =
                                opt.value?.toString() == "true"

                            "client-fingerprint" -> bean.utlsFingerprint =
                                opt.value?.toString()

                            "reality-opts" -> (opt.value as? Map<String, Any?>)?.also {
                                for (realityOpt in it) {
                                    bean.security = "tls"

                                    when (realityOpt.key) {
                                        "public-key" -> bean.realityPubKey =
                                            realityOpt.value?.toString()

                                        "short-id" -> bean.realityShortId =
                                            realityOpt.value?.toString()
                                    }
                                }
                            }

                            "network" -> {
                                when (opt.value?.toString()?.lowercase()) {
                                    "tcp", "raw" -> bean.type = "tcp"
                                    "h2", "http" -> bean.type = "http"
                                    "ws", "grpc", "httpupgrade" -> bean.type = opt.value.toString().lowercase()
                                }
                            }

                            "ws-opts" -> (opt.value as? Map<String, Any?>)?.also {
                                for (wsOpt in it) {
                                    when (wsOpt.key) {
                                        "headers" -> (wsOpt.value as? Map<Any, Any?>)?.forEach { (key, value) ->
                                            when (key.toString().lowercase()) {
                                                "host" -> {
                                                    bean.host = value?.toString()
                                                }
                                            }
                                        }

                                        "path" -> {
                                            bean.path = wsOpt.value?.toString()
                                        }

                                        "max-early-data" -> {
                                            bean.wsMaxEarlyData =
                                                wsOpt.value?.toString()?.toIntOrNull()
                                        }

                                        "early-data-header-name" -> {
                                            bean.earlyDataHeaderName =
                                                wsOpt.value?.toString()
                                        }

                                        "v2ray-http-upgrade" -> {
                                            if (wsOpt.value?.toString() == "true") {
                                                bean.type = "httpupgrade"
                                            }
                                        }
                                    }
                                }
                            }

                            "h2-opts" -> (opt.value as? Map<String, Any?>)?.also {
                                for (h2Opt in it) {
                                    when (h2Opt.key) {
                                        "host" -> bean.host =
                                            (h2Opt.value as? List<Any?>)?.mapNotNull { it?.toString() }?.joinToString("\n")

                                        "path" -> bean.path = h2Opt.value?.toString()
                                    }
                                }
                            }

                            "http-opts" -> (opt.value as? Map<String, Any?>)?.also {
                                for (httpOpt in it) {
                                    when (httpOpt.key) {
                                        "path" -> bean.path =
                                            (httpOpt.value as? List<Any?>)?.mapNotNull { it?.toString() }?.joinToString("\n")

                                        "headers" -> {
                                            (httpOpt.value as? Map<Any, Any?>)?.forEach { (key, value) ->
                                                when (key.toString().lowercase()) {
                                                    "host" -> {
                                                        bean.host = (value as? List<Any?>)?.mapNotNull { it?.toString() }
                                                            ?.joinToString("\n") ?: value?.toString()
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            "grpc-opts" -> (opt.value as? Map<String, Any?>)?.also {
                                for (grpcOpt in it) {
                                    when (grpcOpt.key) {
                                        "grpc-service-name" -> bean.path =
                                            grpcOpt.value?.toString()
                                    }
                                }
                            }

                            "smux" -> (opt.value as? Map<String, Any?>)?.also {
                                for (smuxOpt in it) {
                                    when (smuxOpt.key) {
                                        "enabled" -> bean.enableMux =
                                            smuxOpt.value?.toString() == "true"

                                        "max-streams" -> smuxOpt.value?.toString()?.toIntOrNull()?.let {
                                            bean.muxConcurrency = it
                                        }

                                        "padding" -> bean.muxPadding =
                                            smuxOpt.value?.toString() == "true"
                                    }
                                }
                            }

                            "ech-opts" -> (opt.value as? Map<String, Any?>)?.also {
                                for (echOpt in it) {
                                    when (echOpt.key) {
                                        "enable" -> bean.enableECH =
                                            echOpt.value?.toString() == "true"
                                    }
                                }
                            }
                        }
                    }
                    proxies.add(bean)
                }

                "anytls" -> {
                    val bean = AnyTLSBean()
                    for (opt in proxy) {
                        if (opt.value == null) continue
                        when (opt.key.replace("_", "-")) {
                            "name" -> bean.name = opt.value.toString()
                            "server" -> bean.serverAddress = opt.value.toString()
                            "port" -> opt.value.toString().toIntOrNull()?.let { bean.serverPort = it }
                            "password" -> bean.password = opt.value.toString()
                            "client-fingerprint" -> bean.utlsFingerprint = opt.value.toString()
                            "sni" -> bean.sni = opt.value.toString()
                            "skip-cert-verify" -> bean.allowInsecure = opt.value.toString() == "true"
                            "alpn" -> {
                                val alpn = (opt.value as? List<Any?>)?.mapNotNull { it?.toString() }
                                bean.alpn = alpn?.joinToString("\n")
                            }
                        }
                    }
                    if (!bean.serverAddress.isNullOrBlank()) proxies.add(bean)
                }

                "hysteria" -> {
                    val bean = HysteriaBean()
                    bean.protocolVersion = 1
                    var hopPorts = ""
                    for (opt in proxy) {
                        if (opt.value == null) continue
                        when (opt.key.replace("_", "-")) {
                            "name" -> bean.name = opt.value.toString()
                            "server" -> bean.serverAddress = opt.value.toString()
                            "port" -> bean.serverPorts = opt.value.toString()
                            "ports" -> hopPorts = opt.value.toString()
                            "obfs" -> bean.obfuscation = opt.value.toString()
                            "auth-str" -> {
                                bean.authPayloadType = HysteriaBean.TYPE_STRING
                                bean.authPayload = opt.value.toString()
                            }
                            "sni" -> bean.sni = opt.value.toString()
                            "skip-cert-verify" -> bean.allowInsecure = opt.value.toString() == "true"
                            "up" -> bean.uploadMbps =
                                opt.value.toString().substringBefore(" ").toIntOrNull() ?: 100
                            "down" -> bean.downloadMbps =
                                opt.value.toString().substringBefore(" ").toIntOrNull() ?: 100
                            "recv-window-conn" -> bean.connectionReceiveWindow =
                                opt.value.toString().toIntOrNull() ?: 0
                            "recv-window" -> bean.streamReceiveWindow =
                                opt.value.toString().toIntOrNull() ?: 0
                            "disable-mtu-discovery" -> bean.disableMtuDiscovery =
                                opt.value.toString() == "true" || opt.value.toString() == "1"
                            "alpn" -> {
                                val alpn = (opt.value as? List<Any?>)?.mapNotNull { it?.toString() }
                                bean.alpn = alpn?.joinToString("\n") ?: "h3"
                            }
                        }
                    }
                    if (hopPorts.isNotBlank()) {
                        bean.serverPorts = hopPorts
                    }
                    if (!bean.serverAddress.isNullOrBlank()) proxies.add(bean)
                }

                "hysteria2" -> {
                    val bean = HysteriaBean()
                    bean.protocolVersion = 2
                    var hopPorts = ""
                    for (opt in proxy) {
                        if (opt.value == null) continue
                        when (opt.key.replace("_", "-")) {
                            "name" -> bean.name = opt.value.toString()
                            "server" -> bean.serverAddress = opt.value.toString()
                            "port" -> bean.serverPorts = opt.value.toString()
                            "ports" -> hopPorts = opt.value.toString()
                            "obfs-password" -> bean.obfuscation = opt.value.toString()
                            "password" -> bean.authPayload = opt.value.toString()
                            "sni" -> bean.sni = opt.value.toString()
                            "skip-cert-verify" -> bean.allowInsecure = opt.value.toString() == "true"
                            "up" -> bean.uploadMbps =
                                opt.value.toString().substringBefore(" ").toIntOrNull() ?: 0
                            "down" -> bean.downloadMbps =
                                opt.value.toString().substringBefore(" ").toIntOrNull() ?: 0
                            "alpn" -> {
                                val alpn = (opt.value as? List<Any?>)?.mapNotNull { it?.toString() }
                                bean.alpn = alpn?.joinToString("\n")
                            }
                        }
                    }
                    if (hopPorts.isNotBlank()) {
                        bean.serverPorts = hopPorts
                    }
                    if (!bean.serverAddress.isNullOrBlank()) proxies.add(bean)
                }

                "tuic" -> {
                    val bean = TuicBean()
                    var ip = ""
                    for (opt in proxy) {
                        if (opt.value == null) continue
                        when (opt.key.replace("_", "-")) {
                            "name" -> bean.name = opt.value.toString()
                            "server" -> bean.serverAddress = opt.value.toString()
                            "ip" -> ip = opt.value.toString()
                            "port" -> opt.value.toString().toIntOrNull()?.let { bean.serverPort = it }
                            "token" -> {
                                bean.protocolVersion = 4
                                bean.token = opt.value.toString()
                            }
                            "uuid" -> bean.uuid = opt.value.toString()
                            "password" -> bean.token = opt.value.toString()
                            "skip-cert-verify" -> bean.allowInsecure = opt.value.toString() == "true"
                            "disable-sni" -> bean.disableSNI = opt.value.toString() == "true"
                            "reduce-rtt" -> bean.reduceRTT = opt.value.toString() == "true"
                            "sni" -> bean.sni = opt.value.toString()
                            "alpn" -> {
                                val alpn = (opt.value as? List<Any?>)?.mapNotNull { it?.toString() }
                                bean.alpn = alpn?.joinToString("\n")
                            }
                            "congestion-controller" -> bean.congestionController = opt.value.toString()
                            "udp-relay-mode" -> bean.udpRelayMode = opt.value.toString()
                        }
                    }
                    if (ip.isNotBlank()) {
                        if (bean.sni.isNullOrBlank() && !bean.serverAddress.isNullOrBlank() && !bean.serverAddress.isIpAddress()) {
                            bean.sni = bean.serverAddress
                        }
                        bean.serverAddress = ip
                    }
                    if (!bean.serverAddress.isNullOrBlank()) proxies.add(bean)
                }

                "wireguard" -> {
                    val server = proxy["server"]?.toString() ?: continue
                    val port = proxy["port"]?.toString()?.toIntOrNull() ?: continue
                    val privKey = proxy["private-key"]?.toString() ?: continue
                    val pubKey = proxy["public-key"]?.toString() ?: continue
                    val localAddrs = mutableListOf<String>()
                    proxy["ip"]?.toString()?.takeIf { it.isNotBlank() }?.let { localAddrs.add(it) }
                    proxy["ipv6"]?.toString()?.takeIf { it.isNotBlank() }?.let { localAddrs.add(it) }
                    val reservedStr = when (val r = proxy["reserved"]) {
                        is List<*> -> r.mapNotNull { it?.toString()?.toIntOrNull() }.joinToString(",")
                        is String -> r
                        else -> ""
                    }
                    proxies.add(WireGuardBean().apply {
                        name = proxy["name"]?.toString()
                        serverAddress = server
                        serverPort = port
                        privateKey = privKey
                        peerPublicKey = pubKey
                        peerPreSharedKey = proxy["pre-shared-key"]?.toString() ?: ""
                        localAddress = localAddrs.joinToString("\n")
                        mtu = proxy["mtu"]?.toString()?.toIntOrNull() ?: 1420
                        reserved = reservedStr
                    })
                }
            }
        }

        // Fix ent
        proxies.forEach {
            it.initializeDefaultValues()
            if (it is StandardV2RayBean) {
                // 1. SNI
                if (it.isTLS() && it.sni.isNullOrBlank() && !it.host.isNullOrBlank() && !it.host.isIpAddress()) {
                    it.sni = it.host
                }
                // 2. globalClientFingerprint
                if (!it.realityPubKey.isNullOrBlank() && it.utlsFingerprint.isNullOrBlank()) {
                    if (globalClientFingerprint.isNotBlank()) {
                        it.utlsFingerprint = globalClientFingerprint
                        it.utlsFingerprintImplicit = false
                    } else {
                        it.utlsFingerprint = "chrome"
                        it.utlsFingerprintImplicit = true
                    }
                }
            }
        }
        return proxies
    }

    fun clashCipher(cipher: String): String {
        return when (cipher) {
            "dummy" -> "none"
            else -> cipher
        }
    }

    internal fun preserveUserOverrides(existsBean: AbstractBean, newBean: AbstractBean) {
        existsBean.applyFeatureSettings(newBean)
    }

    internal fun applySubscriptionOverrides(
        existing: List<AbstractBean>,
        incoming: List<AbstractBean>,
    ): List<AbstractBean> {
        val existsByName = existing.associateBy { it.displayName() }
        for (bean in incoming) {
            existsByName[bean.displayName()]?.let { existsBean ->
                preserveUserOverrides(existsBean, bean)
            }
        }
        return incoming
    }

    private fun parseIniSections(conf: String): Map<String, List<Map<String, List<String>>>> {
        val sections = LinkedHashMap<String, MutableList<MutableMap<String, MutableList<String>>>>()
        var current: MutableMap<String, MutableList<String>>? = null
        for (rawLine in conf.removePrefix("\uFEFF").lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
            if (line.startsWith("[")) {
                val end = line.indexOf(']')
                if (end > 1) {
                    val sectionName = line.substring(1, end).trim()
                    val sectionMap = LinkedHashMap<String, MutableList<String>>()
                    sections.getOrPut(sectionName) { mutableListOf() }.add(sectionMap)
                    current = sectionMap
                }
                continue
            }
            val eq = line.indexOf('=')
            if (eq <= 0 || current == null) continue
            val key = line.substring(0, eq).trim()
            var value = line.substring(eq + 1)
            val commentIdx = value.indexOfAny(charArrayOf('#', ';'))
            if (commentIdx >= 0) {
                value = value.substring(0, commentIdx)
            }
            value = value.trim()
            if (key.isNotEmpty() && value.isNotEmpty()) {
                current.getOrPut(key) { mutableListOf() }.add(value)
            }
        }
        return sections
    }

    fun parseWireGuard(conf: String): List<WireGuardBean> {
        val ini = parseIniSections(conf)
        val iface = ini["Interface"]?.lastOrNull() ?: error("Missing 'Interface' selection")
        val bean = WireGuardBean().applyDefaultValues()
        val localAddresses = iface["Address"]
            ?.flatMap { it.split(",") }
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
        if (localAddresses.isNullOrEmpty()) error("Empty address in 'Interface' selection")
        bean.localAddress = localAddresses.joinToString("\n")
        bean.privateKey = iface["PrivateKey"]?.lastOrNull()
        iface["MTU"]?.lastOrNull()?.toIntOrNull()?.let { bean.mtu = it }
        val peers = ini["Peer"]
        if (peers.isNullOrEmpty()) error("Missing 'Peer' selections")
        val beans = mutableListOf<WireGuardBean>()
        for (peer in peers) {
            val endpoint = peer["Endpoint"]?.lastOrNull()
            if (endpoint.isNullOrBlank() || !endpoint.contains(":")) {
                continue
            }

            val peerBean = bean.clone()
            peerBean.serverAddress = endpoint.substringBeforeLast(":")
            peerBean.serverPort = endpoint.substringAfterLast(":").toIntOrNull() ?: continue
            peerBean.peerPublicKey = peer["PublicKey"]?.lastOrNull() ?: continue
            peerBean.peerPreSharedKey = peer["PresharedKey"]?.lastOrNull()
            beans.add(peerBean.applyDefaultValues())
        }
        if (beans.isEmpty()) error("Empty available peer list")
        return beans
    }

    fun parseJSON(json: Any): List<AbstractBean> {
        return XrayJsonParser.parseJsonText(json.toString()) ?: emptyList()
    }

    internal fun parseClashYaml(text: String): Map<*, *>? {
        val loaderOptions = LoaderOptions().apply {
            maxAliasesForCollections = 50
            nestingDepthLimit = 50
            codePointLimit = 5 * 1024 * 1024
            allowRecursiveKeys = false
        }
        val safeConstructor = object : SafeConstructor(loaderOptions) {
            init {
                val strConstruct = yamlConstructors[Tag.STR]
                if (strConstruct != null) {
                    yamlConstructors[Tag("str")] = strConstruct
                    yamlConstructors[Tag("!str")] = strConstruct
                }
            }
        }
        return Yaml(safeConstructor).load<Any?>(text) as? Map<*, *>
    }

}

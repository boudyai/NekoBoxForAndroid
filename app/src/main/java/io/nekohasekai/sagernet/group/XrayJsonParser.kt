package io.nekohasekai.sagernet.group

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.http.HttpBean
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.shadowsocks.fixPluginName
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.fmt.trojan_go.TrojanGoBean
import io.nekohasekai.sagernet.fmt.v2ray.StandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.isTLS
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import io.nekohasekai.sagernet.ktx.isIpAddress
import moe.matsuri.nb4a.proxy.config.ConfigBean
import moe.matsuri.nb4a.utils.JavaUtil.gson

/**
 * Pure-JVM Gson parser supporting Xray/V2Ray JSON (single outbound, single full config,
 * or array of configs), sing-box JSON (outbounds + v1.13/v1.14 WireGuard endpoints),
 * SIP008 Shadowsocks JSON, and legacy single-node JSON formats.
 */
object XrayJsonParser {

    private val NON_PROXY_XRAY_PROTOCOLS = setOf(
        "freedom",
        "blackhole",
        "dns",
        "loopback",
        "dokodemo-door",
        "direct",
        "block",
    )

    private val NON_PROXY_SINGBOX_TYPES = setOf(
        "",
        "dns",
        "block",
        "direct",
        "selector",
        "urltest",
    )

    private val GENERIC_TAGS = setOf(
        "",
        "proxy",
        "out",
        "outbound",
        "default",
    )

    fun parseJsonText(text: String): List<AbstractBean>? {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || (trimmed[0] != '{' && trimmed[0] != '[')) {
            return null
        }
        val element = runCatching { JsonParser.parseString(trimmed) }.getOrNull() ?: return null
        val parsed = parseJsonElement(element)
        if (parsed.isEmpty()) return null
        parsed.forEach { it.initializeDefaultValues() }
        return parsed
    }

    internal fun parseJsonElement(element: JsonElement): List<AbstractBean> {
        val proxies = ArrayList<AbstractBean>()
        when {
            element.isJsonArray -> {
                for (item in element.asJsonArray) {
                    if (item != null && (item.isJsonObject || item.isJsonArray)) {
                        proxies.addAll(parseJsonElement(item))
                    }
                }
            }

            element.isJsonObject -> {
                proxies.addAll(parseJsonObject(element.asJsonObject))
            }
        }
        return proxies
    }

    private fun parseJsonObject(obj: JsonObject): List<AbstractBean> {
        val proxies = ArrayList<AbstractBean>()

        // 1. SIP008 Shadowsocks subscription JSON: { "version": 1, "servers": [...] }
        val sip008Servers = obj.arr("servers")
        if (sip008Servers != null && !obj.has("outbounds") && !obj.has("protocol")) {
            for (item in sip008Servers) {
                if (item.isJsonObject) {
                    parseShadowsocksJsonObject(item.asJsonObject)?.let { proxies.add(it) }
                }
            }
            if (proxies.isNotEmpty()) return proxies
        }

        // 2. Full Xray / sing-box config JSON (with outbounds and/or sing-box v1.13+ endpoints)
        val outbounds = obj.arr("outbounds")
        val endpoints = obj.arr("endpoints")
        if (outbounds != null || endpoints != null) {
            val configRemarks = obj.str("remarks") ?: obj.str("name")

            // Parse sing-box v1.13+/v1.14 WireGuard endpoints[]
            if (endpoints != null) {
                for (ep in endpoints) {
                    if (!ep.isJsonObject) continue
                    val epObj = ep.asJsonObject
                    if (epObj.str("type")?.lowercase() == "wireguard") {
                        proxies.addAll(parseSingBoxWireGuard(epObj, configRemarks))
                    }
                }
            }

            if (outbounds != null) {
                val isXrayConfig = outbounds.any { it.isJsonObject && !it.asJsonObject.str("protocol").isNullOrBlank() }
                if (isXrayConfig) {
                    val xrayBeans = ArrayList<Pair<AbstractBean, String?>>()
                    for (ob in outbounds) {
                        if (!ob.isJsonObject) continue
                        val obObj = ob.asJsonObject
                        val tag = obObj.str("tag")
                        for (bean in parseXrayOutbound(obObj)) {
                            xrayBeans.add(bean to tag)
                        }
                    }
                    assignXrayNames(xrayBeans, configRemarks)
                    proxies.addAll(xrayBeans.map { it.first })
                } else {
                    for (ob in outbounds) {
                        if (!ob.isJsonObject) continue
                        val obObj = ob.asJsonObject
                        val ty = obObj.str("type")?.lowercase() ?: ""
                        if (ty in NON_PROXY_SINGBOX_TYPES) continue
                        if (ty == "wireguard") {
                            // Convert legacy sing-box <= 1.12 WireGuard outbound to native WireGuardBean
                            // so ConfigBuilder emits a valid sing-box v1.14 endpoint.
                            val wgBeans = parseSingBoxWireGuard(obObj, configRemarks)
                            if (wgBeans.isNotEmpty()) {
                                proxies.addAll(wgBeans)
                                continue
                            }
                        }
                        proxies.add(ConfigBean().apply {
                            initializeDefaultValues()
                            type = 1
                            config = gson.toJson(obObj)
                            name = obObj.str("tag") ?: configRemarks ?: ""
                        })
                    }
                }
            }

            return proxies
        }

        // 3. Single Xray outbound object: { "protocol": "vless", "settings": {...}, ... }
        if (!obj.str("protocol").isNullOrBlank()) {
            val xrayBeans = parseXrayOutbound(obj).map { it to obj.str("tag") }
            assignXrayNames(xrayBeans, obj.str("remarks") ?: obj.str("name"))
            return xrayBeans.map { it.first }
        }

        // 4. Single sing-box WireGuard endpoint or outbound
        if (obj.str("type")?.lowercase() == "wireguard") {
            val wgBeans = parseSingBoxWireGuard(obj, obj.str("remarks") ?: obj.str("name"))
            if (wgBeans.isNotEmpty()) return wgBeans
        }

        // 5. Legacy Hysteria 1 JSON
        if (obj.has("server") && (obj.has("up") || obj.has("up_mbps"))) {
            parseHysteria1JsonObject(obj)?.let { return listOf(it) }
        }

        // 6. Legacy single Shadowsocks JSON
        if (obj.has("method") && obj.has("server")) {
            parseShadowsocksJsonObject(obj)?.let { return listOf(it) }
        }

        // 7. Legacy Trojan-Go JSON
        if (obj.has("remote_addr")) {
            parseTrojanGoJsonObject(obj)?.let { return listOf(it) }
        }

        // 8. Single sing-box outbound JSON
        if (obj.has("server") && obj.has("server_port")) {
            val ty = obj.str("type")?.lowercase()
            if (ty == null || ty !in NON_PROXY_SINGBOX_TYPES) {
                return listOf(ConfigBean().apply {
                    initializeDefaultValues()
                    type = 1
                    config = gson.toJson(obj)
                    name = obj.str("tag") ?: obj.str("remarks") ?: obj.str("name") ?: ""
                })
            }
        }

        return proxies
    }

    private fun assignXrayNames(beans: List<Pair<AbstractBean, String?>>, configRemarks: String?) {
        val remarks = configRemarks?.trim()?.takeIf { it.isNotEmpty() }
        beans.forEachIndexed { idx, (bean, tag) ->
            val cleanTag = tag?.trim()?.takeIf { it.isNotEmpty() && it.lowercase() !in GENERIC_TAGS }
            bean.name = when {
                remarks != null && beans.size == 1 -> remarks
                remarks != null && cleanTag != null -> "$remarks - $cleanTag"
                remarks != null -> "$remarks (${idx + 1})"
                cleanTag != null -> cleanTag
                !bean.name.isNullOrBlank() -> bean.name
                else -> ""
            }
        }
    }

    private fun parseXrayOutbound(ob: JsonObject): List<AbstractBean> {
        val protocol = ob.str("protocol")?.lowercase() ?: return emptyList()
        if (protocol in NON_PROXY_XRAY_PROTOCOLS) return emptyList()

        val settings = ob.obj("settings") ?: return emptyList()
        val stream = ob.obj("streamSettings")
        val result = ArrayList<AbstractBean>()

        when (protocol) {
            "vless", "vmess" -> {
                val isVless = protocol == "vless"
                val vnext = settings.arr("vnext")
                if (vnext != null && vnext.size() > 0) {
                    for (entry in vnext) {
                        if (!entry.isJsonObject) continue
                        val node = entry.asJsonObject
                        val addr = node.str("address") ?: continue
                        val port = node.intVal("port") ?: continue
                        val users = node.arr("users") ?: continue
                        for (u in users) {
                            if (!u.isJsonObject) continue
                            val user = u.asJsonObject
                            val id = user.str("id") ?: continue
                            val bean = VMessBean().apply {
                                serverAddress = addr
                                serverPort = port
                                uuid = id
                                if (isVless) {
                                    alterId = -1
                                    user.str("flow")?.let { flow ->
                                        encryption = flow.removeSuffix("-udp443")
                                    }
                                } else {
                                    alterId = user.intVal("alterId") ?: 0
                                    encryption = user.str("security") ?: user.str("encryption") ?: "auto"
                                }
                                applyXrayStreamSettings(stream)
                            }
                            result.add(bean)
                        }
                    }
                } else {
                    // Xray-core v25+ simplified flat settings: { address, port, id, flow, encryption/security }
                    val addr = settings.str("address")
                    val port = settings.intVal("port")
                    val id = settings.str("id")
                    if (addr != null && port != null && id != null) {
                        result.add(VMessBean().apply {
                            serverAddress = addr
                            serverPort = port
                            uuid = id
                            if (isVless) {
                                alterId = -1
                                settings.str("flow")?.let { flow ->
                                    encryption = flow.removeSuffix("-udp443")
                                }
                            } else {
                                alterId = settings.intVal("alterId") ?: 0
                                encryption = settings.str("security") ?: settings.str("encryption") ?: "auto"
                            }
                            applyXrayStreamSettings(stream)
                        })
                    }
                }
            }

            "trojan" -> {
                val servers = settings.arr("servers")
                if (servers != null && servers.size() > 0) {
                    for (entry in servers) {
                        if (!entry.isJsonObject) continue
                        val srv = entry.asJsonObject
                        val addr = srv.str("address") ?: continue
                        val port = srv.intVal("port") ?: continue
                        val pass = srv.str("password") ?: ""
                        result.add(TrojanBean().apply {
                            serverAddress = addr
                            serverPort = port
                            password = pass
                            security = "tls"
                            applyXrayStreamSettings(stream)
                        })
                    }
                } else {
                    val addr = settings.str("address")
                    val port = settings.intVal("port")
                    if (addr != null && port != null) {
                        result.add(TrojanBean().apply {
                            serverAddress = addr
                            serverPort = port
                            password = settings.str("password") ?: ""
                            security = "tls"
                            applyXrayStreamSettings(stream)
                        })
                    }
                }
            }

            "shadowsocks" -> {
                val servers = settings.arr("servers")
                if (servers != null && servers.size() > 0) {
                    for (entry in servers) {
                        if (!entry.isJsonObject) continue
                        val srv = entry.asJsonObject
                        val addr = srv.str("address") ?: continue
                        val port = srv.intVal("port") ?: continue
                        val method = srv.str("method") ?: continue
                        val pass = srv.str("password") ?: ""
                        result.add(ShadowsocksBean().apply {
                            serverAddress = addr
                            serverPort = port
                            this.method = method
                            password = pass
                            if (srv.boolVal("uot") == true) {
                                sUoT = true
                            }
                        })
                    }
                } else {
                    val addr = settings.str("address")
                    val port = settings.intVal("port")
                    val method = settings.str("method")
                    if (addr != null && port != null && method != null) {
                        result.add(ShadowsocksBean().apply {
                            serverAddress = addr
                            serverPort = port
                            this.method = method
                            password = settings.str("password") ?: ""
                            if (settings.boolVal("uot") == true) {
                                sUoT = true
                            }
                        })
                    }
                }
            }

            "socks" -> {
                val servers = settings.arr("servers")
                if (servers != null && servers.size() > 0) {
                    for (entry in servers) {
                        if (!entry.isJsonObject) continue
                        val srv = entry.asJsonObject
                        val addr = srv.str("address") ?: continue
                        val port = srv.intVal("port") ?: continue
                        val userObj = srv.arr("users")?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
                        result.add(SOCKSBean().apply {
                            this.protocol = SOCKSBean.PROTOCOL_SOCKS5
                            serverAddress = addr
                            serverPort = port
                            username = userObj?.str("user") ?: ""
                            password = userObj?.str("pass") ?: ""
                        })
                    }
                } else {
                    val addr = settings.str("address")
                    val port = settings.intVal("port")
                    if (addr != null && port != null) {
                        result.add(SOCKSBean().apply {
                            this.protocol = SOCKSBean.PROTOCOL_SOCKS5
                            serverAddress = addr
                            serverPort = port
                            username = settings.str("user") ?: ""
                            password = settings.str("pass") ?: ""
                        })
                    }
                }
            }

            "http" -> {
                val servers = settings.arr("servers")
                if (servers != null && servers.size() > 0) {
                    for (entry in servers) {
                        if (!entry.isJsonObject) continue
                        val srv = entry.asJsonObject
                        val addr = srv.str("address") ?: continue
                        val port = srv.intVal("port") ?: continue
                        val userObj = srv.arr("users")?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
                        result.add(HttpBean().apply {
                            serverAddress = addr
                            serverPort = port
                            username = userObj?.str("user") ?: ""
                            password = userObj?.str("pass") ?: ""
                            applyXrayStreamSettings(stream)
                        })
                    }
                } else {
                    val addr = settings.str("address")
                    val port = settings.intVal("port")
                    if (addr != null && port != null) {
                        result.add(HttpBean().apply {
                            serverAddress = addr
                            serverPort = port
                            username = settings.str("user") ?: ""
                            password = settings.str("pass") ?: ""
                            applyXrayStreamSettings(stream)
                        })
                    }
                }
            }

            "wireguard" -> {
                val secretKey = settings.str("secretKey") ?: return emptyList()
                val addresses = settings.strList("address")
                val mtuVal = settings.intVal("mtu") ?: 1420
                val reservedVal = formatReservedField(settings.get("reserved"))
                val peers = settings.arr("peers") ?: return emptyList()
                for (entry in peers) {
                    if (!entry.isJsonObject) continue
                    val peer = entry.asJsonObject
                    val endpoint = peer.str("endpoint") ?: continue
                    val (host, port) = splitHostPort(endpoint) ?: continue
                    val pubKey = peer.str("publicKey") ?: continue
                    result.add(WireGuardBean().apply {
                        serverAddress = host
                        serverPort = port
                        localAddress = addresses.joinToString("\n")
                        privateKey = secretKey
                        peerPublicKey = pubKey
                        peerPreSharedKey = peer.str("preSharedKey") ?: ""
                        mtu = mtuVal
                        reserved = reservedVal
                    })
                }
            }
        }

        return result
    }

    private fun StandardV2RayBean.applyXrayStreamSettings(stream: JsonObject?) {
        if (stream == null) return

        val network = stream.str("network")?.lowercase() ?: "tcp"
        when (network) {
            "tcp", "raw" -> {
                type = "tcp"
                val tcpSettings = stream.obj("tcpSettings") ?: stream.obj("rawSettings")
                val header = tcpSettings?.obj("header")
                if (header?.str("type")?.lowercase() == "http") {
                    type = "http"
                    val request = header.obj("request")
                    val paths = request?.strList("path")
                    if (!paths.isNullOrEmpty()) path = paths.first()
                    val headers = request?.obj("headers")
                    val hostList = headers?.caseInsensitiveStrList("host")
                    if (!hostList.isNullOrEmpty()) host = hostList.joinToString(",")
                }
            }

            "ws" -> {
                type = "ws"
                val ws = stream.obj("wsSettings")
                ws?.str("path")?.let { path = it }
                val wsHost = ws?.str("host") ?: ws?.obj("headers")?.caseInsensitiveStrList("host")?.firstOrNull()
                if (!wsHost.isNullOrBlank()) host = wsHost
                ws?.intVal("ed")?.let { if (it > 0) wsMaxEarlyData = it }
                ws?.intVal("maxEarlyData")?.let { if (it > 0) wsMaxEarlyData = it }
                ws?.str("earlyDataHeaderName")?.let { earlyDataHeaderName = it }
            }

            "grpc" -> {
                type = "grpc"
                val grpc = stream.obj("grpcSettings")
                grpc?.str("serviceName")?.let { path = it }
            }

            "h2", "http" -> {
                type = "http"
                val http = stream.obj("httpSettings")
                val hosts = http?.strList("host")
                if (!hosts.isNullOrEmpty()) host = hosts.joinToString(",")
                http?.str("path")?.let { path = it }
            }

            "httpupgrade" -> {
                type = "httpupgrade"
                val up = stream.obj("httpupgradeSettings")
                val upHost = up?.str("host") ?: up?.obj("headers")?.caseInsensitiveStrList("host")?.firstOrNull()
                if (!upHost.isNullOrBlank()) host = upHost
                up?.str("path")?.let { path = it }
            }

            "quic" -> {
                type = "quic"
            }

            "xhttp", "splithttp" -> {
                type = "xhttp"
                val xh = stream.obj("xhttpSettings") ?: stream.obj("splithttpSettings")
                xh?.str("host")?.let { host = it }
                xh?.str("path")?.let { path = it }
                xh?.str("mode")?.let { xhttpMode = it }
                xh?.get("extra")?.takeIf { !it.isJsonNull }?.let { extraEl ->
                    xhttpExtra = if (extraEl.isJsonPrimitive && extraEl.asJsonPrimitive.isString) {
                        extraEl.asString
                    } else {
                        gson.toJson(extraEl)
                    }
                }
            }
        }

        val sec = stream.str("security")?.lowercase()
        when (sec) {
            "tls", "xtls" -> {
                security = "tls"
                val tls = stream.obj("tlsSettings") ?: stream.obj("xtlsSettings")
                tls?.str("serverName")?.let { sni = it }
                val alpnList = tls?.strList("alpn")
                if (!alpnList.isNullOrEmpty()) alpn = alpnList.joinToString("\n")
                if (tls?.boolVal("allowInsecure") == true) allowInsecure = true
                tls?.str("fingerprint")?.let { utlsFingerprint = it }
                val echList = tls?.strList("echConfigList")
                if (!echList.isNullOrEmpty()) {
                    enableECH = true
                    echConfig = echList.joinToString("\n")
                }
            }

            "reality" -> {
                security = "tls"
                val reality = stream.obj("realitySettings")
                reality?.str("serverName")?.let { sni = it }
                reality?.str("publicKey")?.let { realityPubKey = it }
                reality?.str("shortId")?.let { realityShortId = it }
                val explicitFp = reality?.str("fingerprint")?.takeIf { it.isNotBlank() }
                if (explicitFp != null) {
                    utlsFingerprint = explicitFp
                    utlsFingerprintImplicit = false
                } else {
                    utlsFingerprint = "chrome"
                    utlsFingerprintImplicit = true
                }
            }

            "none" -> {
                security = "none"
            }
        }

        // Fill SNI from transport host when TLS is enabled and SNI was omitted
        if (isTLS() && sni.isNullOrBlank() && !host.isNullOrBlank()) {
            val firstHost = host.substringBefore(",").trim()
            if (firstHost.isNotEmpty() && !firstHost.isIpAddress()) {
                sni = firstHost
            }
        }
    }

    private fun parseSingBoxWireGuard(obj: JsonObject, fallbackName: String?): List<WireGuardBean> {
        val privKey = obj.str("private_key") ?: return emptyList()
        val addresses = obj.strList("address").ifEmpty { obj.strList("local_address") }
        val mtuVal = obj.intVal("mtu") ?: 1420
        val tagName = obj.str("tag") ?: fallbackName ?: ""
        val result = ArrayList<WireGuardBean>()

        val peers = obj.arr("peers")
        if (peers != null && peers.size() > 0) {
            peers.forEachIndexed { idx, p ->
                if (!p.isJsonObject) return@forEachIndexed
                val peer = p.asJsonObject
                val addr = peer.str("address") ?: peer.str("server") ?: return@forEachIndexed
                val port = peer.intVal("port") ?: peer.intVal("server_port") ?: return@forEachIndexed
                val pubKey = peer.str("public_key") ?: return@forEachIndexed
                result.add(WireGuardBean().apply {
                    serverAddress = addr
                    serverPort = port
                    localAddress = addresses.joinToString("\n")
                    privateKey = privKey
                    peerPublicKey = pubKey
                    peerPreSharedKey = peer.str("pre_shared_key") ?: ""
                    mtu = mtuVal
                    reserved = formatReservedField(peer.get("reserved") ?: obj.get("reserved"))
                    name = if (peers.size() == 1 || tagName.isBlank()) tagName else "$tagName (${idx + 1})"
                })
            }
            return result
        }

        // Legacy sing-box <= 1.12 WireGuard outbound (single peer on root object)
        val server = obj.str("server") ?: return emptyList()
        val serverPort = obj.intVal("server_port") ?: return emptyList()
        val pubKey = obj.str("peer_public_key") ?: return emptyList()
        result.add(WireGuardBean().apply {
            serverAddress = server
            this.serverPort = serverPort
            localAddress = addresses.joinToString("\n")
            privateKey = privKey
            peerPublicKey = pubKey
            peerPreSharedKey = obj.str("pre_shared_key") ?: ""
            mtu = mtuVal
            reserved = formatReservedField(obj.get("reserved"))
            name = tagName
        })
        return result
    }

    private fun parseShadowsocksJsonObject(obj: JsonObject): ShadowsocksBean? {
        val server = obj.str("server") ?: return null
        val port = obj.intVal("server_port") ?: return null
        val method = obj.str("method") ?: return null
        return ShadowsocksBean().apply {
            serverAddress = server
            serverPort = port
            password = obj.str("password") ?: ""
            this.method = method
            name = obj.str("remarks") ?: obj.str("name") ?: ""
            val pluginId = obj.str("plugin")
            if (!pluginId.isNullOrBlank()) {
                val opts = obj.str("plugin_opts") ?: ""
                plugin = if (opts.isNotBlank()) "$pluginId;$opts" else pluginId
                fixPluginName()
            }
        }
    }

    private fun parseHysteria1JsonObject(obj: JsonObject): HysteriaBean? {
        val serverRaw = obj.str("server") ?: return null
        val host = serverRaw.substringBeforeLast(":")
        val ports = serverRaw.substringAfterLast(":", "443")
        return HysteriaBean().apply {
            protocolVersion = 1
            serverAddress = host
            serverPorts = ports
            name = obj.str("remarks") ?: obj.str("name") ?: ""
            val authStr = obj.str("auth_str")
            val authB64 = obj.str("auth")
            if (!authStr.isNullOrBlank()) {
                authPayloadType = HysteriaBean.TYPE_STRING
                authPayload = authStr
            } else if (!authB64.isNullOrBlank()) {
                authPayloadType = HysteriaBean.TYPE_BASE64
                authPayload = authB64
            }
            obj.str("obfs")?.let { obfuscation = it }
            obj.str("server_name")?.let { sni = it }
            obj.str("alpn")?.let { alpn = it }
            if (obj.boolVal("insecure") == true) allowInsecure = true
            obj.intVal("up_mbps")?.let { uploadMbps = it }
            obj.intVal("down_mbps")?.let { downloadMbps = it }
            obj.str("up")?.substringBefore(" ")?.toIntOrNull()?.let { uploadMbps = it }
            obj.str("down")?.substringBefore(" ")?.toIntOrNull()?.let { downloadMbps = it }
            obj.intVal("recv_window_conn")?.let { connectionReceiveWindow = it }
            obj.intVal("recv_window")?.let { streamReceiveWindow = it }
            if (obj.boolVal("disable_mtu_discovery") == true) disableMtuDiscovery = true
        }
    }

    private fun parseTrojanGoJsonObject(obj: JsonObject): TrojanGoBean? {
        val addr = obj.str("remote_addr") ?: return null
        val port = obj.intVal("remote_port") ?: return null
        val passwordVal = obj.arr("password")?.firstOrNull()?.takeIf { it.isJsonPrimitive }?.asString
            ?: obj.str("password") ?: ""
        return TrojanGoBean().apply {
            serverAddress = addr
            serverPort = port
            password = passwordVal
            obj.obj("ssl")?.let { ssl ->
                ssl.str("sni")?.let { sni = it }
                ssl.boolVal("verify")?.let { allowInsecure = !it }
            }
            obj.obj("websocket")?.let { ws ->
                if (ws.boolVal("enabled") == true) {
                    type = "ws"
                    ws.str("host")?.let { host = it }
                    ws.str("path")?.let { path = it }
                }
            }
            obj.obj("shadowsocks")?.let { ss ->
                if (ss.boolVal("enabled") == true) {
                    encryption = "ss;${ss.str("method") ?: "AES-128-GCM"};${ss.str("password") ?: ""}"
                }
            }
        }
    }

    private fun splitHostPort(endpoint: String): Pair<String, Int>? {
        val trimmed = endpoint.trim()
        if (trimmed.isEmpty()) return null
        return if (trimmed.startsWith("[")) {
            val closeBracket = trimmed.indexOf(']')
            if (closeBracket <= 1 || closeBracket + 2 > trimmed.length || trimmed[closeBracket + 1] != ':') {
                return null
            }
            val host = trimmed.substring(1, closeBracket)
            val port = trimmed.substring(closeBracket + 2).toIntOrNull() ?: return null
            host to port
        } else {
            val colon = trimmed.lastIndexOf(':')
            if (colon <= 0) return null
            val host = trimmed.substring(0, colon)
            val port = trimmed.substring(colon + 1).toIntOrNull() ?: return null
            host to port
        }
    }

    private fun formatReservedField(el: JsonElement?): String {
        if (el == null || el.isJsonNull) return ""
        if (el.isJsonPrimitive) return el.asString.trim()
        if (el.isJsonArray) {
            val ints = el.asJsonArray.mapNotNull { runCatching { it.asInt }.getOrNull() }
            if (ints.size == 3) return ints.joinToString(",")
        }
        return ""
    }

    private fun JsonObject.str(key: String): String? {
        val el = get(key) ?: return null
        if (!el.isJsonPrimitive) return null
        val prim = el.asJsonPrimitive
        if (!prim.isString) return null
        return prim.asString.takeIf { it.isNotBlank() }
    }

    private fun JsonObject.intVal(key: String): Int? {
        val el = get(key) ?: return null
        if (!el.isJsonPrimitive) return null
        val prim = el.asJsonPrimitive
        return when {
            prim.isNumber -> runCatching { prim.asInt }.getOrNull()
            prim.isString -> prim.asString.trim().toIntOrNull()
            else -> null
        }
    }

    private fun JsonObject.boolVal(key: String): Boolean? {
        val el = get(key) ?: return null
        if (!el.isJsonPrimitive) return null
        val prim = el.asJsonPrimitive
        return when {
            prim.isBoolean -> prim.asBoolean
            prim.isString -> prim.asString.trim().equals("true", ignoreCase = true) || prim.asString.trim() == "1"
            prim.isNumber -> runCatching { prim.asInt != 0 }.getOrNull()
            else -> null
        }
    }

    private fun JsonObject.obj(key: String): JsonObject? {
        val el = get(key) ?: return null
        return if (el.isJsonObject) el.asJsonObject else null
    }

    private fun JsonObject.arr(key: String): JsonArray? {
        val el = get(key) ?: return null
        return if (el.isJsonArray) el.asJsonArray else null
    }

    private fun JsonObject.strList(key: String): List<String> {
        val el = get(key) ?: return emptyList()
        return when {
            el.isJsonArray -> el.asJsonArray.mapNotNull {
                if (it.isJsonPrimitive && it.asJsonPrimitive.isString) it.asString.takeIf { s -> s.isNotBlank() }
                else null
            }

            el.isJsonPrimitive && el.asJsonPrimitive.isString -> {
                el.asString.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            }

            else -> emptyList()
        }
    }

    private fun JsonObject.caseInsensitiveStrList(key: String): List<String> {
        for (k in keySet()) {
            if (k.equals(key, ignoreCase = true)) {
                return strList(k)
            }
        }
        return emptyList()
    }
}

package io.nekohasekai.sagernet.ktx

import com.google.gson.JsonParser
import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.Serializable
import io.nekohasekai.sagernet.fmt.http.parseHttp
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria1
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria2
import io.nekohasekai.sagernet.fmt.naive.parseNaive
import io.nekohasekai.sagernet.fmt.parseUniversal
import io.nekohasekai.sagernet.fmt.shadowsocks.parseShadowsocks
import io.nekohasekai.sagernet.fmt.socks.parseSOCKS
import io.nekohasekai.sagernet.fmt.trojan.parseTrojan
import io.nekohasekai.sagernet.fmt.tuic.parseTuic
import io.nekohasekai.sagernet.fmt.trojan_go.parseTrojanGo
import io.nekohasekai.sagernet.fmt.v2ray.parseV2Ray
import io.nekohasekai.sagernet.fmt.wireguard.parseWireGuardUri
import io.nekohasekai.sagernet.group.SubscriptionLinkParser
import moe.matsuri.nb4a.proxy.anytls.parseAnytls
import moe.matsuri.nb4a.utils.JavaUtil.gson
import moe.matsuri.nb4a.utils.Util
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

// JSON & Base64

fun JSONObject.toStringPretty(): String {
    return gson.toJson(JsonParser.parseString(this.toString()))
}

inline fun <reified T : Any> JSONArray.filterIsInstance(): List<T> {
    val list = mutableListOf<T>()
    for (i in 0 until this.length()) {
        if (this[i] is T) list.add(this[i] as T)
    }
    return list
}

inline fun JSONArray.forEach(action: (Int, Any) -> Unit) {
    for (i in 0 until this.length()) {
        action(i, this[i])
    }
}

inline fun JSONObject.forEach(action: (String, Any) -> Unit) {
    for (k in this.keys()) {
        action(k, this.get(k))
    }
}

fun isJsonObjectValid(j: Any): Boolean {
    if (j is JSONObject) return true
    if (j is JSONArray) return true
    try {
        JSONObject(j as String)
    } catch (ex: JSONException) {
        try {
            JSONArray(j)
        } catch (ex1: JSONException) {
            return false
        }
    }
    return true
}

// wtf hutool
fun JSONObject.getStr(name: String): String? {
    val obj = this.opt(name) ?: return null
    if (obj is String) {
        if (obj.isBlank()) {
            return null
        }
        return obj
    } else {
        return null
    }
}

fun JSONObject.getBool(name: String): Boolean? {
    return try {
        getBoolean(name)
    } catch (ignored: Exception) {
        null
    }
}


// Renamed to avoid signature collision with standard getInt
fun JSONObject.getIntNya(name: String): Int? {
    return try {
        getInt(name)
    } catch (ignored: Exception) {
        null
    }
}


fun String.decodeBase64UrlSafe(): String {
    return String(Util.b64Decode(this))
}

// Sub

class SubscriptionFoundException(val link: String) : RuntimeException()

suspend fun parseProxies(text: String): List<AbstractBean> {
    val cleanText = text.removePrefix("\uFEFF")
    val links = cleanText.split('\n')
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }
        .flatMap { it.split(' ') }
    val linksByLine = cleanText.split('\n')
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("//") }

    val entities = ArrayList<AbstractBean>()
    val entitiesByLine = ArrayList<AbstractBean>()

    fun String.parseLink(entities: ArrayList<AbstractBean>) {
        val trimmed = this.trim()
        if (trimmed.isEmpty()) return

        if (trimmed.startsWith("sn://subscription?", ignoreCase = true) ||
            trimmed.startsWith("sn://subscription/?", ignoreCase = true)
        ) {
            throw SubscriptionFoundException(trimmed)
        }
        if (SubscriptionLinkParser.isSubscriptionDeepLink(trimmed)) {
            val parsed = SubscriptionLinkParser.parseSubscriptionLink(trimmed)
            if (parsed != null) {
                throw SubscriptionFoundException(SubscriptionLinkParser.toCanonicalDeepLink(parsed))
            }
        }

        if (trimmed.startsWith("sn://")) {
            Logs.d("Try parse universal link: $trimmed")
            runCatching {
                entities.add(parseUniversal(trimmed))
            }.onFailure {
                Logs.w(it)
            }
        } else if (trimmed.startsWith("socks://") || trimmed.startsWith("socks4://") || trimmed.startsWith("socks4a://") || trimmed.startsWith(
                "socks5://"
            )
        ) {
            Logs.d("Try parse socks link: $trimmed")
            runCatching {
                entities.add(parseSOCKS(trimmed))
            }.onFailure {
                Logs.w(it)
            }
        } else if (trimmed.matches("(?i)(http|https)://.*".toRegex())) {
            Logs.d("Try parse http link: $trimmed")
            runCatching {
                entities.add(parseHttp(trimmed))
            }.onFailure {
                Logs.w(it)
                val clashUrl = HttpUrl.Builder()
                    .scheme("https")
                    .host("install-config")
                    .addQueryParameter("url", trimmed)
                    .build()
                    .toString()
                    .replaceFirst("https://", "clash://")
                throw (SubscriptionFoundException(clashUrl))
            }
        } else if (trimmed.startsWith("vmess://", ignoreCase = true)) {
            Logs.d("Try parse v2ray link: $trimmed")
            runCatching {
                entities.add(parseV2Ray(trimmed))
            }.onFailure {
                Logs.w(it)
            }
        } else if (trimmed.startsWith("vless://", ignoreCase = true)) {
            Logs.d("Try parse vless link: $trimmed")
            runCatching {
                entities.add(parseV2Ray(trimmed))
            }.onFailure {
                Logs.w(it)
            }
        } else if (trimmed.startsWith("trojan://", ignoreCase = true)) {
            Logs.d("Try parse trojan link: $trimmed")
            runCatching {
                entities.add(parseTrojan(trimmed))
            }.onFailure {
                Logs.w(it)
            }
        } else if (trimmed.startsWith("trojan-go://", ignoreCase = true)) {
            Logs.d("Try parse trojan-go link: $trimmed")
            runCatching {
                entities.add(parseTrojanGo(trimmed))
            }.onFailure {
                Logs.w(it)
            }
        } else if (trimmed.startsWith("ss://", ignoreCase = true)) {
            Logs.d("Try parse shadowsocks link: $trimmed")
            runCatching {
                entities.add(parseShadowsocks(trimmed))
            }.onFailure {
                Logs.w(it)
            }
        } else if (trimmed.startsWith("naive+", ignoreCase = true)) {
            Logs.d("Try parse naive link: $trimmed")
            runCatching {
                entities.add(parseNaive(trimmed))
            }.onFailure {
                Logs.w(it)
            }
        } else if (trimmed.startsWith("hysteria://", ignoreCase = true)) {
            Logs.d("Try parse hysteria1 link: $trimmed")
            runCatching {
                entities.add(parseHysteria1(trimmed))
            }.onFailure {
                Logs.w(it)
            }
        } else if (trimmed.startsWith("hysteria2://", ignoreCase = true) || trimmed.startsWith("hy2://", ignoreCase = true)) {
            Logs.d("Try parse hysteria2 link: $trimmed")
            runCatching {
                entities.add(parseHysteria2(trimmed))
            }.onFailure {
                Logs.w(it)
            }
        } else if (trimmed.startsWith("tuic://", ignoreCase = true)) {
            Logs.d("Try parse TUIC link: $trimmed")
            runCatching {
                entities.add(parseTuic(trimmed))
            }.onFailure {
                Logs.w(it)
            }
        } else if (trimmed.startsWith("anytls://", ignoreCase = true)) {
            Logs.d("Try parse anytls link: $trimmed")
            runCatching {
                entities.add(parseAnytls(trimmed))
            }.onFailure {
                Logs.w(it)
            }
        } else if (trimmed.startsWith("wireguard://", ignoreCase = true) || trimmed.startsWith("wg://", ignoreCase = true)) {
            Logs.d("Try parse wireguard link: $trimmed")
            runCatching {
                entities.add(parseWireGuardUri(trimmed))
            }.onFailure {
                Logs.w(it)
            }
        }
    }

    for (link in links) {
        link.parseLink(entities)
    }
    for (link in linksByLine) {
        link.parseLink(entitiesByLine)
    }
//    var isBadLink = false
    if (entities.onEach { it.initializeDefaultValues() }.size == entitiesByLine.onEach { it.initializeDefaultValues() }.size) run test@{
        entities.forEachIndexed { index, bean ->
            val lineBean = entitiesByLine[index]
            if (bean == lineBean && bean.displayName() != lineBean.displayName()) {
//                isBadLink = true
                return@test
            }
        }
    }
    return if (entities.size > entitiesByLine.size) entities else entitiesByLine
}

fun <T : Serializable> T.applyDefaultValues(): T {
    initializeDefaultValues()
    return this
}
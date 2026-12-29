package io.nekohasekai.sagernet.fmt.wireguard

import android.util.Base64
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.utils.Util
import moe.matsuri.nb4a.utils.listByLineOrComma
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

private fun decodePercentPreservingPlus(raw: String): String {
    return runCatching {
        URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8.name())
    }.getOrDefault(raw)
}

private fun parseRawQueryParamsPreservingPlus(encodedQuery: String?): Map<String, String> {
    if (encodedQuery.isNullOrBlank()) return emptyMap()
    val map = LinkedHashMap<String, String>()
    for (pair in encodedQuery.split('&')) {
        val eq = pair.indexOf('=')
        if (eq <= 0) continue
        val key = decodePercentPreservingPlus(pair.substring(0, eq)).lowercase()
        val value = decodePercentPreservingPlus(pair.substring(eq + 1))
        map[key] = value
    }
    return map
}

/**
 * Parses `wireguard://` and `wg://` URIs used by v2rayN, Happ, Hiddify, and Shadowrocket:
 * `wireguard://<privateKey>@<host>:<port>?address=10.0.0.2/32&publickey=<pub>&presharedkey=<psk>&mtu=1420&reserved=1,2,3#name`
 *
 * Splits raw userinfo before `@` and decodes query parameters without turning `+` into space so
 * unencoded Base64 Curve25519 keys containing `+` and `/` parse intact.
 */
fun parseWireGuardUri(link: String): WireGuardBean {
    val trimmed = link.trim()
    val schemeEnd = trimmed.indexOf("://")
    if (schemeEnd <= 0) error("Invalid WireGuard URI: $link")
    val afterScheme = trimmed.substring(schemeEnd + 3)

    // Isolate authority + optional userinfo before '?' or '#'
    val queryOrFragIdx = afterScheme.indexOfFirst { it == '?' || it == '#' }
    val beforeQuery = if (queryOrFragIdx >= 0) afterScheme.substring(0, queryOrFragIdx) else afterScheme
    val restSuffix = if (queryOrFragIdx >= 0) afterScheme.substring(queryOrFragIdx) else ""

    val atIdx = beforeQuery.lastIndexOf('@')
    val rawUserInfo: String?
    val hostPortAndPath: String
    if (atIdx >= 0) {
        rawUserInfo = decodePercentPreservingPlus(beforeQuery.substring(0, atIdx)).takeIf { it.isNotBlank() }
        hostPortAndPath = beforeQuery.substring(atIdx + 1)
    } else {
        rawUserInfo = null
        hostPortAndPath = beforeQuery
    }

    val url = ("https://$hostPortAndPath$restSuffix").toHttpUrlOrNull()
        ?: error("Invalid WireGuard URI: $link")
    val rawParams = parseRawQueryParamsPreservingPlus(url.encodedQuery)

    val privateKeyVal = rawUserInfo
        ?: rawParams["privatekey"]?.takeIf { it.isNotBlank() }
        ?: rawParams["private_key"]?.takeIf { it.isNotBlank() }
        ?: rawParams["secretkey"]?.takeIf { it.isNotBlank() }
        ?: error("Missing WireGuard private key")

    val publicKeyVal = rawParams["publickey"]?.takeIf { it.isNotBlank() }
        ?: rawParams["public_key"]?.takeIf { it.isNotBlank() }
        ?: rawParams["peerpublickey"]?.takeIf { it.isNotBlank() }
        ?: error("Missing WireGuard public key")

    val addresses = (rawParams["address"] ?: rawParams["ip"] ?: "")
        .split(",")
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .joinToString("\n")

    return WireGuardBean().apply {
        serverAddress = url.host
        serverPort = url.port
        privateKey = privateKeyVal
        peerPublicKey = publicKeyVal
        peerPreSharedKey = rawParams["presharedkey"]
            ?: rawParams["pre_shared_key"]
            ?: rawParams["psk"]
            ?: ""
        localAddress = addresses
        mtu = rawParams["mtu"]?.toIntOrNull() ?: 1420
        reserved = rawParams["reserved"] ?: ""
        name = url.fragment ?: ""
    }
}

fun genReserved(anyStr: String): String {
    try {
        val list = anyStr.listByLineOrComma()
        val ba = ByteArray(3)
        if (list.size == 3) {
            list.forEachIndexed { index, s ->
                val i = s
                    .replace("[", "")
                    .replace("]", "")
                    .replace(" ", "")
                    .toIntOrNull() ?: return anyStr
                ba[index] = i.toByte()
            }
            return Util.b64EncodeOneLine(ba)
        } else {
            return anyStr
        }
    } catch (e: Exception) {
        return anyStr
    }
}

fun parseReservedBytes(anyStr: String): List<Int>? {
    val trimmed = anyStr.trim()
    if (trimmed.isEmpty()) return null
    val list = trimmed.listByLineOrComma()
    if (list.size == 3) {
        val parsed = list.map { s ->
            s.replace("[", "").replace("]", "").trim().toIntOrNull()
        }
        if (parsed.all { it != null && it in 0..255 }) {
            return parsed.map { it!! }
        }
    }
    return runCatching {
        val decoded = java.util.Base64.getDecoder().decode(trimmed)
        if (decoded.size == 3) decoded.map { it.toInt() and 0xFF } else null
    }.getOrNull() ?: runCatching {
        val decoded = Base64.decode(trimmed, Base64.DEFAULT)
        if (decoded.size == 3) decoded.map { it.toInt() and 0xFF } else null
    }.getOrNull()
}

fun normalizeWireGuardPrefix(addr: String): String {
    val trimmed = addr.trim()
    if (trimmed.isEmpty() || trimmed.contains("/")) return trimmed
    return if (trimmed.contains(":")) "$trimmed/128" else "$trimmed/32"
}

fun buildSingBoxEndpointWireguardBean(bean: WireGuardBean): SingBoxOptions.Endpoint_WireGuardOptions {
    return SingBoxOptions.Endpoint_WireGuardOptions().apply {
        type = "wireguard"
        address = (bean.localAddress ?: "").listByLineOrComma().map(::normalizeWireGuardPrefix)
        private_key = bean.privateKey
        if (bean.mtu > 0) mtu = bean.mtu
        peers = listOf(SingBoxOptions.Endpoint_WireGuardPeer().apply {
            address = bean.serverAddress
            port = bean.serverPort
            public_key = bean.peerPublicKey
            if (!bean.peerPreSharedKey.isNullOrBlank()) pre_shared_key = bean.peerPreSharedKey
            allowed_ips = listOf("0.0.0.0/0", "::/0")
            if (!bean.reserved.isNullOrBlank()) {
                reserved = parseReservedBytes(bean.reserved)
            }
        })
    }
}

@Deprecated("WireGuard outbound was removed in sing-box 1.13; use buildSingBoxEndpointWireguardBean")
fun buildSingBoxOutboundWireguardBean(bean: WireGuardBean): SingBoxOptions.Outbound_WireGuardOptions {
    return SingBoxOptions.Outbound_WireGuardOptions().apply {
        type = "wireguard"
        server = bean.serverAddress
        server_port = bean.serverPort
        local_address = bean.localAddress.listByLineOrComma()
        private_key = bean.privateKey
        peer_public_key = bean.peerPublicKey
        pre_shared_key = bean.peerPreSharedKey
        mtu = bean.mtu
        if (bean.reserved.isNotBlank()) reserved = genReserved(bean.reserved)
    }
}

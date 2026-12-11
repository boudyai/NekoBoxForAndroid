package io.nekohasekai.sagernet.fmt.wireguard

import android.util.Base64
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.utils.Util
import moe.matsuri.nb4a.utils.listByLineOrComma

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

fun buildSingBoxEndpointWireguardBean(bean: WireGuardBean): SingBoxOptions.Endpoint_WireGuardOptions {
    return SingBoxOptions.Endpoint_WireGuardOptions().apply {
        type = "wireguard"
        address = (bean.localAddress ?: "").listByLineOrComma()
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

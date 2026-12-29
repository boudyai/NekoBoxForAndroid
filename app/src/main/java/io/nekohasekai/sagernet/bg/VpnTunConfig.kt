package io.nekohasekai.sagernet.bg

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.nekohasekai.sagernet.IPv6Mode
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

data class TunPrefix(
    val address: String,
    val prefixLength: Int,
) {
    val isIPv6: Boolean get() = address.contains(':')

    /**
     * Zeroes host bits beyond [prefixLength] so Android's `VpnService.Builder.addRoute`
     * never throws `IllegalArgumentException` on unmasked custom route CIDRs (e.g. `10.0.0.1/8`).
     */
    fun masked(): TunPrefix {
        val inet = parseNumericInetAddress(address) ?: return this
        val orig = inet.address
        val bytes = orig.copyOf()
        val fullBytes = prefixLength / 8
        val remBits = prefixLength % 8
        var idx = fullBytes
        if (idx < bytes.size && remBits > 0) {
            val mask = (0xFF shl (8 - remBits)) and 0xFF
            bytes[idx] = (bytes[idx].toInt() and mask).toByte()
            idx++
        }
        while (idx < bytes.size) {
            bytes[idx++] = 0
        }
        if (bytes.contentEquals(orig)) return this
        val maskedAddr = runCatching { InetAddress.getByAddress(bytes).hostAddress }.getOrNull() ?: address
        return TunPrefix(maskedAddr, prefixLength)
    }

    /**
     * Computes the next host address inside the subnet (e.g. 172.19.0.1/28 -> 172.19.0.2,
     * fdfe:dcba:9876::1/126 -> fdfe:dcba:9876::2) for the TUN router/DNS address.
     */
    fun nextHostAddress(): String? {
        val inet = parseNumericInetAddress(address) ?: return null
        val bytes = inet.address.copyOf()
        for (i in bytes.lastIndex downTo 0) {
            val incremented = (bytes[i].toInt() and 0xFF) + 1
            bytes[i] = (incremented and 0xFF).toByte()
            if (incremented <= 0xFF) break
        }
        return runCatching { InetAddress.getByAddress(bytes).hostAddress }.getOrNull()
    }

    companion object {
        fun parse(cidr: String): TunPrefix? {
            val trimmed = cidr.trim()
            if (trimmed.isEmpty()) return null
            val parts = trimmed.split('/', limit = 2)
            val ip = parts[0].trim()
            val inet = parseNumericInetAddress(ip) ?: return null
            val maxBits = inet.address.size * 8
            val prefixLen = if (parts.size == 2) {
                parts[1].trim().toIntOrNull() ?: return null
            } else {
                maxBits
            }
            if (prefixLen !in 0..maxBits) return null
            return TunPrefix(ip, prefixLen)
        }

        internal fun parseNumericInetAddress(ip: String): InetAddress? {
            if (ip.isBlank()) return null
            // Validate strictly numeric IPv4 or IPv6 so InetAddress.getByName never performs DNS lookup
            val looksV4 = ip.all { it in '0'..'9' || it == '.' } && ip.contains('.')
            val looksV6 = ip.contains(':') && ip.all {
                it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.'
            }
            if (!looksV4 && !looksV6) return null
            return runCatching {
                val parsed = InetAddress.getByName(ip)
                when {
                    looksV4 && parsed is Inet4Address -> parsed
                    looksV6 && parsed is Inet6Address -> parsed
                    else -> null
                }
            }.getOrNull()
        }
    }
}

data class ParsedTunOptions(
    val mtu: Int,
    val inet4Addresses: List<TunPrefix>,
    val inet6Addresses: List<TunPrefix>,
    val inet4RouteAddresses: List<TunPrefix>,
    val inet6RouteAddresses: List<TunPrefix>,
    val inet4RouteExcludeAddresses: List<TunPrefix>,
    val inet6RouteExcludeAddresses: List<TunPrefix>,
    val includePackages: List<String>,
    val excludePackages: List<String>,
    val autoRoute: Boolean,
    val strictRoute: Boolean,
)

data class ParsedTunPlatformHttpProxy(
    val enabled: Boolean,
    val server: String,
    val serverPort: Int,
    val bypassDomains: List<String>,
)

data class VpnRoutePlan(
    val mtu: Int,
    val addresses: List<TunPrefix>,
    val dnsServers: List<String>,
    val includeRoutes: List<TunPrefix>,
    val excludeRoutes: List<TunPrefix>,
)

object VpnTunConfig {

    // RFC private, loopback, CGNAT, link-local, documentation, multicast, and reserved IPv4 ranges.
    // Deliberately excludes 198.18.0.0/15 (used for FakeDNS) and public blocks (112.124.47.0/24, 114.114.114.0/24).
    val API33_BYPASS_LAN_IPV4_EXCLUDES: List<TunPrefix> = listOf(
        TunPrefix("0.0.0.0", 8),
        TunPrefix("10.0.0.0", 8),
        TunPrefix("100.64.0.0", 10),
        TunPrefix("127.0.0.0", 8),
        TunPrefix("169.254.0.0", 16),
        TunPrefix("172.16.0.0", 12),
        TunPrefix("192.0.0.0", 24),
        TunPrefix("192.0.2.0", 24),
        TunPrefix("192.88.99.0", 24),
        TunPrefix("192.168.0.0", 16),
        TunPrefix("198.51.100.0", 24),
        TunPrefix("203.0.113.0", 24),
        TunPrefix("224.0.0.0", 4),
        TunPrefix("240.0.0.0", 4),
    )

    // RFC loopback, ULA, link-local, and multicast IPv6 ranges for API 33+ bypassLan.
    // TUN IPv6 DNS router (/128) and FakeDNS IPv6 (fc00::/18) are re-included via more-specific routes.
    val API33_BYPASS_LAN_IPV6_EXCLUDES: List<TunPrefix> = listOf(
        TunPrefix("::1", 128),
        TunPrefix("fc00::", 7),
        TunPrefix("fe80::", 10),
        TunPrefix("ff00::", 8),
    )

    val FAKEDNS_IPV4_ROUTE = TunPrefix(VpnService.FAKEDNS_VLAN4_CLIENT, 15)
    val FAKEDNS_IPV6_ROUTE = TunPrefix("fc00::", 18)

    fun parseTunOptions(tunOptionsJson: String, fallbackMtu: Int): ParsedTunOptions {
        val root = runCatching {
            if (tunOptionsJson.isBlank()) null else JsonParser.parseString(tunOptionsJson).asJsonObject
        }.getOrNull()

        if (root == null) {
            return ParsedTunOptions(
                mtu = fallbackMtu,
                inet4Addresses = emptyList(),
                inet6Addresses = emptyList(),
                inet4RouteAddresses = emptyList(),
                inet6RouteAddresses = emptyList(),
                inet4RouteExcludeAddresses = emptyList(),
                inet6RouteExcludeAddresses = emptyList(),
                includePackages = emptyList(),
                excludePackages = emptyList(),
                autoRoute = false,
                strictRoute = false,
            )
        }

        val parsedMtu = root.intOrNull("MTU", "mtu")?.takeIf { it > 0 } ?: fallbackMtu
        return ParsedTunOptions(
            mtu = parsedMtu,
            inet4Addresses = root.prefixList("Inet4Address", "inet4_address"),
            inet6Addresses = root.prefixList("Inet6Address", "inet6_address"),
            inet4RouteAddresses = root.prefixList("Inet4RouteAddress", "inet4_route_address"),
            inet6RouteAddresses = root.prefixList("Inet6RouteAddress", "inet6_route_address"),
            inet4RouteExcludeAddresses = root.prefixList("Inet4RouteExcludeAddress", "inet4_route_exclude_address"),
            inet6RouteExcludeAddresses = root.prefixList("Inet6RouteExcludeAddress", "inet6_route_exclude_address"),
            includePackages = root.stringList("IncludePackage", "include_package"),
            excludePackages = root.stringList("ExcludePackage", "exclude_package"),
            autoRoute = root.boolOrFalse("AutoRoute", "auto_route"),
            strictRoute = root.boolOrFalse("StrictRoute", "strict_route"),
        )
    }

    fun parsePlatformHttpProxy(tunPlatformOptionsJson: String): ParsedTunPlatformHttpProxy? {
        val root = runCatching {
            if (tunPlatformOptionsJson.isBlank()) null
            else JsonParser.parseString(tunPlatformOptionsJson).asJsonObject
        }.getOrNull() ?: return null
        val proxyObj = root.get("http_proxy")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: root.get("HTTPProxy")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return null
        val enabled = proxyObj.boolOrFalse("enabled", "Enabled")
        val server = proxyObj.stringOrNull("server", "Server").orEmpty()
        val port = proxyObj.intOrNull("server_port", "ServerPort") ?: 0
        if (!enabled || server.isBlank() || port !in 1..65535) return null
        return ParsedTunPlatformHttpProxy(
            enabled = true,
            server = server,
            serverPort = port,
            bypassDomains = proxyObj.stringList("bypass_domain", "BypassDomain"),
        )
    }

    fun planRoutes(
        tunOptions: ParsedTunOptions,
        apiLevel: Int,
        bypassLan: Boolean,
        ipv6Mode: Int,
        isLockdownEnabled: Boolean,
        legacyBypassPrivateRoutes: List<String> = emptyList(),
    ): VpnRoutePlan {
        // 1. Interface addresses: use tunOptionsJson as the single source of truth.
        val inet4Addrs = if (tunOptions.inet4Addresses.isNotEmpty()) {
            tunOptions.inet4Addresses
        } else if (ipv6Mode != IPv6Mode.ONLY) {
            listOf(TunPrefix(VpnService.PRIVATE_VLAN4_CLIENT, 28))
        } else {
            emptyList()
        }

        val inet6Addrs = when {
            tunOptions.inet6Addresses.isNotEmpty() -> tunOptions.inet6Addresses
            // Always attach a local IPv6 address + sinkhole route even when IPv6Mode.DISABLE
            // so IPv6 traffic on dual-stack networks cannot leak outside the VPN tunnel.
            else -> listOf(TunPrefix(VpnService.PRIVATE_VLAN6_CLIENT, 126))
        }

        val addresses = ArrayList<TunPrefix>(inet4Addrs.size + inet6Addrs.size).apply {
            addAll(inet4Addrs)
            addAll(inet6Addrs)
        }

        // 2. DNS router addresses derived from the configured TUN prefixes.
        val dnsServers = ArrayList<String>(2)
        val dns4 = inet4Addrs.firstOrNull()?.nextHostAddress() ?: VpnService.PRIVATE_VLAN4_ROUTER
        if (inet4Addrs.isNotEmpty()) {
            dnsServers.add(dns4)
        }
        val dns6 = inet6Addrs.firstOrNull()?.nextHostAddress() ?: VpnService.PRIVATE_VLAN6_ROUTER
        if (ipv6Mode != IPv6Mode.DISABLE) {
            dnsServers.add(dns6)
        }

        // 3. Routes: lockdown mode always enforces strict full-tunnel with zero exclusions.
        val effectiveBypassLan = bypassLan && !isLockdownEnabled
        val includeRoutes = ArrayList<TunPrefix>()
        val excludeRoutes = ArrayList<TunPrefix>()

        val hasV4 = inet4Addrs.isNotEmpty()
        val hasV6 = inet6Addrs.isNotEmpty()

        val hasExplicitV4Routes = tunOptions.inet4RouteAddresses.isNotEmpty()
        val hasExplicitV6Routes = tunOptions.inet6RouteAddresses.isNotEmpty()

        if (!effectiveBypassLan) {
            if (hasV4) {
                if (hasExplicitV4Routes) includeRoutes.addAll(tunOptions.inet4RouteAddresses)
                else includeRoutes.add(TunPrefix("0.0.0.0", 0))
            }
            if (hasV6) {
                if (hasExplicitV6Routes) includeRoutes.addAll(tunOptions.inet6RouteAddresses)
                else includeRoutes.add(TunPrefix("::", 0))
            }
        } else if (apiLevel >= 33) {
            // API 33+: full default route + VpnService.Builder.excludeRoute(IpPrefix)
            if (hasV4) {
                if (hasExplicitV4Routes) includeRoutes.addAll(tunOptions.inet4RouteAddresses)
                else includeRoutes.add(TunPrefix("0.0.0.0", 0))
                excludeRoutes.addAll(API33_BYPASS_LAN_IPV4_EXCLUDES)
                // Re-include TUN DNS router (/32) so it wins via LPM over excluded 172.16.0.0/12.
                includeRoutes.add(TunPrefix(dns4, 32))
                includeRoutes.add(FAKEDNS_IPV4_ROUTE)
            }
            if (hasV6) {
                if (hasExplicitV6Routes) includeRoutes.addAll(tunOptions.inet6RouteAddresses)
                else includeRoutes.add(TunPrefix("::", 0))
                excludeRoutes.addAll(API33_BYPASS_LAN_IPV6_EXCLUDES)
                if (ipv6Mode != IPv6Mode.DISABLE) {
                    includeRoutes.add(TunPrefix(dns6, 128))
                    includeRoutes.add(FAKEDNS_IPV6_ROUTE)
                }
            }
        } else {
            // API < 33: excludeRoute() is unavailable; use positive public CIDR list.
            if (hasV4) {
                if (hasExplicitV4Routes) {
                    includeRoutes.addAll(tunOptions.inet4RouteAddresses)
                } else {
                    for (cidr in legacyBypassPrivateRoutes) {
                        TunPrefix.parse(cidr)?.let { includeRoutes.add(it) }
                    }
                }
                includeRoutes.add(TunPrefix(dns4, 32))
                includeRoutes.add(FAKEDNS_IPV4_ROUTE)
            }
            if (hasV6) {
                if (hasExplicitV6Routes) {
                    includeRoutes.addAll(tunOptions.inet6RouteAddresses)
                } else {
                    // https://issuetracker.google.com/issues/149636790
                    includeRoutes.add(TunPrefix("2000::", 3))
                    if (ipv6Mode != IPv6Mode.DISABLE) {
                        includeRoutes.add(TunPrefix(dns6, 128))
                        includeRoutes.add(FAKEDNS_IPV6_ROUTE)
                    }
                }
            }
        }

        // Honor custom tun-in route exclusions from tunOptionsJson on API 33+ when not in lockdown.
        if (apiLevel >= 33 && !isLockdownEnabled) {
            if (hasV4) excludeRoutes.addAll(tunOptions.inet4RouteExcludeAddresses)
            if (hasV6) excludeRoutes.addAll(tunOptions.inet6RouteExcludeAddresses)
        }

        // Whenever any IPv4/IPv6 exclude route is active (whether from bypassLan or custom tunOptions),
        // re-include TUN DNS router and FakeDNS ranges via more-specific routes so LPM keeps them inside VPN.
        if (hasV4 && excludeRoutes.any { !it.isIPv6 }) {
            includeRoutes.add(TunPrefix(dns4, 32))
            includeRoutes.add(FAKEDNS_IPV4_ROUTE)
        }
        if (hasV6 && ipv6Mode != IPv6Mode.DISABLE && excludeRoutes.any { it.isIPv6 }) {
            includeRoutes.add(TunPrefix(dns6, 128))
            includeRoutes.add(FAKEDNS_IPV6_ROUTE)
        }

        return VpnRoutePlan(
            mtu = tunOptions.mtu,
            addresses = addresses.distinct(),
            dnsServers = dnsServers.distinct(),
            includeRoutes = includeRoutes.map { it.masked() }.distinct(),
            excludeRoutes = excludeRoutes.map { it.masked() }.distinct(),
        )
    }

    private fun JsonObject.intOrNull(vararg keys: String): Int? {
        for (k in keys) {
            val el = get(k) ?: continue
            if (el.isJsonPrimitive && el.asJsonPrimitive.isNumber) {
                return runCatching { el.asInt }.getOrNull()
            }
        }
        return null
    }

    private fun JsonObject.boolOrFalse(vararg keys: String): Boolean {
        for (k in keys) {
            val el = get(k) ?: continue
            if (el.isJsonPrimitive && el.asJsonPrimitive.isBoolean) {
                return el.asBoolean
            }
        }
        return false
    }

    private fun JsonObject.stringOrNull(vararg keys: String): String? {
        for (k in keys) {
            val el = get(k) ?: continue
            if (el.isJsonPrimitive && el.asJsonPrimitive.isString) {
                return el.asString
            }
        }
        return null
    }

    private fun JsonObject.stringList(vararg keys: String): List<String> {
        for (k in keys) {
            val el = get(k) ?: continue
            if (el.isJsonArray) {
                return el.asJsonArray.toNonBlankStrings()
            }
        }
        return emptyList()
    }

    private fun JsonObject.prefixList(vararg keys: String): List<TunPrefix> {
        return stringList(*keys).mapNotNull { TunPrefix.parse(it) }
    }

    private fun JsonArray.toNonBlankStrings(): List<String> {
        val out = ArrayList<String>(size())
        for (el in this) {
            if (el.isJsonPrimitive && el.asJsonPrimitive.isString) {
                val s = el.asString.trim()
                if (s.isNotEmpty()) out.add(s)
            }
        }
        return out
    }
}

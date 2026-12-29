package io.nekohasekai.sagernet

import io.nekohasekai.sagernet.bg.TunPrefix
import io.nekohasekai.sagernet.bg.VpnService
import io.nekohasekai.sagernet.bg.VpnTunConfig
import io.nekohasekai.sagernet.database.preference.KeyValuePair
import io.nekohasekai.sagernet.database.preference.RoomPreferenceDataStore
import io.nekohasekai.sagernet.fmt.beanNeedsResolverOnDetour
import io.nekohasekai.sagernet.fmt.collectDirectDnsForceDomains
import io.nekohasekai.sagernet.fmt.resolveProxyChainReversed
import io.nekohasekai.sagernet.fmt.selectChainEntryHop
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import moe.matsuri.nb4a.proxy.config.ConfigBean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import javax.xml.parsers.DocumentBuilderFactory

class VpnNetAndDnsUnitTest {

    private fun findRepoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".")
        repeat(4) {
            if (File(dir, "app/src/main/java").exists()) return dir
            dir = dir.parentFile ?: return dir
        }
        return File(".")
    }

    private fun loadLegacyBypassPrivateRoutes(): List<String> {
        val arraysXml = File(findRepoRoot(), "app/src/main/res/values/arrays.xml")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(arraysXml)
        val arrays = doc.getElementsByTagName("string-array")
        for (i in 0 until arrays.length) {
            val node = arrays.item(i)
            val nameAttr = node.attributes?.getNamedItem("name")?.nodeValue
            if (nameAttr == "bypass_private_route") {
                val out = mutableListOf<String>()
                val children = node.childNodes
                for (j in 0 until children.length) {
                    val child = children.item(j)
                    if (child.nodeName == "item") {
                        out.add(child.textContent.trim())
                    }
                }
                return out
            }
        }
        error("bypass_private_route not found in arrays.xml")
    }

    private fun ipInAnySubnet(ip: String, cidrs: List<TunPrefix>): Boolean {
        val addrBytes = InetAddress.getByName(ip).address
        return cidrs.any { prefix ->
            val netBytes = InetAddress.getByName(prefix.address).address
            if (netBytes.size != addrBytes.size) return@any false
            val fullBytes = prefix.prefixLength / 8
            val remBits = prefix.prefixLength % 8
            for (i in 0 until fullBytes) {
                if (addrBytes[i] != netBytes[i]) return@any false
            }
            if (remBits == 0) return@any true
            val mask = (0xFF shl (8 - remBits)) and 0xFF
            (addrBytes[fullBytes].toInt() and mask) == (netBytes[fullBytes].toInt() and mask)
        }
    }

    private fun hasIp(ips: List<String>, expected: String): Boolean {
        val target = InetAddress.getByName(expected)
        return ips.any { InetAddress.getByName(it) == target }
    }

    private fun hasRoute(routes: List<TunPrefix>, ip: String, prefixLen: Int): Boolean {
        val target = InetAddress.getByName(ip)
        return routes.any { it.prefixLength == prefixLen && InetAddress.getByName(it.address) == target }
    }

    @Test
    fun parseTunOptionsUsesSingleSourceOfTruthWithoutSlash30Mismatch() {
        val tunJson = """
            {
              "MTU": 1420,
              "Inet4Address": ["172.19.0.1/28"],
              "Inet6Address": ["fdfe:dcba:9876::1/126"],
              "AutoRoute": true,
              "StrictRoute": false
            }
        """.trimIndent()

        val parsed = VpnTunConfig.parseTunOptions(tunJson, fallbackMtu = 9000)
        assertEquals(1420, parsed.mtu)
        assertEquals(listOf(TunPrefix("172.19.0.1", 28)), parsed.inet4Addresses)
        assertEquals(listOf(TunPrefix("fdfe:dcba:9876::1", 126)), parsed.inet6Addresses)

        val plan = VpnTunConfig.planRoutes(
            tunOptions = parsed,
            apiLevel = 35,
            bypassLan = false,
            ipv6Mode = IPv6Mode.ENABLE,
            isLockdownEnabled = false,
        )
        // Must preserve /28 from ConfigBuilder/tunOptionsJson instead of legacy hardcoded /30
        assertEquals(1420, plan.mtu)
        assertTrue(plan.addresses.contains(TunPrefix("172.19.0.1", 28)))
        assertFalse(plan.addresses.contains(TunPrefix("172.19.0.1", 30)))
        assertEquals(2, plan.dnsServers.size)
        assertTrue(hasIp(plan.dnsServers, "172.19.0.2"))
        assertTrue(hasIp(plan.dnsServers, "fdfe:dcba:9876::2"))
        assertEquals(listOf(TunPrefix("0.0.0.0", 0), TunPrefix("::", 0)), plan.includeRoutes)
        assertTrue(plan.excludeRoutes.isEmpty())
    }

    @Test
    fun customTunExcludeRoutesWithBypassLanOffReincludeDnsAndMaskHostBits() {
        val tunJson = """
            {
              "MTU": 9000,
              "Inet4Address": ["172.19.0.1/28"],
              "Inet6Address": ["fdfe:dcba:9876::1/126"],
              "Inet4RouteAddress": ["10.0.0.1/8"],
              "Inet4RouteExcludeAddress": ["172.16.0.5/12"],
              "Inet6RouteExcludeAddress": ["fc00::1/7"]
            }
        """.trimIndent()
        val parsed = VpnTunConfig.parseTunOptions(tunJson, fallbackMtu = 9000)

        val plan = VpnTunConfig.planRoutes(
            tunOptions = parsed,
            apiLevel = 34,
            bypassLan = false,
            ipv6Mode = IPv6Mode.ENABLE,
            isLockdownEnabled = false,
        )

        // Custom route CIDRs must have host bits masked to avoid Android Builder.addRoute IAE
        assertTrue(hasRoute(plan.includeRoutes, "10.0.0.0", 8))
        assertTrue(hasRoute(plan.excludeRoutes, "172.16.0.0", 12))
        assertTrue(hasRoute(plan.excludeRoutes, "fc00::", 7))
        // TUN DNS & FakeDNS must be re-included even when bypassLan == false if custom excludes exist
        assertTrue(hasRoute(plan.includeRoutes, "172.19.0.2", 32))
        assertTrue(hasRoute(plan.includeRoutes, "198.18.0.0", 15))
        assertTrue(hasRoute(plan.includeRoutes, "fdfe:dcba:9876::2", 128))
        assertTrue(hasRoute(plan.includeRoutes, "fc00::", 18))
    }

    @Test
    fun nestedChainAndFrontLandingChainsPreserveEntryHopOrder() {
        // Outer([Inner([Entry1, Mid1]), Exit2]) with frontProxy=Front0 (chain) and landingProxy=Land3
        data class Node(val id: Long, val name: String, val children: List<Long>? = null)
        val nodes = mapOf(
            1L to Node(1L, "entry1"),
            2L to Node(2L, "mid1"),
            3L to Node(3L, "exit2"),
            10L to Node(10L, "inner", listOf(1L, 2L)),
            20L to Node(20L, "outer", listOf(10L, 3L)),
            30L to Node(30L, "front0"),
            31L to Node(31L, "frontChain", listOf(30L)),
            40L to Node(40L, "land3"),
        )

        // Without front/landing: forward is [entry1, mid1, exit2] -> reversed is [exit2, mid1, entry1]
        val nested = resolveProxyChainReversed(
            rootId = 20L,
            fetchEntity = { nodes[it] },
            chainChildrenOf = { it.children },
        )
        assertEquals(listOf("exit2", "mid1", "entry1"), nested.map { it.name })

        // With frontChain (ChainBean) & land3: forward [front0, entry1, mid1, exit2, land3] -> reversed [land3, exit2, mid1, entry1, front0]
        val withFrontLanding = resolveProxyChainReversed(
            rootId = 20L,
            frontId = 31L,
            landingId = 40L,
            fetchEntity = { nodes[it] },
            chainChildrenOf = { it.children },
        )
        assertEquals(listOf("land3", "exit2", "mid1", "entry1", "front0"), withFrontLanding.map { it.name })

        // WireGuard exit hop with domain server requires per-detour domain_resolver; IP does not
        assertTrue(beanNeedsResolverOnDetour(WireGuardBean().apply { serverAddress = "wg.exit.example" }))
        assertFalse(beanNeedsResolverOnDetour(WireGuardBean().apply { serverAddress = "1.2.3.4" }))
        assertFalse(beanNeedsResolverOnDetour(VMessBean().apply { serverAddress = "vless.exit.example" }))
    }

    @Test
    fun api33BypassLanUsesExcludeRoutesAndKeepsPublicAndDnsRoutes() {
        val tunJson = """{"MTU":9000,"Inet4Address":["172.19.0.1/28"],"Inet6Address":["fdfe:dcba:9876::1/126"]}"""
        val parsed = VpnTunConfig.parseTunOptions(tunJson, fallbackMtu = 9000)

        val plan = VpnTunConfig.planRoutes(
            tunOptions = parsed,
            apiLevel = 33,
            bypassLan = true,
            ipv6Mode = IPv6Mode.ENABLE,
            isLockdownEnabled = false,
            legacyBypassPrivateRoutes = emptyList(),
        )

        // Default routes included
        assertTrue(plan.includeRoutes.contains(TunPrefix("0.0.0.0", 0)))
        assertTrue(plan.includeRoutes.contains(TunPrefix("::", 0)))
        // TUN DNS routers and FakeDNS ranges explicitly re-included
        assertTrue(hasRoute(plan.includeRoutes, "172.19.0.2", 32))
        assertTrue(hasRoute(plan.includeRoutes, "198.18.0.0", 15))
        assertTrue(hasRoute(plan.includeRoutes, "fdfe:dcba:9876::2", 128))
        assertTrue(hasRoute(plan.includeRoutes, "fc00::", 18))

        // Private LAN excluded via API 33+ excludeRoute()
        assertTrue(ipInAnySubnet("10.0.0.1", plan.excludeRoutes))
        assertTrue(ipInAnySubnet("192.168.1.1", plan.excludeRoutes))
        assertTrue(ipInAnySubnet("172.16.0.1", plan.excludeRoutes))
        assertTrue(ipInAnySubnet("169.254.1.1", plan.excludeRoutes))

        // Public networks (previously wrongly carved out) & FakeDNS are NOT excluded
        assertFalse(ipInAnySubnet("112.124.47.10", plan.excludeRoutes))
        assertFalse(ipInAnySubnet("114.114.114.114", plan.excludeRoutes))
        assertFalse(ipInAnySubnet("198.18.0.10", plan.excludeRoutes))
        assertFalse(ipInAnySubnet("8.8.8.8", plan.excludeRoutes))
    }

    @Test
    fun legacyApiUnder33BypassPrivateRouteFixesPublicHoles() {
        val legacyRoutes = loadLegacyBypassPrivateRoutes()
        assertTrue("Expected simplified legacy bypass_private_route list", legacyRoutes.size <= 125)

        val tunJson = """{"MTU":9000,"Inet4Address":["172.19.0.1/28"]}"""
        val parsed = VpnTunConfig.parseTunOptions(tunJson, fallbackMtu = 9000)

        val plan = VpnTunConfig.planRoutes(
            tunOptions = parsed,
            apiLevel = 31,
            bypassLan = true,
            ipv6Mode = IPv6Mode.DISABLE,
            isLockdownEnabled = false,
            legacyBypassPrivateRoutes = legacyRoutes,
        )

        // API < 33 uses positive includeRoutes and no excludeRoutes
        assertTrue(plan.excludeRoutes.isEmpty())
        // Both previously carved-out public networks now route through VPN
        assertTrue(ipInAnySubnet("112.124.47.1", plan.includeRoutes))
        assertTrue(ipInAnySubnet("114.114.114.114", plan.includeRoutes))
        // Private LAN stays bypassed
        assertFalse(ipInAnySubnet("10.0.0.1", plan.includeRoutes))
        assertFalse(ipInAnySubnet("192.168.1.1", plan.includeRoutes))
        assertFalse(ipInAnySubnet("172.16.0.1", plan.includeRoutes))
        // TUN DNS router and FakeDNS still route into VPN
        assertTrue(ipInAnySubnet("172.19.0.2", plan.includeRoutes))
        assertTrue(ipInAnySubnet("198.18.1.1", plan.includeRoutes))
        // IPv6 sinkhole address + route attached even when IPv6Mode.DISABLE
        assertTrue(plan.addresses.contains(TunPrefix(VpnService.PRIVATE_VLAN6_CLIENT, 126)))
        assertEquals(listOf("172.19.0.2"), plan.dnsServers)
    }

    @Test
    fun lockdownModeForcesFullTunnelWithNoExclusions() {
        val tunJson = """
            {
              "MTU": 9000,
              "Inet4Address": ["172.19.0.1/28"],
              "Inet4RouteExcludeAddress": ["192.168.0.0/16"]
            }
        """.trimIndent()
        val parsed = VpnTunConfig.parseTunOptions(tunJson, fallbackMtu = 9000)

        val plan = VpnTunConfig.planRoutes(
            tunOptions = parsed,
            apiLevel = 35,
            bypassLan = true,
            ipv6Mode = IPv6Mode.DISABLE,
            isLockdownEnabled = true,
        )

        assertEquals(listOf(TunPrefix("0.0.0.0", 0), TunPrefix("::", 0)), plan.includeRoutes)
        assertTrue(plan.excludeRoutes.isEmpty())
    }

    @Test
    fun platformHttpProxyOptionParsesCorrectly() {
        val platformJson = """
            {
              "http_proxy": {
                "enabled": true,
                "server": "127.0.0.1",
                "server_port": 2080,
                "bypass_domain": ["localhost", "internal.lan"]
              }
            }
        """.trimIndent()
        val proxy = VpnTunConfig.parsePlatformHttpProxy(platformJson)
        assertNotNull(proxy)
        assertEquals("127.0.0.1", proxy!!.server)
        assertEquals(2080, proxy.serverPort)
        assertEquals(listOf("localhost", "internal.lan"), proxy.bypassDomains)
    }

    @Test
    fun chainDirectDnsResolvesOnlyEntryHopNotExitOrMiddleHops() {
        val entryHop = VMessBean().apply { serverAddress = "entry.example.com" }
        val middleHop = SOCKSBean().apply { serverAddress = "middle.example.org" }
        val exitHop = VMessBean().apply { serverAddress = "exit.secret.net" }

        // ConfigBuilder.resolveChain() returns hops reversed: [exit, middle, entry]
        val resolvedChain = listOf(exitHop, middleHop, entryHop)
        val selectedEntry = selectChainEntryHop(resolvedChain)
        assertEquals(entryHop, selectedEntry)

        val directDomains = collectDirectDnsForceDomains(
            entryHopBeans = listOfNotNull(selectedEntry),
            remoteDnsUrls = listOf("https://dns.google/dns-query"),
        )

        assertTrue(directDomains.contains("full:entry.example.com"))
        assertTrue(directDomains.contains("full:dns.google"))
        assertFalse("Exit hop domain must NOT be forced through direct/local DNS", directDomains.contains("full:exit.secret.net"))
        assertFalse("Middle hop domain must NOT be forced through direct/local DNS", directDomains.contains("full:middle.example.org"))

        // ConfigBean entry hop extracts server field safely; IP literals are skipped
        val customEntry = ConfigBean().apply { config = """{"type":"vless","server":"custom-entry.example.net"}""" }
        val ipEntry = VMessBean().apply { serverAddress = "1.2.3.4" }
        val customDomains = collectDirectDnsForceDomains(listOf(customEntry, ipEntry))
        assertEquals(listOf("full:custom-entry.example.net"), customDomains)
    }

    @Test
    fun directDnsDefaultIsLocalAndPreservesSavedUserPreference() {
        val repoRoot = findRepoRoot()
        val dataStoreSrc = File(repoRoot, "app/src/main/java/io/nekohasekai/sagernet/database/DataStore.kt").readText()
        assertTrue(
            "DataStore.directDns default must be neutral 'local'",
            dataStoreSrc.contains("""configurationStore.string(Key.DIRECT_DNS) { "local" }""")
        )
        assertFalse(dataStoreSrc.contains("223.5.5.5"))

        // Existing saved user setting in RoomPreferenceDataStore must remain untouched
        val kv = HashMap<String, KeyValuePair>()
        val dao = object : KeyValuePair.Dao {
            override fun all() = kv.values.toList()
            override fun get(key: String) = kv[key]
            override fun put(value: KeyValuePair): Long { kv[value.key] = value; return 1L }
            override fun delete(key: String) = if (kv.remove(key) != null) 1 else 0
            override fun reset(): Int { val n = kv.size; kv.clear(); return n }
            override fun insert(list: List<KeyValuePair>) { list.forEach { kv[it.key] = it } }
        }
        val store = RoomPreferenceDataStore(dao)
        assertEquals("local", store.getString(Key.DIRECT_DNS, "local"))
        store.putString(Key.DIRECT_DNS, "https://dns.quad9.net/dns-query")
        assertEquals("https://dns.quad9.net/dns-query", store.getString(Key.DIRECT_DNS, "local"))
    }

    @Test
    fun manifestAndServicesEliminateLargeHeapAndIndefiniteWakeLock() {
        val repoRoot = findRepoRoot()
        val manifest = File(repoRoot, "app/src/main/AndroidManifest.xml").readText()
        assertFalse("android:largeHeap=\"true\" must be removed", manifest.contains("android:largeHeap=\"true\""))
        assertTrue("VpnService must declare SUPPORTS_ALWAYS_ON", manifest.contains("android.net.VpnService.SUPPORTS_ALWAYS_ON"))

        val vpnSrc = File(repoRoot, "app/src/main/java/io/nekohasekai/sagernet/bg/VpnService.kt").readText()
        val proxySrc = File(repoRoot, "app/src/main/java/io/nekohasekai/sagernet/bg/ProxyService.kt").readText()
        assertFalse("WakelockTimeout suppression must be removed from VpnService", vpnSrc.contains("WakelockTimeout"))
        assertFalse("WakelockTimeout suppression must be removed from ProxyService", proxySrc.contains("WakelockTimeout"))
    }
}

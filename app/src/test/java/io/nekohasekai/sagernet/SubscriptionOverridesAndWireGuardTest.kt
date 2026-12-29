package io.nekohasekai.sagernet

import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria2
import io.nekohasekai.sagernet.fmt.naive.NaiveBean
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.fmt.trojan.parseTrojan
import io.nekohasekai.sagernet.fmt.trojan_go.TrojanGoBean
import io.nekohasekai.sagernet.fmt.tuic.TuicBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.parseV2Ray
import io.nekohasekai.sagernet.group.RawUpdater
import io.nekohasekai.sagernet.ktx.applyDefaultValues
import kotlinx.coroutines.runBlocking
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import moe.matsuri.nb4a.proxy.anytls.parseAnytls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SubscriptionOverridesAndWireGuardTest {

    // --- 1. VLESS overrides ---

    @Test
    fun vlessTlsPreservesUserOverridesWhenOmittedBySubscription() {
        val existing = (parseV2Ray(
            "vless://11111111-2222-3333-4444-555555555555@old.example.com:443?security=tls&sni=old.example.com#VLESS-TLS"
        ) as VMessBean).apply {
            applyDefaultValues()
            utlsFingerprint = "firefox"
            allowInsecure = true
            enableECH = true
            echConfig = "user-ech-base64"
            packetEncoding = 2
            enableMux = true
            muxPadding = true
            muxType = 1
            muxConcurrency = 8
            customOutboundJson = """{"tag":"custom"}"""
            customConfigJson = """{"log":{"level":"warn"}}"""
        }

        val incoming = (parseV2Ray(
            "vless://11111111-2222-3333-4444-555555555555@new.example.com:8443?security=tls&sni=new.example.com#VLESS-TLS"
        ) as VMessBean).applyDefaultValues()

        RawUpdater.applySubscriptionOverrides(listOf(existing), listOf(incoming))

        assertEquals("new.example.com", incoming.serverAddress)
        assertEquals(8443, incoming.serverPort)
        assertEquals("firefox", incoming.utlsFingerprint)
        assertTrue(incoming.allowInsecure)
        assertTrue(incoming.enableECH)
        assertEquals("user-ech-base64", incoming.echConfig)
        assertEquals(2, incoming.packetEncoding)
        assertTrue(incoming.enableMux)
        assertTrue(incoming.muxPadding)
        assertEquals(1, incoming.muxType)
        assertEquals(8, incoming.muxConcurrency)
        assertEquals("""{"tag":"custom"}""", incoming.customOutboundJson)
        assertEquals("""{"log":{"level":"warn"}}""", incoming.customConfigJson)
    }

    @Test
    fun vlessRealityPreservesUserFingerprintWhenSubOmitsFpAndRespectsExplicitFp() {
        val existing = (parseV2Ray(
            "vless://11111111-2222-3333-4444-555555555555@r.example.com:443?security=reality&pbk=PUBKEY&sni=example.org#VLESS-Reality"
        ) as VMessBean).apply {
            applyDefaultValues()
            utlsFingerprint = "firefox"
        }

        // Updated URI omits fp -> parser defaults to implicit "chrome", user's "firefox" must win
        val incomingImplicitFp = (parseV2Ray(
            "vless://11111111-2222-3333-4444-555555555555@r.example.com:443?security=reality&pbk=PUBKEY&sni=example.org#VLESS-Reality"
        ) as VMessBean).applyDefaultValues()
        RawUpdater.applySubscriptionOverrides(listOf(existing), listOf(incomingImplicitFp))
        assertEquals("firefox", incomingImplicitFp.utlsFingerprint)
        assertEquals(existing, incomingImplicitFp)

        // Updated URI explicitly sends fp=safari -> explicit subscription value must win
        val incomingExplicitFp = (parseV2Ray(
            "vless://11111111-2222-3333-4444-555555555555@r.example.com:443?security=reality&pbk=PUBKEY&sni=example.org&fp=safari#VLESS-Reality"
        ) as VMessBean).applyDefaultValues()
        RawUpdater.applySubscriptionOverrides(listOf(existing), listOf(incomingExplicitFp))
        assertEquals("safari", incomingExplicitFp.utlsFingerprint)

        // Updated URI explicitly sends fp=chrome -> explicit "chrome" must win over user's "firefox"
        val incomingExplicitChrome = (parseV2Ray(
            "vless://11111111-2222-3333-4444-555555555555@r.example.com:443?security=reality&pbk=PUBKEY&sni=example.org&fp=chrome#VLESS-Reality"
        ) as VMessBean).applyDefaultValues()
        RawUpdater.applySubscriptionOverrides(listOf(existing), listOf(incomingExplicitChrome))
        assertEquals("chrome", incomingExplicitChrome.utlsFingerprint)
    }

    @Test
    fun vlessDoesNotOverwriteExplicitSubscriptionFieldsWithOldDefaults() {
        val existing = (parseV2Ray(
            "vless://11111111-2222-3333-4444-555555555555@v.example.com:443?security=tls&sni=v.example.com#VLESS-SubExplicit"
        ) as VMessBean).apply {
            applyDefaultValues()
            // Disabled ECH with stale echConfig text must not leak into incoming ECH
            enableECH = false
            echConfig = "stale-disabled-ech"
        }

        val incoming = (parseV2Ray(
            "vless://11111111-2222-3333-4444-555555555555@v.example.com:443?security=tls&sni=v.example.com&fp=ios&allowInsecure=1&packetEncoding=packetaddr&ech=FRESH_ECH#VLESS-SubExplicit"
        ) as VMessBean).applyDefaultValues()

        RawUpdater.applySubscriptionOverrides(listOf(existing), listOf(incoming))

        assertEquals("ios", incoming.utlsFingerprint)
        assertTrue(incoming.allowInsecure)
        assertEquals(1, incoming.packetEncoding)
        assertTrue(incoming.enableECH)
        assertEquals("FRESH_ECH", incoming.echConfig)
    }

    @Test
    fun clashVlessPreservesPacketEncodingOverrideWhenImplicitAndRespectsExplicit() = runBlocking {
        val existing = VMessBean().apply {
            name = "Clash-VLESS"
            alterId = -1
            serverAddress = "v.example.com"
            serverPort = 443
            uuid = "11111111-2222-3333-4444-555555555555"
            applyDefaultValues()
            packetEncoding = 1 // user chose packetaddr
        }

        val clashImplicit = """
            proxies:
              - name: Clash-VLESS
                type: vless
                server: v.example.com
                port: 443
                uuid: 11111111-2222-3333-4444-555555555555
        """.trimIndent()
        val incomingImplicit = RawUpdater.parseRaw(clashImplicit)!!.single() as VMessBean
        RawUpdater.applySubscriptionOverrides(listOf(existing), listOf(incomingImplicit))
        assertEquals(1, incomingImplicit.packetEncoding)

        val clashExplicit = """
            proxies:
              - name: Clash-VLESS
                type: vless
                server: v.example.com
                port: 443
                uuid: 11111111-2222-3333-4444-555555555555
                packet-encoding: xudp
        """.trimIndent()
        val incomingExplicit = RawUpdater.parseRaw(clashExplicit)!!.single() as VMessBean
        RawUpdater.applySubscriptionOverrides(listOf(existing), listOf(incomingExplicit))
        assertEquals(2, incomingExplicit.packetEncoding)
    }

    @Test
    fun muxOverrideWithNullBoxedFieldsDoesNotCauseNullUnboxingOnSerialize() {
        val existing = VMessBean().apply {
            name = "MuxNull"
            enableMux = true
            // muxPadding, muxType, muxConcurrency intentionally null
        }
        val incoming = VMessBean().apply {
            name = "MuxNull"
            applyDefaultValues()
        }
        RawUpdater.preserveUserOverrides(existing, incoming)
        assertTrue(incoming.enableMux)
        assertEquals(false, incoming.muxPadding)
        assertEquals(0, incoming.muxType)
        assertEquals(1, incoming.muxConcurrency)
        // Must serialize cleanly without NullPointerException
        assertEquals(incoming, incoming.clone())
    }

    // --- 2. VMess overrides ---

    @Test
    fun vmessPreservesUserOverridesAndRespectsExplicitClashSettings() = runBlocking {
        val existing = VMessBean().apply {
            name = "VMess-Node"
            serverAddress = "vmess.example.com"
            serverPort = 443
            uuid = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
            security = "tls"
            applyDefaultValues()
            utlsFingerprint = "random"
            allowInsecure = true
            enableECH = true
            echConfig = "vmess-ech"
            enableMux = true
            muxConcurrency = 4
            packetEncoding = 2
            customOutboundJson = """{"domain_strategy":"ipv4_only"}"""
        }

        val clashWithoutOverrides = """
            proxies:
              - name: VMess-Node
                type: vmess
                server: vmess2.example.com
                port: 8443
                uuid: aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee
                alterId: 0
                cipher: auto
                tls: true
        """.trimIndent()
        val parsed = RawUpdater.parseRaw(clashWithoutOverrides)!!
        val incoming = parsed.single() as VMessBean
        RawUpdater.applySubscriptionOverrides(listOf(existing), listOf(incoming))

        assertEquals("vmess2.example.com", incoming.serverAddress)
        assertEquals(8443, incoming.serverPort)
        assertEquals("random", incoming.utlsFingerprint)
        assertTrue(incoming.allowInsecure)
        assertTrue(incoming.enableECH)
        assertEquals("vmess-ech", incoming.echConfig)
        assertTrue(incoming.enableMux)
        assertEquals(4, incoming.muxConcurrency)
        assertEquals("""{"domain_strategy":"ipv4_only"}""", incoming.customOutboundJson)

        // When Clash explicitly specifies client-fingerprint and smux, keep subscription values
        val clashWithExplicit = """
            proxies:
              - name: VMess-Node
                type: vmess
                server: vmess2.example.com
                port: 8443
                uuid: aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee
                alterId: 0
                cipher: auto
                tls: true
                client-fingerprint: safari
                smux:
                  enabled: true
                  max-streams: 12
                  padding: true
        """.trimIndent()
        val incomingExplicit = RawUpdater.parseRaw(clashWithExplicit)!!.single() as VMessBean
        RawUpdater.applySubscriptionOverrides(listOf(existing), listOf(incomingExplicit))

        assertEquals("safari", incomingExplicit.utlsFingerprint)
        assertTrue(incomingExplicit.enableMux)
        assertEquals(12, incomingExplicit.muxConcurrency)
        assertTrue(incomingExplicit.muxPadding)
    }

    // --- 3. Trojan overrides ---

    @Test
    fun trojanPreservesUserOverridesAndRespectsExplicitParams() {
        val existing = parseTrojan(
            "trojan://secret@t.example.com:443?sni=t.example.com#Trojan-Node"
        ).apply {
            applyDefaultValues()
            utlsFingerprint = "firefox"
            allowInsecure = true
            enableECH = true
            echConfig = "trojan-ech"
            enableMux = true
            muxConcurrency = 6
            customConfigJson = """{"experimental":{}}"""
        }

        val incomingPlain = parseTrojan(
            "trojan://secret2@t.example.com:8443?sni=t.example.com#Trojan-Node"
        ).applyDefaultValues()
        RawUpdater.applySubscriptionOverrides(listOf(existing), listOf(incomingPlain))

        assertEquals("secret2", incomingPlain.password)
        assertEquals(8443, incomingPlain.serverPort)
        assertEquals("firefox", incomingPlain.utlsFingerprint)
        assertTrue(incomingPlain.allowInsecure)
        assertTrue(incomingPlain.enableECH)
        assertEquals("trojan-ech", incomingPlain.echConfig)
        assertTrue(incomingPlain.enableMux)
        assertEquals(6, incomingPlain.muxConcurrency)
        assertEquals("""{"experimental":{}}""", incomingPlain.customConfigJson)

        val incomingWithFp = parseTrojan(
            "trojan://secret2@t.example.com:8443?sni=t.example.com&fp=edge#Trojan-Node"
        ).applyDefaultValues()
        RawUpdater.applySubscriptionOverrides(listOf(existing), listOf(incomingWithFp))

        assertEquals("edge", incomingWithFp.utlsFingerprint)
        assertTrue(incomingWithFp.allowInsecure)
    }

    // --- 4. Hysteria2 (and Hysteria1) overrides ---

    @Test
    fun hysteria2PreservesBandwidthAndFlagsWhenOmittedAndRespectsExplicitClashBandwidth() = runBlocking {
        val existing = parseHysteria2(
            "hy2://pass@hy.example.com:443?sni=hy.example.com#HY2-Node"
        ).apply {
            applyDefaultValues()
            uploadMbps = 50
            downloadMbps = 250
            allowInsecure = true
            disableMtuDiscovery = true
            hopInterval = 30
            customOutboundJson = """{"fast_open":true}"""
        }

        // Standard hy2 URI carries no bandwidth / mtu / hopInterval -> preserve all user overrides
        val incomingUri = parseHysteria2(
            "hy2://newpass@hy.example.com:8443?sni=hy.example.com#HY2-Node"
        ).applyDefaultValues()
        RawUpdater.applySubscriptionOverrides(listOf(existing), listOf(incomingUri))

        assertEquals("newpass", incomingUri.authPayload)
        assertEquals("8443", incomingUri.serverPorts)
        assertEquals(50, incomingUri.uploadMbps)
        assertEquals(250, incomingUri.downloadMbps)
        assertTrue(incomingUri.allowInsecure)
        assertTrue(incomingUri.disableMtuDiscovery)
        assertEquals(30, incomingUri.hopInterval)
        assertEquals("""{"fast_open":true}""", incomingUri.customOutboundJson)

        // Clash YAML explicitly provides up/down -> explicit bandwidth must win
        val clashHy2 = """
            proxies:
              - name: HY2-Node
                type: hysteria2
                server: hy.example.com
                port: 443
                password: pass
                up: 100 Mbps
                down: 500 Mbps
        """.trimIndent()
        val incomingClash = RawUpdater.parseRaw(clashHy2)!!.single() as HysteriaBean
        RawUpdater.applySubscriptionOverrides(listOf(existing), listOf(incomingClash))

        assertEquals(100, incomingClash.uploadMbps)
        assertEquals(500, incomingClash.downloadMbps)
        assertTrue(incomingClash.allowInsecure)
        assertTrue(incomingClash.disableMtuDiscovery)
        assertEquals(30, incomingClash.hopInterval)
    }

    @Test
    fun hysteria1DefaultBandwidthDoesNotLeakIntoHysteria2() {
        val existingHy1 = HysteriaBean().apply {
            name = "HY-Migrated"
            protocolVersion = 1
            serverAddress = "hy.example.com"
            serverPorts = "443"
            applyDefaultValues() // uploadMbps=10, downloadMbps=50 defaults
        }
        val incomingHy2 = parseHysteria2(
            "hy2://pass@hy.example.com:443#HY-Migrated"
        ).applyDefaultValues()

        RawUpdater.applySubscriptionOverrides(listOf(existingHy1), listOf(incomingHy2))

        assertEquals(0, incomingHy2.uploadMbps)
        assertEquals(0, incomingHy2.downloadMbps)
        assertFalse(incomingHy2.allowInsecure)
    }

    // --- 5. AnyTLS overrides ---

    @Test
    fun anyTlsPreservesUserOverridesAndRespectsExplicitUriParams() {
        val existing = parseAnytls(
            "anytls://pass@any.example.com:443?sni=any.example.com#AnyTLS-Node"
        ).apply {
            applyDefaultValues()
            utlsFingerprint = "firefox"
            allowInsecure = true
            echConfig = "-----BEGIN ECH CONFIGS-----\nAAAA\n-----END ECH CONFIGS-----"
            customOutboundJson = """{"idle_session_check_interval":"30s"}"""
        }

        val incomingPlain = parseAnytls(
            "anytls://newpass@any.example.com:8443?sni=any.example.com#AnyTLS-Node"
        ).applyDefaultValues()
        RawUpdater.applySubscriptionOverrides(listOf(existing), listOf(incomingPlain))

        assertEquals("newpass", incomingPlain.password)
        assertEquals(8443, incomingPlain.serverPort)
        assertEquals("firefox", incomingPlain.utlsFingerprint)
        assertTrue(incomingPlain.allowInsecure)
        assertEquals(existing.echConfig, incomingPlain.echConfig)
        assertEquals("""{"idle_session_check_interval":"30s"}""", incomingPlain.customOutboundJson)

        // Explicit fp=safari in updated subscription must win
        val incomingExplicit = parseAnytls(
            "anytls://newpass@any.example.com:8443?sni=any.example.com&fp=safari#AnyTLS-Node"
        ).applyDefaultValues()
        RawUpdater.applySubscriptionOverrides(listOf(existing), listOf(incomingExplicit))

        assertEquals("safari", incomingExplicit.utlsFingerprint)
        assertTrue(incomingExplicit.allowInsecure)
        assertEquals(existing.echConfig, incomingExplicit.echConfig)
    }

    // --- 6. Other beans and cross-type safety ---

    @Test
    fun otherBeansPreserveFeatureSettingsAndCrossTypeDoesNotCrash() {
        val ssOld = ShadowsocksBean().apply {
            name = "SS"
            applyDefaultValues()
            sUoT = true
        }
        val ssNew = ShadowsocksBean().apply {
            name = "SS"
            applyDefaultValues()
        }
        RawUpdater.preserveUserOverrides(ssOld, ssNew)
        assertTrue(ssNew.sUoT)

        val tgOld = TrojanGoBean().apply {
            name = "TG"
            applyDefaultValues()
            allowInsecure = true
        }
        val tgNew = TrojanGoBean().apply {
            name = "TG"
            applyDefaultValues()
        }
        RawUpdater.preserveUserOverrides(tgOld, tgNew)
        assertTrue(tgNew.allowInsecure)

        val tuicOld = TuicBean().apply {
            name = "TUIC"
            applyDefaultValues()
            allowInsecure = true
            reduceRTT = true
        }
        val tuicNew = TuicBean().apply {
            name = "TUIC"
            applyDefaultValues()
        }
        RawUpdater.preserveUserOverrides(tuicOld, tuicNew)
        assertTrue(tuicNew.allowInsecure)
        assertTrue(tuicNew.reduceRTT)

        val socksOld = SOCKSBean().apply {
            name = "SOCKS"
            applyDefaultValues()
            sUoT = true
        }
        val socksNew = SOCKSBean().apply {
            name = "SOCKS"
            applyDefaultValues()
        }
        RawUpdater.preserveUserOverrides(socksOld, socksNew)
        assertTrue(socksNew.sUoT)

        val naiveOld = NaiveBean().apply {
            name = "Naive"
            applyDefaultValues()
            sUoT = true
        }
        val naiveNew = NaiveBean().apply {
            name = "Naive"
            applyDefaultValues()
        }
        RawUpdater.preserveUserOverrides(naiveOld, naiveNew)
        assertTrue(naiveNew.sUoT)

        // Cross-type update (same displayName changed protocol) preserves only AbstractBean custom JSON
        val vmessOld = VMessBean().apply {
            name = "Migrated"
            applyDefaultValues()
            utlsFingerprint = "firefox"
            customOutboundJson = """{"x":1}"""
        }
        val hy2New = HysteriaBean().apply {
            name = "Migrated"
            applyDefaultValues()
        }
        RawUpdater.preserveUserOverrides(vmessOld, hy2New)
        assertEquals("""{"x":1}""", hy2New.customOutboundJson)
    }

    // --- 7. WireGuard INI parser (without ini4j) ---

    @Test
    fun parseWireGuardIniHandlesBase64KeysCommentsMultiAddressAndMultiplePeers() {
        val conf = """
            # WireGuard config
            [Interface]
            PrivateKey = cHJpdmF0ZUtleUJhc2U2NDEyMzQ1Njc4OTAxMjM0NTY== ; inline comment
            Address = 10.0.0.2/32, fd00::2/128
            Address = 10.0.0.3/32
            MTU = 1280 # custom mtu

            [Peer] # first peer
            PublicKey = cHVibGljS2V5MQ==
            PresharedKey = cHNrMQ==
            Endpoint = vpn1.example.com:51820

            [Peer]
            PublicKey = cHVibGljS2V5Mg==
            Endpoint = [2001:db8::1]:51821
        """.trimIndent()

        val peers = RawUpdater.parseWireGuard(conf)
        assertEquals(2, peers.size)

        val first = peers[0]
        assertEquals("cHJpdmF0ZUtleUJhc2U2NDEyMzQ1Njc4OTAxMjM0NTY==", first.privateKey)
        assertEquals("10.0.0.2/32\nfd00::2/128\n10.0.0.3/32", first.localAddress)
        assertEquals(1280, first.mtu)
        assertEquals("vpn1.example.com", first.serverAddress)
        assertEquals(51820, first.serverPort)
        assertEquals("cHVibGljS2V5MQ==", first.peerPublicKey)
        assertEquals("cHNrMQ==", first.peerPreSharedKey)

        val second = peers[1]
        assertEquals("2001:db8::1", second.serverAddress)
        assertEquals(51821, second.serverPort)
        assertEquals("cHVibGljS2V5Mg==", second.peerPublicKey)
        assertEquals("", second.peerPreSharedKey)
    }

    @Test
    fun parseWireGuardIniHandlesUtf8BomAndLastWinsOnDuplicateKeys() {
        val conf = "\uFEFF" + """
            [Interface]
            PrivateKey = firstKey==
            PrivateKey = lastKey==
            Address = 10.0.0.2/32
            MTU = 1420
            MTU = 1280

            [Peer]
            PublicKey = firstPub==
            PublicKey = lastPub==
            Endpoint = old.example.com:51820
            Endpoint = new.example.com:51821
        """.trimIndent()

        val peer = RawUpdater.parseWireGuard(conf).single()
        assertEquals("lastKey==", peer.privateKey)
        assertEquals(1280, peer.mtu)
        assertEquals("lastPub==", peer.peerPublicKey)
        assertEquals("new.example.com", peer.serverAddress)
        assertEquals(51821, peer.serverPort)
    }

    @Test
    fun parseWireGuardIniRejectsMissingSectionsOrAddress() {
        try {
            RawUpdater.parseWireGuard("[Peer]\nPublicKey = abc=\nEndpoint = 1.2.3.4:51820")
            fail("Expected missing Interface error")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("Interface"))
        }

        try {
            RawUpdater.parseWireGuard("[Interface]\nPrivateKey = abc=\n[Peer]\nPublicKey = def=\nEndpoint = 1.2.3.4:51820")
            fail("Expected empty Address error")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("Address", ignoreCase = true))
        }

        try {
            RawUpdater.parseWireGuard("[Interface]\nPrivateKey = abc=\nAddress = 10.0.0.2/32")
            fail("Expected missing Peer error")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("Peer"))
        }
    }
}

package io.nekohasekai.sagernet

import io.nekohasekai.sagernet.fmt.AbstractBean
import io.nekohasekai.sagernet.fmt.http.HttpBean
import io.nekohasekai.sagernet.fmt.http.parseHttp
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.fmt.hysteria.hopPortsToSingboxList
import io.nekohasekai.sagernet.fmt.hysteria.parseHysteria2
import io.nekohasekai.sagernet.fmt.shadowsocks.ShadowsocksBean
import io.nekohasekai.sagernet.fmt.socks.SOCKSBean
import io.nekohasekai.sagernet.fmt.socks.parseSOCKS
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.fmt.trojan.parseTrojan
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.fmt.v2ray.buildSingBoxOutboundStandardV2RayBean
import io.nekohasekai.sagernet.fmt.v2ray.parseV2Ray
import io.nekohasekai.sagernet.fmt.wireguard.WireGuardBean
import io.nekohasekai.sagernet.fmt.wireguard.buildSingBoxEndpointWireguardBean
import io.nekohasekai.sagernet.fmt.wireguard.parseWireGuardUri
import io.nekohasekai.sagernet.group.RawUpdater
import io.nekohasekai.sagernet.group.SubscriptionLinkParser
import io.nekohasekai.sagernet.group.XrayJsonParser
import io.nekohasekai.sagernet.ktx.SubscriptionFoundException
import io.nekohasekai.sagernet.ktx.parseProxies
import kotlinx.coroutines.runBlocking
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.proxy.config.ConfigBean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class XraySubscriptionTest {

    // --- 1. Xray / V2Ray JSON subscriptions ---

    @Test
    fun parseXrayJsonArrayOfConfigsWithRealityWsGrpcAndWireguard() {
        val xraySubJson = """
            [
              {
                "remarks": "DE-Reality",
                "outbounds": [
                  {
                    "tag": "proxy",
                    "protocol": "vless",
                    "settings": {
                      "vnext": [
                        {
                          "address": "de.example.com",
                          "port": 443,
                          "users": [
                            {
                              "id": "11111111-2222-3333-4444-555555555555",
                              "flow": "xtls-rprx-vision-udp443",
                              "encryption": "none"
                            }
                          ]
                        }
                      ]
                    },
                    "streamSettings": {
                      "network": "raw",
                      "security": "reality",
                      "realitySettings": {
                        "serverName": "www.microsoft.com",
                        "fingerprint": "firefox",
                        "publicKey": "pubKey12345",
                        "shortId": "abcd12"
                      }
                    }
                  },
                  { "tag": "direct", "protocol": "freedom" },
                  { "tag": "block", "protocol": "blackhole" }
                ]
              },
              {
                "remarks": "NL-WS-TLS",
                "outbounds": [
                  {
                    "tag": "proxy",
                    "protocol": "vmess",
                    "settings": {
                      "vnext": [
                        {
                          "address": "nl.example.com",
                          "port": 8443,
                          "users": [
                            { "id": "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", "alterId": 0, "security": "auto" }
                          ]
                        }
                      ]
                    },
                    "streamSettings": {
                      "network": "ws",
                      "security": "tls",
                      "wsSettings": {
                        "path": "/ws?ed=2048",
                        "headers": { "Host": "cdn.nl.example.com" }
                      },
                      "tlsSettings": {
                        "serverName": "cdn.nl.example.com",
                        "alpn": ["h2", "http/1.1"],
                        "allowInsecure": false,
                        "fingerprint": "chrome"
                      }
                    },
                    "mux": { "enabled": true, "concurrency": 8 }
                  }
                ]
              },
              {
                "remarks": "US-Trojan-gRPC",
                "outbounds": [
                  {
                    "tag": "proxy",
                    "protocol": "trojan",
                    "settings": {
                      "servers": [
                        { "address": "us.example.com", "port": 443, "password": "secret:password" }
                      ]
                    },
                    "streamSettings": {
                      "network": "grpc",
                      "security": "tls",
                      "grpcSettings": { "serviceName": "my-grpc-svc" },
                      "tlsSettings": { "serverName": "us.example.com", "allowInsecure": true }
                    }
                  }
                ]
              },
              {
                "remarks": "WG-Node",
                "outbounds": [
                  {
                    "tag": "proxy",
                    "protocol": "wireguard",
                    "settings": {
                      "secretKey": "privKeyBase64==",
                      "address": ["10.0.0.2/32", "fd00::2/128"],
                      "mtu": 1280,
                      "reserved": [1, 2, 3],
                      "peers": [
                        {
                          "endpoint": "wg.example.com:51820",
                          "publicKey": "peerPubKey==",
                          "preSharedKey": "psk=="
                        }
                      ]
                    }
                  }
                ]
              }
            ]
        """.trimIndent()

        val beans = XrayJsonParser.parseJsonText(xraySubJson)
        assertNotNull(beans)
        assertEquals(4, beans!!.size)

        val vless = beans[0] as VMessBean
        assertTrue(vless.isVLESS)
        assertEquals("DE-Reality", vless.name)
        assertEquals("de.example.com", vless.serverAddress)
        assertEquals(443, vless.serverPort)
        assertEquals("11111111-2222-3333-4444-555555555555", vless.uuid)
        assertEquals("xtls-rprx-vision", vless.encryption)
        assertEquals("tcp", vless.type)
        assertEquals("tls", vless.security)
        assertEquals("www.microsoft.com", vless.sni)
        assertEquals("firefox", vless.utlsFingerprint)
        assertEquals("pubKey12345", vless.realityPubKey)
        assertEquals("abcd12", vless.realityShortId)

        // Verify converted bean builds a valid sing-box v1.14 VLESS outbound
        val sbVless = buildSingBoxOutboundStandardV2RayBean(vless, globalAllowInsecure = false) as SingBoxOptions.Outbound_VLESSOptions
        assertEquals("vless", sbVless.type)
        assertEquals("xtls-rprx-vision", sbVless.flow)
        assertEquals(true, sbVless.tls.reality.enabled)
        assertEquals("pubKey12345", sbVless.tls.reality.public_key)

        val vmess = beans[1] as VMessBean
        assertFalse(vmess.isVLESS)
        assertEquals("NL-WS-TLS", vmess.name)
        assertEquals("ws", vmess.type)
        assertEquals("/ws?ed=2048", vmess.path)
        assertEquals("cdn.nl.example.com", vmess.host)
        assertEquals("h2\nhttp/1.1", vmess.alpn)
        // Xray v1.mux.cool must NOT be mapped to incompatible sing-mux
        assertFalse(vmess.enableMux)

        val trojan = beans[2] as TrojanBean
        assertEquals("US-Trojan-gRPC", trojan.name)
        assertEquals("secret:password", trojan.password)
        assertEquals("grpc", trojan.type)
        assertEquals("my-grpc-svc", trojan.path)
        assertTrue(trojan.allowInsecure)

        val wg = beans[3] as WireGuardBean
        assertEquals("WG-Node", wg.name)
        assertEquals("wg.example.com", wg.serverAddress)
        assertEquals(51820, wg.serverPort)
        assertEquals("10.0.0.2/32\nfd00::2/128", wg.localAddress)
        assertEquals("1,2,3", wg.reserved)
        val sbWg = buildSingBoxEndpointWireguardBean(wg)
        assertEquals("wireguard", sbWg.type)
        assertEquals(listOf(1, 2, 3), sbWg.peers[0].reserved)
    }

    @Test
    fun parseBase64EncodedXrayJsonAndInlineMetadata() = runBlocking {
        val xrayJson = """
            {
              "remarks": "Base64-Xray",
              "outbounds": [
                {
                  "tag": "proxy",
                  "protocol": "shadowsocks",
                  "settings": {
                    "servers": [
                      { "address": "ss.example.com", "port": 8388, "method": "2022-blake3-aes-128-gcm", "password": "pw" }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()
        val encoded = Base64.getEncoder().encodeToString(xrayJson.toByteArray(StandardCharsets.UTF_8))
        val titleB64 = Base64.getEncoder().encodeToString("My Xray Sub 🚀".toByteArray(StandardCharsets.UTF_8))
        val payload = """
            #profile-title: base64:$titleB64
            #subscription-userinfo: upload=1024; download=2048; total=1048576; expire=1893456000
            #profile-update-interval: 12
            $encoded
        """.trimIndent()

        val result = RawUpdater.parseRawWithMeta(payload)
        assertNotNull(result)
        val (beans, meta) = result!!
        assertEquals(1, beans.size)
        val ss = beans[0] as ShadowsocksBean
        assertEquals("Base64-Xray", ss.name)
        assertEquals("ss.example.com", ss.serverAddress)
        assertEquals(8388, ss.serverPort)
        assertEquals("My Xray Sub 🚀", meta.title)
        assertEquals("upload=1024; download=2048; total=1048576; expire=1893456000", meta.userinfo)
        assertEquals(12, meta.updateIntervalHours)
    }

    @Test
    fun parseSip008AndSingBoxEndpointsJson() {
        val sip008 = """
            {
              "version": 1,
              "servers": [
                {
                  "id": "1",
                  "remarks": "SIP008-HK",
                  "server": "hk.example.com",
                  "server_port": 443,
                  "password": "pass",
                  "method": "chacha20-ietf-poly1305",
                  "plugin": "simple-obfs",
                  "plugin_opts": "obfs=tls;obfs-host=bing.com"
                }
              ]
            }
        """.trimIndent()
        val ssBeans = XrayJsonParser.parseJsonText(sip008)!!
        assertEquals(1, ssBeans.size)
        val ss = ssBeans[0] as ShadowsocksBean
        assertEquals("SIP008-HK", ss.name)
        assertTrue(ss.plugin.startsWith("obfs-local;"))

        val singBoxV14 = """
            {
              "endpoints": [
                {
                  "type": "wireguard",
                  "tag": "wg-ep",
                  "address": ["172.16.0.2/32"],
                  "private_key": "priv==",
                  "peers": [
                    { "address": "1.2.3.4", "port": 2408, "public_key": "pub==", "reserved": [10, 20, 30] }
                  ]
                }
              ],
              "outbounds": [
                { "type": "vless", "tag": "sb-vless", "server": "sb.example.com", "server_port": 443, "uuid": "u1" },
                { "type": "direct", "tag": "direct" }
              ]
            }
        """.trimIndent()
        val sbBeans = XrayJsonParser.parseJsonText(singBoxV14)!!
        assertEquals(2, sbBeans.size)
        val wg = sbBeans[0] as WireGuardBean
        assertEquals("wg-ep", wg.name)
        assertEquals("10,20,30", wg.reserved)
        val cb = sbBeans[1] as ConfigBean
        assertEquals("sb-vless", cb.name)
    }

    @Test
    fun parseRawReturnsNullOnHtmlOrEmptyJsonInsteadOfWipingGroup() = runBlocking {
        assertNull(RawUpdater.parseRaw("<html><body><h1>403 Forbidden</h1></body></html>"))
        assertNull(RawUpdater.parseRaw("""{"outbounds": [{"protocol": "freedom", "tag": "direct"}]}"""))
        assertNull(RawUpdater.parseRaw("   \n  "))
    }

    // --- 2. Universal Subscription Deep Links ---

    @Test
    fun parseAllPopularXraySubscriptionDeepLinks() {
        val target = "https://panel.example.com/sub/abc123?format=xray"

        val cases = listOf(
            "v2raytun://import/$target#MyV2RayTun" to "MyV2RayTun",
            "happ://add/$target#MyHapp" to "MyHapp",
            "hiddify://import/$target#MyHiddify" to "MyHiddify",
            "streisand://import/$target#MyStreisand" to "MyStreisand",
            "sing-box://import-remote-profile?url=https%3A%2F%2Fpanel.example.com%2Fsub%2Fabc123%3Fformat%3Dxray#MySingBox" to "MySingBox",
            "clash://install-config?url=https%3A%2F%2Fpanel.example.com%2Fsub%2Fabc123%3Fformat%3Dxray&name=MyClash" to "MyClash",
            "clashmeta://install-config?url=https%3A%2F%2Fpanel.example.com%2Fsub%2Fabc123%3Fformat%3Dxray&name=MyMeta" to "MyMeta",
            "v2box://install-sub?url=https%3A%2F%2Fpanel.example.com%2Fsub%2Fabc123%3Fformat%3Dxray&name=MyV2Box" to "MyV2Box",
            "v2rayng://install-sub?url=https%3A%2F%2Fpanel.example.com%2Fsub%2Fabc123%3Fformat%3Dxray&name=MyNG" to "MyNG",
            "sn://subscription?url=https%3A%2F%2Fpanel.example.com%2Fsub%2Fabc123%3Fformat%3Dxray&name=MySN" to "MySN",
        )
        for ((deepLink, expectedName) in cases) {
            assertTrue("Should detect deep link: $deepLink", SubscriptionLinkParser.isSubscriptionDeepLink(deepLink))
            val parsed = SubscriptionLinkParser.parseSubscriptionLink(deepLink)
            assertNotNull("Should parse deep link: $deepLink", parsed)
            assertEquals(target, parsed!!.url)
            assertEquals(expectedName, parsed.name)
        }

        val subB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(target.toByteArray(StandardCharsets.UTF_8))
        val subParsed = SubscriptionLinkParser.parseSubscriptionLink("sub://$subB64#SubName")
        assertNotNull(subParsed)
        assertEquals(target, subParsed!!.url)
        assertEquals("SubName", subParsed.name)

        val srParsed = SubscriptionLinkParser.parseSubscriptionLink("shadowrocket://add/sub://$subB64?remark=SRName")
        assertNotNull(srParsed)
        assertEquals(target, srParsed!!.url)
        assertEquals("SRName", srParsed.name)

        // Direct shadowrocket://add/https://... wrapper and canonical round-trip
        val srDirect = "shadowrocket://add/$target#SRDirect"
        assertTrue(SubscriptionLinkParser.isSubscriptionDeepLink(srDirect))
        val srDirectParsed = SubscriptionLinkParser.parseSubscriptionLink(srDirect)
        assertEquals(target, srDirectParsed!!.url)
        assertEquals("SRDirect", srDirectParsed.name)

        val canonical = SubscriptionLinkParser.toCanonicalDeepLink(srDirectParsed)
        assertTrue("Canonical link must re-detect as deep link: $canonical", SubscriptionLinkParser.isSubscriptionDeepLink(canonical))
        val reparsed = SubscriptionLinkParser.parseSubscriptionLink(canonical)
        assertEquals(target, reparsed!!.url)
        assertEquals("SRDirect", reparsed.name)

        // Security: reject file:// and content:// in deep links (both parse and detect)
        assertFalse(SubscriptionLinkParser.isSubscriptionDeepLink("happ://add/file:///etc/passwd"))
        assertNull(SubscriptionLinkParser.parseSubscriptionLink("happ://add/file:///etc/passwd"))
        assertFalse(SubscriptionLinkParser.isSubscriptionDeepLink("sing-box://import-remote-profile?url=content%3A%2F%2Fsecret"))
        assertNull(SubscriptionLinkParser.parseSubscriptionLink("sing-box://import-remote-profile?url=content%3A%2F%2Fsecret"))
    }

    @Test
    fun parseHttpTreatsRootQueryUrlsAsSubscriptionsNotHttpProxy() = runBlocking {
        // Real HTTP proxy still parses
        val proxy = parseHttp("https://user:pass@proxy.example.com:8443?sni=proxy.example.com#MyProxy")
        assertEquals("proxy.example.com", proxy.serverAddress)
        assertEquals(8443, proxy.serverPort)

        // Subscription URL on root path with ?token= must trigger SubscriptionFoundException
        try {
            parseProxies("https://sub.example.com/?token=secret123")
            fail("Expected SubscriptionFoundException for subscription URL with query token")
        } catch (e: SubscriptionFoundException) {
            assertTrue(e.link.contains("sub.example.com"))
        }
    }

    // --- 3. Modern Xray / Protocol URI Fixes ---

    @Test
    fun parseModernXrayVlessTrojanSocksHysteriaAndWireguardUris() = runBlocking {
        // VLESS with type=raw, insecure=1, packetEncoding=packetaddr, ech=
        val vless = parseV2Ray(
            "vless://11111111-2222-3333-4444-555555555555@v.example.com:443?type=raw&security=reality&pbk=PK&sid=12&sni=example.org&insecure=1&packetEncoding=packetaddr&ech=echCfg&flow=xtls-rprx-vision-udp443#VLESS-Raw"
        ) as VMessBean
        assertTrue(vless.isVLESS)
        assertEquals("tcp", vless.type)
        assertEquals("tls", vless.security)
        assertEquals("chrome", vless.utlsFingerprint)
        assertTrue(vless.allowInsecure)
        assertEquals(1, vless.packetEncoding)
        assertTrue(vless.enableECH)
        assertEquals("echCfg", vless.echConfig)
        assertEquals("xtls-rprx-vision", vless.encryption)

        // Trojan with colon in password & insecure=1
        val trojan = parseTrojan("trojan://user:pass:extra@t.example.com:443?insecure=1&sni=t.example.com#TrojanColon")
        assertEquals("user:pass:extra", trojan.password)
        assertTrue(trojan.allowInsecure)

        // SOCKS5 with plain username and empty password must NOT corrupt username
        val socks = parseSOCKS("socks5://alice@127.0.0.1:1080#PlainUser")
        assertEquals("alice", socks.username)
        assertEquals("", socks.password)

        // Hysteria2 hopPortsToSingboxList preserves single ports and ranges
        assertEquals(listOf("443:443", "20000:30000"), hopPortsToSingboxList("443,20000-30000"))
        val hy2 = parseHysteria2("hy2://secret@hy.example.com:443?sni=hy.example.com&alpn=h3&insecure=true#Hy2")
        assertEquals("h3", hy2.alpn)
        assertTrue(hy2.allowInsecure)

        // WireGuard URI parsing with unencoded Base64 '+' and '/' in Curve25519 keys + bare IP CIDR normalization
        val privKeyWithSlashPlus = "aB3+cD4/eF5gH6iJ7kL8mN9oP0qR1sT2uV3wX4yZ5A0="
        val pubKeyWithSlashPlus = "zY9+xW8/vU7tS6rQ5pO4nM3lK2jI1hG0fE9dC8bA7Z0="
        val wgList = parseProxies("wireguard://$privKeyWithSlashPlus@wg.example.com:51820?address=10.0.0.2,fd00::2&publickey=$pubKeyWithSlashPlus&mtu=1280&reserved=1,2,3#WG-URI")
        assertEquals(1, wgList.size)
        val wg = wgList[0] as WireGuardBean
        assertEquals("WG-URI", wg.name)
        assertEquals("wg.example.com", wg.serverAddress)
        assertEquals(51820, wg.serverPort)
        assertEquals(privKeyWithSlashPlus, wg.privateKey)
        assertEquals(pubKeyWithSlashPlus, wg.peerPublicKey)
        assertEquals("10.0.0.2\nfd00::2", wg.localAddress)
        assertEquals(1280, wg.mtu)
        assertEquals("1,2,3", wg.reserved)
        val sbWg = buildSingBoxEndpointWireguardBean(wg)
        assertEquals(listOf("10.0.0.2/32", "fd00::2/128"), sbWg.address)
    }

    @Test
    fun reviewRegressionsEchXhttpGrpcVmNullWgIniAndUaRetryPolicy() {
        // 1. ECH raw Base64 wraps in PEM and preserves '+'; DoH syntax maps to query_server_name
        val vlessEchB64 = parseV2Ray(
            "vless://11111111-2222-3333-4444-555555555555@ech.example.com:443?security=tls&sni=ech.example.com&ech=AEX+DQBB/test=="
        ) as VMessBean
        vlessEchB64.initializeDefaultValues()
        assertEquals("AEX+DQBB/test==", vlessEchB64.echConfig)
        val outEchB64 = buildSingBoxOutboundStandardV2RayBean(vlessEchB64, globalAllowInsecure = false) as SingBoxOptions.Outbound_VLESSOptions
        assertEquals(
            listOf("-----BEGIN ECH CONFIGS-----", "AEX+DQBB/test==", "-----END ECH CONFIGS-----"),
            outEchB64.tls.ech.config,
        )

        val vlessEchDoh = parseV2Ray(
            "vless://11111111-2222-3333-4444-555555555555@ech.example.com:443?security=tls&sni=ech.example.com&ech=cloudflare-ech.com+https://dns.alidns.com/dns-query"
        ) as VMessBean
        vlessEchDoh.initializeDefaultValues()
        val outEchDoh = buildSingBoxOutboundStandardV2RayBean(vlessEchDoh, globalAllowInsecure = false) as SingBoxOptions.Outbound_VLESSOptions
        assertNull(outEchDoh.tls.ech.config)
        assertEquals("cloudflare-ech.com", outEchDoh.tls.ech.query_server_name)

        // 2. XHTTP preserves host/path/mode/extra across Kryo clone() and builds xhttp-vless outbound
        val xhttp = parseV2Ray(
            "vless://11111111-2222-3333-4444-555555555555@xh.example.com:443?type=xhttp&host=cdn.xh.example.com&path=/xhttp&mode=packet-up&security=tls#XH"
        ) as VMessBean
        xhttp.initializeDefaultValues()
        xhttp.xhttpExtra = """{"xPaddingBytes":"100-1000","scMaxEachPostBytes":1000000}"""
        val xhttpClone = xhttp.clone()
        assertEquals("xhttp", xhttpClone.type)
        assertEquals("cdn.xh.example.com", xhttpClone.host)
        assertEquals("/xhttp", xhttpClone.path)
        assertEquals("packet-up", xhttpClone.xhttpMode)
        assertEquals("""{"xPaddingBytes":"100-1000","scMaxEachPostBytes":1000000}""", xhttpClone.xhttpExtra)
        val xhttpOutbound = buildSingBoxOutboundStandardV2RayBean(xhttpClone, globalAllowInsecure = false) as SingBoxOptions.Outbound_VLESSOptions
        assertEquals("xhttp-vless", xhttpOutbound.type)
        assertNull(xhttpOutbound.transport)
        @Suppress("UNCHECKED_CAST")
        val xhttpCfg = xhttpOutbound._hack_config_map["xhttp"] as Map<String, Any>
        assertEquals("cdn.xh.example.com", xhttpCfg["host"])
        assertEquals("/xhttp", xhttpCfg["path"])
        assertEquals("packet-up", xhttpCfg["mode"])
        assertNotNull(xhttpCfg["extra"])

        // 3. gRPC authority must NOT leak into serviceName when serviceName is blank
        val grpcAuthOnly = parseV2Ray(
            "vless://11111111-2222-3333-4444-555555555555@g.example.com:443?type=grpc&authority=cdn.example.com&security=tls#GRPC"
        ) as VMessBean
        grpcAuthOnly.initializeDefaultValues()
        assertEquals("", grpcAuthOnly.path)

        // 4. vmess:// v2rayN JSON with explicit null aid/tls must not throw NPE
        val vmessNullJson = """{"v":"2","ps":"NullFields","add":"vm.example.com","port":"443","id":"11111111-2222-3333-4444-555555555555","aid":null,"net":"raw","tls":null}"""
        val vmessNullUri = "vmess://" + Base64.getEncoder().encodeToString(vmessNullJson.toByteArray(StandardCharsets.UTF_8))
        val vm = parseV2Ray(vmessNullUri) as VMessBean
        assertEquals(0, vm.alterId)
        assertEquals("tcp", vm.type)

        // 5. WireGuard INI without MTU must not throw NPE
        val wgIniNoMtu = """
            [Interface]
            PrivateKey = privKey==
            Address = 10.0.0.2/32

            [Peer]
            PublicKey = pubKey==
            Endpoint = wg.example.com:51820
        """.trimIndent()
        val wgIniBeans = RawUpdater.parseWireGuard(wgIniNoMtu)
        assertEquals(1, wgIniBeans.size)
        assertEquals(1420, wgIniBeans[0].mtu)

        // 6. Fallback UA retry policy: retry on HTTP 200 unparseable / 400 / 403 / 406, never on DNS/timeout/5xx/404
        assertTrue(RawUpdater.shouldRetryWithFallbackUa(null))
        assertTrue(RawUpdater.shouldRetryWithFallbackUa(Exception("HTTP 403 Forbidden: Access Denied")))
        assertTrue(RawUpdater.shouldRetryWithFallbackUa(Exception("http(s): HTTP 400 Bad Request")))
        assertFalse(RawUpdater.shouldRetryWithFallbackUa(Exception("dial tcp: lookup example.com: no such host")))
        assertFalse(RawUpdater.shouldRetryWithFallbackUa(Exception("fail connect socks5: connection refused")))
        assertFalse(RawUpdater.shouldRetryWithFallbackUa(Exception("HTTP 404 Not Found")))
        assertFalse(RawUpdater.shouldRetryWithFallbackUa(Exception("HTTP 502 Bad Gateway")))
    }

    @Test
    fun parseXrayV25FlatSettingsWithXhttpAndGrpc() {
        val xrayV25Array = """
            [
              {
                "remarks": "DE XHTTP StreamOne",
                "outbounds": [
                  {
                    "tag": "proxy",
                    "protocol": "vless",
                    "settings": {
                      "address": "de.example.com",
                      "port": 443,
                      "id": "11111111-2222-3333-4444-555555555555",
                      "encryption": "none"
                    },
                    "streamSettings": {
                      "network": "xhttp",
                      "security": "reality",
                      "realitySettings": {
                        "serverName": "de.example.com",
                        "fingerprint": "firefox",
                        "publicKey": "pubKey123",
                        "shortId": "ab12"
                      },
                      "xhttpSettings": {
                        "mode": "stream-one",
                        "path": "/",
                        "extra": {
                          "xPaddingBytes": "100-1000",
                          "noGRPCHeader": false
                        }
                      }
                    }
                  },
                  { "tag": "direct", "protocol": "freedom" }
                ]
              },
              {
                "remarks": "DE gRPC Flat",
                "outbounds": [
                  {
                    "tag": "proxy",
                    "protocol": "vless",
                    "settings": {
                      "address": "grpc.example.com",
                      "port": 443,
                      "id": "11111111-2222-3333-4444-555555555555",
                      "encryption": "none"
                    },
                    "streamSettings": {
                      "network": "grpc",
                      "security": "reality",
                      "realitySettings": {
                        "serverName": "grpc.example.com",
                        "fingerprint": "chrome",
                        "publicKey": "pubKey456",
                        "shortId": "cd34"
                      },
                      "grpcSettings": {
                        "serviceName": "grpc-real"
                      }
                    }
                  }
                ]
              },
              {
                "remarks": "Trojan Flat",
                "outbounds": [
                  {
                    "tag": "proxy",
                    "protocol": "trojan",
                    "settings": {
                      "address": "t.example.com",
                      "port": 443,
                      "password": "flat-password"
                    },
                    "streamSettings": {
                      "network": "xhttp",
                      "security": "tls",
                      "xhttpSettings": { "mode": "packet-up", "path": "/t" },
                      "tlsSettings": { "serverName": "t.example.com" }
                    }
                  }
                ]
              }
            ]
        """.trimIndent()

        val beans = XrayJsonParser.parseJsonText(xrayV25Array)
        assertNotNull(beans)
        assertEquals(3, beans!!.size)

        val xhVless = beans[0] as VMessBean
        assertTrue(xhVless.isVLESS)
        assertEquals("DE XHTTP StreamOne", xhVless.name)
        assertEquals("de.example.com", xhVless.serverAddress)
        assertEquals("xhttp", xhVless.type)
        assertEquals("stream-one", xhVless.xhttpMode)
        assertTrue(xhVless.xhttpExtra.contains("100-1000"))
        assertEquals("", xhVless.encryption) // VLESS encryption=none must not leak into flow
        assertEquals("firefox", xhVless.utlsFingerprint)

        val grpcVless = beans[1] as VMessBean
        assertEquals("grpc", grpcVless.type)
        assertEquals("grpc-real", grpcVless.path)

        val trojan = beans[2] as TrojanBean
        assertEquals("flat-password", trojan.password)
        assertEquals("xhttp", trojan.type)
        assertEquals("packet-up", trojan.xhttpMode)
        val trojanOut = buildSingBoxOutboundStandardV2RayBean(trojan, globalAllowInsecure = false) as SingBoxOptions.Outbound_TrojanOptions
        assertEquals("xhttp-trojan", trojanOut.type)
    }

    @Test
    fun parseClashYamlWithWireguardAndNullFields() = runBlocking {
        val yaml = """
            proxies:
              - name: WG-Clash
                type: wireguard
                server: 1.2.3.4
                port: 51820
                ip: 10.0.0.2/32
                ipv6: fd00::2/128
                private-key: priv==
                public-key: pub==
                reserved: [4, 5, 6]
                mtu: 1280
              - name: VLESS-NullFP
                type: vless
                server: v.example.com
                port: 443
                uuid: 11111111-2222-3333-4444-555555555555
                tls: true
                network: raw
                client-fingerprint: null
        """.trimIndent()
        val beans = RawUpdater.parseRaw(yaml)
        assertNotNull(beans)
        assertEquals(2, beans!!.size)
        val wg = beans[0] as WireGuardBean
        assertEquals("WG-Clash", wg.name)
        assertEquals("4,5,6", wg.reserved)
        val vless = beans[1] as VMessBean
        assertEquals("tcp", vless.type)
    }

    // --- 4. Thread-safety of AbstractBean.equals / hashCode ---

    @Test
    fun abstractBeanEqualsAndHashCodeAreThreadSafe() {
        val a = VMessBean().apply {
            initializeDefaultValues()
            name = "Node A"
            serverAddress = "a.example.com"
            serverPort = 443
            uuid = "11111111-2222-3333-4444-555555555555"
        }
        val b = VMessBean().apply {
            initializeDefaultValues()
            name = "Node B"
            serverAddress = "a.example.com"
            serverPort = 443
            uuid = "11111111-2222-3333-4444-555555555555"
        }
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = (0 until 4).map {
                Callable {
                    repeat(200) {
                        assertEquals(a, b)
                        assertEquals(a.hashCode(), b.hashCode())
                        val clone = a.clone()
                        assertEquals("Node A", clone.name)
                    }
                }
            }
            pool.invokeAll(tasks).forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }
}

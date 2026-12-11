package io.nekohasekai.sagernet

import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.utils.JavaUtil
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SingBoxOptionsSerializationTest {

    @Test
    fun myOptionsAsMapSerializesPolymorphicOutboundsWithoutStackOverflow() {
        val vless = SingBoxOptions.Outbound_VLESSOptions().apply {
            type = "vless"
            server = "example.com"
            server_port = 443
            uuid = "00000000-0000-0000-0000-000000000001"
            tls = SingBoxOptions.OutboundTLSOptions().apply {
                enabled = true
                server_name = "example.com"
            }
            _hack_config_map["tag"] = "proxy"
            _hack_config_map["udp_over_tcp"] = true
            _hack_custom_config = """{"packet_encoding": "xudp"}"""
        }

        val mux = SingBoxOptions.MultiplexOptions().apply {
            enabled = true
            protocol = "h2mux"
            max_connections = 4
        }
        vless._hack_config_map["multiplex"] = mux.asMap()

        val customOutbound = SingBoxOptions.CustomSingBoxOption(
            """{"type":"socks","server":"127.0.0.1","server_port":1080}"""
        ).apply {
            _hack_config_map["tag"] = "custom-socks"
        }

        val wgEndpoint = SingBoxOptions.Endpoint_WireGuardOptions().apply {
            type = "wireguard"
            tag = "wg-ep"
            address = listOf("10.0.0.2/32")
            private_key = "test-private-key"
            mtu = 1408
            peers = listOf(SingBoxOptions.Endpoint_WireGuardPeer().apply {
                address = "1.2.3.4"
                port = 51820
                public_key = "test-pub-key"
                allowed_ips = listOf("0.0.0.0/0")
            })
        }

        val myOptions = SingBoxOptions.MyOptions().apply {
            outbounds = listOf(vless, customOutbound)
            endpoints = listOf(wgEndpoint)
            route = SingBoxOptions.RouteOptions().apply {
                final_ = "proxy"
                rules = listOf(SingBoxOptions.Rule_DefaultOptions().apply {
                    action = "sniff"
                    _hack_custom_config = """{"timeout":"300ms"}"""
                })
            }
            _hack_custom_config = """{"log":{"level":"warn"}}"""
        }

        val map = myOptions.asMap()
        assertNotNull(map)

        val outbounds = map["outbounds"] as List<*>
        assertEquals(2, outbounds.size)

        val vlessMap = outbounds[0] as Map<*, *>
        assertEquals("proxy", vlessMap["tag"])
        assertEquals("vless", vlessMap["type"])
        assertEquals(443L, vlessMap["server_port"])
        assertEquals("xudp", vlessMap["packet_encoding"])
        assertEquals(true, vlessMap["udp_over_tcp"])
        val tlsMap = vlessMap["tls"] as Map<*, *>
        assertEquals("example.com", tlsMap["server_name"])
        val muxMap = vlessMap["multiplex"] as Map<*, *>
        assertEquals(4L, muxMap["max_connections"])

        val customMap = outbounds[1] as Map<*, *>
        assertEquals("custom-socks", customMap["tag"])
        assertEquals(1080L, customMap["server_port"])

        val endpoints = map["endpoints"] as List<*>
        val epMap = endpoints[0] as Map<*, *>
        assertEquals("wg-ep", epMap["tag"])
        assertEquals(1408L, epMap["mtu"])

        val routeMap = map["route"] as Map<*, *>
        assertEquals("proxy", routeMap["final"])
        val rules = routeMap["rules"] as List<*>
        val rule0 = rules[0] as Map<*, *>
        assertEquals("sniff", rule0["action"])
        assertEquals("300ms", rule0["timeout"])

        val logMap = map["log"] as Map<*, *>
        assertEquals("warn", logMap["level"])

        // Ensure serialized JSON uses integer ports (not 443.0)
        val json = JavaUtil.gson.toJson(map)
        assertTrue(json.contains("\"server_port\": 443"))
        assertTrue(json.contains("\"port\": 51820"))
    }
}

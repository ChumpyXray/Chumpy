package slop.miho.chumpy.xray

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import slop.miho.chumpy.data.CustomRouting
import slop.miho.chumpy.db.ProfileEntity
import slop.miho.chumpy.db.ProfileType

class PluginMergeTest {
    private val profile = ProfileEntity(
        id = "1",
        subscriptionId = null,
        type = ProfileType.VLESS,
        remarks = "Reality exit",
        server = "reality.example.com",
        serverPort = 443,
        password = "b831381d-6324-4d53-ad4f-8cda48b30811",
        network = "tcp",
        security = "reality",
        sni = "www.microsoft.com",
        fingerprint = "chrome",
        publicKey = "pbk",
        shortId = "sid",
    )

    private val warp = """
        {"outbound": {"protocol": "wireguard", "proxySettings": {"tag": "direct"},
         "streamSettings": {"sockopt": {"dialerProxy": "direct"}}, "mux": {"enabled": true},
         "settings": {"secretKey": "k", "address": ["172.16.0.2/32"],
          "peers": [{"publicKey": "p", "endpoint": "162.159.192.1:2408"}]}}}
    """.trimIndent()

    private val tailscale = """
        {"outbound": {"protocol": "socks", "settings": {"servers": [{"address": "127.0.0.1", "port": 41234,
          "users": [{"user": "u", "pass": "p"}]}]}}, "dns": "tcp://100.100.100.100"}
    """.trimIndent()

    @Test(expected = IllegalArgumentException::class)
    fun `freedom is rejected`() {
        PluginMerge.accept("""{"outbound": {"protocol": "freedom", "settings": {}}}""", 0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `dns protocol is rejected`() {
        PluginMerge.accept("""{"outbound": {"protocol": "dns", "settings": {}}}""", 0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `socks to a remote host is rejected`() {
        PluginMerge.accept(tailscale.replace("127.0.0.1", "203.0.113.5"), 0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `dns by hostname is rejected`() {
        PluginMerge.accept(tailscale.replace("100.100.100.100", "evil.example.com"), 0)
    }

    @Test
    fun `wireguard is chained through the selected server and loses its own routing`() {
        val accepted = PluginMerge.accept(warp, 0)
        val outbound = accepted.outbound
        assertEquals("plugin-1", outbound.string("tag"))
        assertNull(outbound["proxySettings"])
        assertNull(outbound["mux"])
        val sockopt = outbound["streamSettings"]!!.jsonObject["sockopt"]!!.jsonObject
        assertEquals(setOf("dialerProxy"), sockopt.keys)
        assertEquals(XrayConfigBuilder.PROXY_TAG, sockopt.string("dialerProxy"))
    }

    @Test
    fun `plugin rules come first in preset routing`() {
        val rules = rulesOf(merge(RoutingMode.BYPASS_RU, CustomRouting(), warp, listOf("example.org")))
        assertEquals("plugin-1", rules.first().string("outboundTag"))
        assertEquals("domain:example.org", rules.first()["domain"]!!.jsonArray.first().jsonPrimitive.content)
    }

    @Test
    fun `plugin rules come first in exclusive custom routing`() {
        val custom = CustomRouting(enabled = true, direct = listOf("example.com"))
        val rules = rulesOf(merge(RoutingMode.DISABLED, custom, warp, listOf("1.2.3.0/24")))
        assertEquals("plugin-1", rules.first().string("outboundTag"))
        assertEquals("1.2.3.0/24", rules.first()["ip"]!!.jsonArray.first().jsonPrimitive.content)
    }

    @Test
    fun `no dns hijack without a plugin dns server`() {
        val config = parse(merge(RoutingMode.GLOBAL, CustomRouting(), warp, listOf("example.org")))
        assertFalse(outboundTags(config).contains("dns-out"))
        assertEquals("localhost", config["dns"]!!.jsonObject["servers"]!!.jsonArray.first().jsonPrimitive.content)
    }

    @Test
    fun `plugin dns hijacks port 53 and scopes the tailnet resolver`() {
        val entries = listOf("100.64.0.0/10", "domain:ts.net")
        val config = parse(merge(RoutingMode.GLOBAL, CustomRouting(), tailscale, entries))
        assertTrue(outboundTags(config).contains("dns-out"))

        val rules = config["routing"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        assertEquals("dns-out", rules[0].string("outboundTag"))
        assertEquals("53", rules[0].string("port"))
        assertEquals("plugin-1", rules[1].string("outboundTag"))
        assertEquals("100.100.100.100", rules[1]["ip"]!!.jsonArray.first().jsonPrimitive.content)

        val servers = config["dns"]!!.jsonObject["servers"]!!.jsonArray
        val tailnet = servers.map { it }.filterIsInstance<JsonObject>()
            .first { it.string("address") == "tcp://100.100.100.100" }
        assertEquals(listOf("domain:ts.net"), tailnet["domains"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `sniffing preserves the destination for plugin ip routes`() {
        val ips = listOf("100.64.0.0/10", "fd7a:115c:a1e0::/48")
        val config = parse(merge(RoutingMode.GLOBAL, CustomRouting(), tailscale, ips + "domain:ts.net"))

        config.getValue("inbounds").jsonArray.forEach { inbound ->
            val sniffing = inbound.jsonObject.getValue("sniffing").jsonObject
            assertEquals("true", sniffing.string("enabled"))
            assertEquals(ips, sniffing.getValue("ipsExcluded").jsonArray.map { it.jsonPrimitive.content })
        }
    }

    @Test
    fun `hijacked dns only asks localhost for server endpoints`() {
        val config = parse(merge(RoutingMode.GLOBAL, CustomRouting(), tailscale, listOf("domain:ts.net")))
        val servers = config["dns"]!!.jsonObject["servers"]!!.jsonArray
        assertFalse(servers.any { (it as? JsonPrimitive)?.content == "localhost" })
        val local = servers.filterIsInstance<JsonObject>().first { it.string("address") == "localhost" }
        assertEquals(listOf("full:reality.example.com"), local["domains"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(true, local["skipFallback"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun `an exit plugin takes every proxied rule and the fall through`() {
        val config = PluginMerge.merge(
            XrayConfigBuilder.buildFull(profile, RoutingMode.BYPASS_RU),
            listOf(PluginMerge.accept(withRoutes(warp, listOf("domain:bank.example")), 0, exit = true)),
        )
        val rules = rulesOf(config)
        // the skip list goes straight to the selected server
        assertEquals("proxy", rules.first().string("outboundTag"))
        assertEquals("domain:bank.example", rules.first()["domain"]!!.jsonArray.first().jsonPrimitive.content)
        // nothing else may still end at the server and the catch all ends at warp
        assertFalse(rules.drop(1).any { it.string("outboundTag") == "proxy" })
        assertEquals("plugin-1", rules.last().string("outboundTag"))
        assertEquals("tcp,udp", rules.last().string("network"))
        // direct and block rules keep their targets
        assertTrue(rules.any { it.string("outboundTag") == "direct" })
    }

    @Test
    fun `an exit plugin replaces the balancer catch all`() {
        val members = listOf(profile, profile.copy(id = "2", server = "two.example.com"))
        val balanced = profile.copy(id = "b", type = ProfileType.BALANCER)
        val config = PluginMerge.merge(
            XrayConfigBuilder.buildFull(balanced, RoutingMode.GLOBAL, members),
            listOf(PluginMerge.accept(withRoutes(warp, listOf("domain:bank.example")), 0, exit = true)),
        )
        val rules = rulesOf(config)
        assertEquals("balancer", rules.first().string("balancerTag"))
        assertFalse(rules.drop(1).any { it.containsKey("balancerTag") })
        assertEquals("plugin-1", rules.last().string("outboundTag"))
    }

    @Test
    fun `junk in a plugin route list is dropped`() {
        val junk = Json.parseToJsonElement("""["100.64.0.0/10", 7, "  ", null, {"x": 1}]""")
        val raw = JsonObject(Json.parseToJsonElement(tailscale).jsonObject + ("routes" to junk)).toString()
        val accepted = PluginMerge.accept(raw, 0)
        assertEquals(listOf("100.64.0.0/10"), accepted.entries)
    }

    @Test
    fun `two plugins get their own tags and only their own rules`() {
        val config = parse(
            PluginMerge.merge(
                XrayConfigBuilder.buildFull(profile, RoutingMode.GLOBAL),
                listOf(
                    PluginMerge.accept(withRoutes(tailscale, listOf("100.64.0.0/10")), 0),
                    PluginMerge.accept(withRoutes(warp, listOf("domain:bank.example")), 1, exit = true),
                ),
            ),
        )
        assertEquals(listOf("plugin-1", "plugin-2"), outboundTags(config).filter { it?.startsWith("plugin-") == true })
        val rules = config["routing"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val tailnet = rules.first { it["ip"]?.jsonArray?.any { ip -> ip.jsonPrimitive.content == "100.64.0.0/10" } == true }
        assertEquals("plugin-1", tailnet.string("outboundTag"))
        assertEquals("plugin-2", rules.last().string("outboundTag"))
    }

    @Test
    fun `no plugins leaves the config untouched`() {
        val config = XrayConfigBuilder.buildFull(profile, RoutingMode.GLOBAL)
        assertEquals(config, PluginMerge.merge(config, emptyList()))
    }

    private fun merge(mode: RoutingMode, custom: CustomRouting, raw: String, entries: List<String>): String =
        PluginMerge.merge(
            XrayConfigBuilder.buildFull(profile, mode, customRouting = custom),
            listOf(PluginMerge.accept(withRoutes(raw, entries), 0)),
        )

    private fun withRoutes(raw: String, routes: List<String>): String =
        JsonObject(Json.parseToJsonElement(raw).jsonObject + ("routes" to JsonArray(routes.map(::JsonPrimitive)))).toString()

    private fun parse(config: String) = Json.parseToJsonElement(config).jsonObject

    private fun rulesOf(config: String) =
        parse(config)["routing"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }

    private fun outboundTags(config: JsonObject) =
        config["outbounds"]!!.jsonArray.map { it.jsonObject.string("tag") }

    private fun JsonObject.string(key: String) = (this[key] as? JsonPrimitive)?.content
}

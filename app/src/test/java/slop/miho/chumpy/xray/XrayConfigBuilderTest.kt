package slop.miho.chumpy.xray

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import slop.miho.chumpy.db.ProfileEntity
import slop.miho.chumpy.db.ProfileType
import slop.miho.chumpy.data.CustomRouting
import slop.miho.chumpy.data.CustomRouteStage

/**
 * The routing rules, asserted on their actual rendered shape: every rule must carry a
 * non-empty matcher — a rule that parses down to nothing but an outboundTag is what the
 * core rejects with "app/router: this rule has no effective fields" (an empty
 * ip/domain/protocol array unmarshals to zero conditions).
 */
class XrayConfigBuilderTest {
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

    @Test
    fun `global rules all carry effective fields`() {
        // GLOBAL follows the panel's rules; a follow with rules keeps the base chain.
        val withPanel = profile.copy(
            routingRules = """[{ "type": "field", "domain": ["domain:vk.ru"], "outboundTag": "direct" }]""",
        )
        val rules = rulesOf(XrayConfigBuilder.buildFull(withPanel, RoutingMode.GLOBAL))
        assertEquals(4, rules.size) // the base three plus the panel's own
        // Every rule parses to at least one condition, and every array matcher is filled.
        rules.forEach { rule ->
            // port/network are scalar matchers; the rest must be non-empty arrays.
            val scalar = rule.keys.any { it == "port" || it == "network" }
            val arrayMatchers = rule.keys - "type" - "outboundTag" - "port" - "network"
            assertTrue("rule has no matcher fields", scalar || arrayMatchers.isNotEmpty())
            arrayMatchers.forEach { key -> assertTrue("$key is empty", rule[key]!!.jsonArray.isNotEmpty()) }
        }
        // The private nets go direct in every mode that carries rules.
        assertTrue(rules.any { it["ip"]?.jsonArray?.firstOrNull()?.jsonPrimitive?.content == "geoip:private" })
        assertTrue(rules.any { it["domain"]?.jsonArray?.firstOrNull()?.jsonPrimitive?.content == "geosite:private" })
    }

    @Test
    fun `global with blank panel rules falls back to plain everything`() {
        // A follow without rules to follow: nothing of the panel's rides, nothing of
        // ours stands in the way — the first outbound (the proxy) takes everything.
        val config = XrayConfigBuilder.buildFull(profile, RoutingMode.GLOBAL)
        assertEquals(0, rulesOf(config).size)
        val outbounds = Json.parseToJsonElement(config).jsonObject["outbounds"]!!.jsonArray
            .map { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertEquals(listOf("proxy", "direct", "block"), outbounds)
    }

    @Test
    fun `ru bypass rules all carry effective fields`() {
        val rules = rulesOf(XrayConfigBuilder.buildFull(profile, RoutingMode.BYPASS_RU))
        assertEquals(6, rules.size)
        rules.forEach { rule ->
            val scalar = rule.keys.any { it == "port" || it == "network" }
            val arrayMatchers = rule.keys - "type" - "outboundTag" - "port" - "network"
            assertTrue("rule has no matcher fields", scalar || arrayMatchers.isNotEmpty())
            arrayMatchers.forEach { key -> assertTrue("$key is empty", rule[key]!!.jsonArray.isNotEmpty()) }
        }
        val domains = rules.flatMap { r ->
            (r["domain"]?.jsonArray ?: emptyList()).map { it.jsonPrimitive.content }
        }
        assertTrue("category-ru missing", domains.contains("geosite:category-ru"))
        val ips = rules.flatMap { r ->
            (r["ip"]?.jsonArray ?: emptyList()).map { it.jsonPrimitive.content }
        }
        assertTrue("geoip:ru missing", ips.contains("geoip:ru"))
        val protocols = rules.flatMap { r ->
            (r["protocol"]?.jsonArray ?: emptyList()).map { it.jsonPrimitive.content }
        }
        assertTrue("bittorrent missing", protocols.contains("bittorrent"))
    }

    @Test
    fun `small regions ride the TLD instead of a geosite list`() {
        val rules = rulesOf(XrayConfigBuilder.buildFull(profile, RoutingMode.BYPASS_TR))
        val domains = rules.flatMap { r ->
            (r["domain"]?.jsonArray ?: emptyList()).map { it.jsonPrimitive.content }
        }
        assertEquals(listOf("domain:tr"), domains.filterNot { it == "geosite:private" })
        val ips = rules.flatMap { r ->
            (r["ip"]?.jsonArray ?: emptyList()).map { it.jsonPrimitive.content }
        }
        assertTrue("geoip:tr missing", ips.contains("geoip:tr"))
    }

    @Test
    fun `iran bypass carries the geosite list and the TLD`() {
        val rules = rulesOf(XrayConfigBuilder.buildFull(profile, RoutingMode.BYPASS_IR))
        val domains = rules.flatMap { r ->
            (r["domain"]?.jsonArray ?: emptyList()).map { it.jsonPrimitive.content }
        }
        assertTrue("category-ir missing", domains.contains("geosite:category-ir"))
        assertTrue("domain:ir missing", domains.contains("domain:ir"))
    }

    @Test
    fun `quic block matches port and network`() {
        // The QUIC block rides every mode that carries rules; the bypasses always do.
        val rules = rulesOf(XrayConfigBuilder.buildFull(profile, RoutingMode.BYPASS_RU))
        val quic = rules.first { it["outboundTag"]?.jsonPrimitive?.content == "block" }
        assertEquals("443", quic["port"]?.jsonPrimitive?.content)
        assertEquals("udp", quic["network"]?.jsonPrimitive?.content)
    }

    @Test
    fun `custom routing compiles domains and addresses with explicit precedence`() {
        val rules = rulesOf(
            XrayConfigBuilder.buildFull(
                profile,
                RoutingMode.BYPASS_RU,
                customRouting = CustomRouting(
                    enabled = true,
                    blocked = listOf("ads.example", "geoip:category-ads"),
                    direct = listOf("example.org", "203.0.113.0/24", "geosite:category-ru"),
                    proxy = listOf("example.ru", "geoip:ru"),
                ),
            ),
        )
        assertEquals("block", rules.first()["outboundTag"]?.jsonPrimitive?.content)
        assertEquals("domain:ads.example", rules.first()["domain"]!!.jsonArray.single().jsonPrimitive.content)
        assertEquals("geoip:category-ads", rules[1]["ip"]!!.jsonArray.single().jsonPrimitive.content)
        val customDirect = rules.first { it["domain"]?.jsonArray?.any { it.jsonPrimitive.content == "geosite:category-ru" } == true }
        assertEquals("direct", customDirect["outboundTag"]!!.jsonPrimitive.content)
        val customProxy = rules.first { it["domain"]?.jsonArray?.any { it.jsonPrimitive.content == "domain:example.ru" } == true }
        assertEquals("proxy", customProxy["outboundTag"]!!.jsonPrimitive.content)
    }

    @Test
    fun `disabled custom routing contributes no rules`() {
        val rules = rulesOf(
            XrayConfigBuilder.buildFull(
                profile,
                RoutingMode.BYPASS_RU,
                customRouting = CustomRouting(blocked = listOf("example.com")),
            ),
        )
        // The RU bypass chain untouched — the disabled custom adds none of its own.
        assertEquals(6, rules.size)
        assertTrue(
            "disabled custom leaked a rule",
            rules.none { it["domain"]?.jsonArray?.any { it.jsonPrimitive.content == "domain:example.com" } == true },
        )
    }

    @Test
    fun `enabled custom policy is exclusive and unmatched traffic uses the proxy`() {
        val rules = rulesOf(
            XrayConfigBuilder.buildFull(
                profile,
                RoutingMode.BYPASS_RU,
                customRouting = CustomRouting(
                    enabled = true,
                    blocked = listOf("blocked.example"),
                    direct = listOf("direct.example"),
                    proxy = listOf("proxy.example"),
                    stageOrder = listOf(CustomRouteStage.BLOCKED, CustomRouteStage.PROXY, CustomRouteStage.DIRECT),
                ),
            ),
        )
        assertEquals("domain:blocked.example", rules[0]["domain"]!!.jsonArray.single().jsonPrimitive.content)
        assertEquals("block", rules[0]["outboundTag"]!!.jsonPrimitive.content)
        assertEquals("domain:proxy.example", rules[1]["domain"]!!.jsonArray.single().jsonPrimitive.content)
        assertEquals("proxy", rules[1]["outboundTag"]!!.jsonPrimitive.content)
        assertEquals("domain:direct.example", rules[2]["domain"]!!.jsonArray.single().jsonPrimitive.content)
        assertEquals("direct", rules[2]["outboundTag"]!!.jsonPrimitive.content)
        assertEquals("proxy", rules.last()["outboundTag"]!!.jsonPrimitive.content)
        assertTrue(rules.none { it["domain"]?.jsonArray?.any { it.jsonPrimitive.content == "geosite:private" } == true })
        assertTrue(rules.none { it["ip"]?.jsonArray?.any { it.jsonPrimitive.content == "geoip:ru" } == true })
    }

    @Test
    fun `a balancer session spreads its members over the proxy tag prefix`() {
        val balancer = profile.copy(
            id = "9",
            type = ProfileType.BALANCER,
            remarks = "Автовыбор",
            balancerStrategy = "leastping",
        )
        val config = Json.parseToJsonElement(
            XrayConfigBuilder.buildFull(
                balancer,
                RoutingMode.GLOBAL,
                members = listOf(profile, profile.copy(id = "2", server = "second.example.com")),
            ),
        ).jsonObject

        // The members ride as their own outbounds: the first keeps the plain proxy tag
        // — the default a dead balancer falls back to — the rest the prefix.
        val tags = config["outbounds"]!!.jsonArray.map { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertEquals(listOf("proxy", "proxy-2", "direct", "block"), tags)

        // One balancer over them all, the strategy the panel asked for.
        val balancers = config["routing"]!!.jsonObject["balancers"]!!.jsonArray
        val b = balancers.single().jsonObject
        assertEquals("balancer", b["tag"]!!.jsonPrimitive.content)
        assertEquals("proxy", b["selector"]!!.jsonArray.single().jsonPrimitive.content)
        assertEquals("leastping", b["strategy"]!!.jsonObject["type"]!!.jsonPrimitive.content)

        // The fall-through rides the balancer, and nothing else does.
        val rules = rulesOf(config.toString())
        val catchAll = rules.last()
        assertEquals("balancer", catchAll["balancerTag"]!!.jsonPrimitive.content)
        assertEquals("tcp,udp", catchAll["network"]!!.jsonPrimitive.content)
        assertTrue(rules.dropLast(1).none { it.containsKey("balancerTag") })

        // The observing strategy gets its probe source: one root-level observatory over
        // the members, probing the test URL.
        val observatory = config["observatory"]!!.jsonObject
        assertEquals("proxy", observatory["subjectSelector"]!!.jsonArray.single().jsonPrimitive.content)
        assertEquals("https://www.gstatic.com/generate_204", observatory["probeURL"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a plain session keeps no balancer and no observatory`() {
        val config = Json.parseToJsonElement(
            XrayConfigBuilder.buildFull(profile, RoutingMode.GLOBAL),
        ).jsonObject
        assertTrue(config["routing"]!!.jsonObject.containsKey("balancers").not())
        assertTrue(config.containsKey("observatory").not())
        val tags = config["outbounds"]!!.jsonArray.map { it.jsonObject["tag"]!!.jsonPrimitive.content }
        assertEquals(listOf("proxy", "direct", "block"), tags)
    }

    @Test
    fun `the panel's routing rules ride the session, rewritten onto its tags`() {
        // The panel shape as the parser carries it: RU bypass, an ad block, a
        // balancer-tagged rule and a case-mixed direct — targets rewritten here.
        val panelRules = """
            [
              { "type": "field", "domain": ["domain:vk.ru", "domain:yandex.ru"], "outboundTag": "direct" },
              { "type": "field", "domain": ["domain:googlesyndication.com"], "outboundTag": "block" },
              { "type": "field", "network": "udp", "port": "50000-65535", "balancerTag": "panel-VPN" },
              { "type": "field", "ip": ["203.0.113.0/24"], "outboundTag": "DIRECT" }
            ]
        """.trimIndent()
        val balancer = profile.copy(
            id = "9",
            type = ProfileType.BALANCER,
            remarks = "Автовыбор",
            balancerStrategy = "random",
            routingRules = panelRules,
        )
        val members = listOf(profile, profile.copy(id = "2", server = "second.example.com"))
        val rules = rulesOf(XrayConfigBuilder.buildFull(balancer, RoutingMode.GLOBAL, members))

        // Every carried rule keeps its effective fields and lands before the catch-all.
        assertEquals(8, rules.size)
        rules.take(7).forEach { rule ->
            val scalar = rule.keys.any { it == "port" || it == "network" }
            val arrayMatchers = rule.keys - "type" - "outboundTag" - "balancerTag" - "port" - "network"
            assertTrue("rule has no matcher fields", scalar || arrayMatchers.isNotEmpty())
        }
        val ru = rules.first { it["domain"]?.jsonArray?.firstOrNull()?.jsonPrimitive?.content == "domain:vk.ru" }
        assertEquals("direct", ru["outboundTag"]!!.jsonPrimitive.content)
        val ads = rules.first { it["domain"]?.jsonArray?.firstOrNull()?.jsonPrimitive?.content == "domain:googlesyndication.com" }
        assertEquals("block", ads["outboundTag"]!!.jsonPrimitive.content)
        // The panel's own direct spelling, any case, still lands on the session's.
        val ipDirect = rules.first { it["ip"]?.jsonArray?.firstOrNull()?.jsonPrimitive?.content == "203.0.113.0/24" }
        assertEquals("direct", ipDirect["outboundTag"]!!.jsonPrimitive.content)
        // What the panel aimed at its balancer funnels to this session's one; the
        // session's catch-all stays the last rule, the funnel never past it.
        val funnel = rules.first { it["port"]?.jsonPrimitive?.content == "50000-65535" }
        assertEquals("balancer", funnel["balancerTag"]!!.jsonPrimitive.content)
        assertEquals("balancer", rules.last()["balancerTag"]!!.jsonPrimitive.content)

        // A plain session funnels the same rule onto the proxy instead.
        val soloRules = rulesOf(
            XrayConfigBuilder.buildFull(profile.copy(routingRules = panelRules), RoutingMode.GLOBAL)
        )
        assertTrue(soloRules.none { it.containsKey("balancerTag") })
        val soloFunnel = soloRules.first { it["port"]?.jsonPrimitive?.content == "50000-65535" }
        assertEquals("proxy", soloFunnel["outboundTag"]!!.jsonPrimitive.content)
    }

    private fun rulesOf(config: String) =
        Json.parseToJsonElement(config)
            .jsonObject["routing"]!!.jsonObject["rules"]!!.jsonArray
            .map { it.jsonObject }
}

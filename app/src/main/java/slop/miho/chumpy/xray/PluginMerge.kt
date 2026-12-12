package slop.miho.chumpy.xray

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import slop.miho.chumpy.plugin.PluginContract

/**
 * a plugin outbound that passed the host checks
 * an [exit] plugin carries all proxied traffic and its [entries] skip it
 */
data class PluginOutbound(
    val tag: String,
    val outbound: JsonObject,
    val dns: String?,
    val entries: List<String>,
    val exit: Boolean = false,
)

object PluginMerge {
    private const val TAG_PREFIX = "plugin-"
    private const val DNS_OUT_TAG = "dns-out"
    private val loopback = setOf("127.0.0.1", "::1")

    /** throws [IllegalArgumentException] when the plugin answer breaks the sandbox rules */
    fun accept(raw: String, index: Int, exit: Boolean = false): PluginOutbound {
        val root = Json.parseToJsonElement(raw) as? JsonObject
            ?: throw IllegalArgumentException("answer is not a json object")
        val source = root[PluginContract.KEY_OUTBOUND] as? JsonObject
            ?: throw IllegalArgumentException("no outbound")
        val protocol = source.string("protocol")
        val settings = source["settings"] as? JsonObject
            ?: throw IllegalArgumentException("outbound has no settings")
        val tag = "$TAG_PREFIX${index + 1}"
        // rebuilt from scratch so nothing the plugin sets can pick its own route out
        val outbound = buildJsonObject {
            put("tag", tag)
            put("protocol", protocol)
            put("settings", settings)
            when (protocol) {
                // the balancer's first member carries this tag so balanced sessions chain too
                "wireguard" -> put("streamSettings", buildJsonObject {
                    put("sockopt", buildJsonObject { put("dialerProxy", XrayConfigBuilder.PROXY_TAG) })
                })
                "socks" -> {
                    val addresses = hosts(settings)
                    require(addresses.isNotEmpty() && addresses.all { it in loopback }) {
                        "socks outbound must point at loopback"
                    }
                }
                else -> throw IllegalArgumentException("protocol $protocol is not allowed")
            }
        }
        val dns = root.string(PluginContract.KEY_DNS)?.takeIf(String::isNotBlank)?.also {
            require(XrayConfigBuilder.isIpEntry(dnsHost(it))) { "dns server must be an ip address" }
        }
        val entries = (root[PluginContract.KEY_ROUTES] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim()?.takeIf(String::isNotEmpty) }
        return PluginOutbound(tag, outbound, dns, entries, exit)
    }

    fun merge(config: String, plugins: List<PluginOutbound>): String {
        if (plugins.isEmpty()) return config
        val root = Json.parseToJsonElement(config).jsonObject
        val outbounds = root["outbounds"] as? JsonArray ?: JsonArray(emptyList())
        val routing = root["routing"] as? JsonObject ?: JsonObject(emptyMap())
        val rules = routing["rules"] as? JsonArray ?: JsonArray(emptyList())

        val exit = plugins.firstOrNull { it.exit }
        val balancer = (routing["balancers"] as? JsonArray)?.firstOrNull()?.let { (it as JsonObject).string("tag") }
        val pluginRules = mutableListOf<JsonObject>()
        val dnsRules = mutableListOf<JsonElement>()
        val dnsServers = mutableListOf<JsonElement>()
        plugins.forEach { plugin ->
            // an exit's entries go to the selected server and skip the exit
            val own = if (plugin === exit) {
                XrayConfigBuilder.customRouteRules(plugin.entries, XrayConfigBuilder.PROXY_TAG, balancer)
            } else {
                XrayConfigBuilder.customRouteRules(plugin.entries, plugin.tag)
            }
            pluginRules += own
            val domains = own.firstNotNullOfOrNull { it["domain"] } ?: return@forEach
            val dns = plugin.dns ?: return@forEach
            dnsServers += buildJsonObject {
                put("address", dns)
                put("domains", domains)
                put("skipFallback", true)
            }
            dnsRules += buildJsonObject {
                put("type", "field")
                put("ip", buildJsonArray { add(JsonPrimitive(dnsHost(dns))) })
                put("outboundTag", plugin.tag)
            }
        }
        val hijack = dnsServers.isNotEmpty()

        val merged = root.toMutableMap()
        val pluginIps = pluginRules.flatMap { (it["ip"] as? JsonArray).orEmpty() }.distinct()
        val inbounds = root["inbounds"] as? JsonArray
        if (pluginIps.isNotEmpty() && inbounds != null) {
            // sniffed hostnames would hide the destination from plugin ip rules
            merged["inbounds"] = JsonArray(inbounds.map { inbound ->
                val config = inbound as? JsonObject ?: return@map inbound
                val sniffing = config["sniffing"] as? JsonObject ?: return@map inbound
                val excluded = (sniffing["ipsExcluded"] as? JsonArray).orEmpty()
                val preserved = JsonArray((excluded + pluginIps).distinct())
                JsonObject(config + ("sniffing" to JsonObject(sniffing + ("ipsExcluded" to preserved))))
            })
        }
        merged["outbounds"] = buildJsonArray {
            outbounds.forEach { add(it) }
            plugins.forEach { add(it.outbound) }
            if (hijack) add(buildJsonObject {
                put("tag", DNS_OUT_TAG)
                put("protocol", "dns")
            })
        }
        merged["routing"] = JsonObject(routing + ("rules" to buildJsonArray {
            if (hijack) add(buildJsonObject {
                put("type", "field")
                put("inboundTag", buildJsonArray { add(JsonPrimitive(XrayConfigBuilder.TUN_TAG)) })
                put("port", "53")
                put("outboundTag", DNS_OUT_TAG)
            })
            dnsRules.forEach { add(it) }
            pluginRules.forEach { add(it) }
            rules.forEach { add(if (exit == null) it else throughExit(it, exit.tag)) }
            // unmatched traffic would otherwise take the first outbound and miss the exit
            if (exit != null) add(buildJsonObject {
                put("type", "field")
                put("network", "tcp,udp")
                put("outboundTag", exit.tag)
            })
        }))
        if (hijack) merged["dns"] = hijackedDns(root["dns"] as? JsonObject, outbounds, dnsServers)
        return JsonObject(merged).toString()
    }

    // the exit dials through the selected server so whatever went there now goes to the exit
    private fun throughExit(rule: JsonElement, exitTag: String): JsonElement {
        val obj = rule as? JsonObject ?: return rule
        val proxied = obj.string("outboundTag") == XrayConfigBuilder.PROXY_TAG || obj.containsKey("balancerTag")
        if (!proxied) return rule
        return JsonObject(obj - "balancerTag" + ("outboundTag" to JsonPrimitive(exitTag)))
    }

    // app queries now reach this resolver so localhost must only answer for server
    // endpoints or every lookup leaks to the physical network
    private fun hijackedDns(dns: JsonObject?, outbounds: JsonArray, scoped: List<JsonElement>): JsonObject {
        val servers = (dns?.get("servers") as? JsonArray).orEmpty()
        val endpoints = outbounds
            .mapNotNull { (it as? JsonObject)?.get("settings") }
            .flatMap(::hosts)
            .filter { it.isNotBlank() && !XrayConfigBuilder.isIpEntry(it) }
            .distinct()
        return JsonObject((dns ?: JsonObject(emptyMap())) + ("servers" to buildJsonArray {
            if (endpoints.isNotEmpty()) add(buildJsonObject {
                put("address", "localhost")
                put("domains", buildJsonArray { endpoints.forEach { add(JsonPrimitive("full:$it")) } })
                put("skipFallback", true)
            })
            scoped.forEach { add(it) }
            servers.filterNot { (it as? JsonPrimitive)?.contentOrNull == "localhost" }.forEach { add(it) }
        }))
    }

    private fun hosts(element: JsonElement): List<String> = when (element) {
        is JsonObject -> element.flatMap { (key, value) ->
            when {
                key == "address" && value is JsonPrimitive -> listOf(value.content)
                key == "endpoint" && value is JsonPrimitive -> listOf(hostOf(value.content))
                else -> hosts(value)
            }
        }
        is JsonArray -> element.flatMap(::hosts)
        else -> emptyList()
    }

    private fun hostOf(endpoint: String): String = when {
        endpoint.startsWith("[") -> endpoint.substringAfter('[').substringBefore(']')
        endpoint.count { it == ':' } == 1 -> endpoint.substringBefore(':')
        else -> endpoint
    }

    private fun dnsHost(address: String): String =
        hostOf(address.substringAfter("://").substringBefore('/'))

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}

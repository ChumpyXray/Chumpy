package slop.miho.chumpy.sub

import slop.miho.chumpy.db.ProfileEntity
import slop.miho.chumpy.db.computeLinkKey

/**
 * Turns a subscription body into profiles. The body is either a list of share links, one
 * per line, or the same list base64-encoded as a whole (both alphabets); raw Xray configs
 * — whole client configs instead of links — are [ConfigParser]'s to read; some panels also
 * answer with a single plain URL — a nested subscription — which the repository expands
 * by fetching it, the way Hiddify does.
 */
object SubscriptionParser {
    private fun ProfileEntity.configIdentity() =
        listOf(computeLinkKey(), remarks, routingRules, geodataSources, hidden.toString(), balancerMembers)

    /** The parsed profiles, deduplicated, in body order; empty when nothing parsed. */
    fun parse(body: String): List<ProfileEntity> {
        val text = contentBody(body)
        if (text.lineSequence().firstOrNull { it.isNotBlank() && !it.trimStart().startsWith('#') }
                ?.trim()?.equals("[Interface]", ignoreCase = true) == true) {
            return listOfNotNull(LinkParsers.parseWireguardConf(text))
        }
        // The raw-config dialect first: a config's own DNS block carries "https://"
        // addresses, which would otherwise read as a link list and swallow the body —
        // checked on the decoded text so base64-wrapped configs land here too.
        ConfigParser.parse(text)?.let { profiles ->
            // Preserve separately named client configs, but collapse exact repeated profiles.
            return profiles.distinctBy {
                it.configIdentity()
            }
        }
        // Clash YAML next — panels serve it to Clash-flavoured clients and to anyone
        // whose UA happens to carry a keyword they recognise.
        ClashYamlParser.parse(text)?.let { return it.distinctBy { it.computeLinkKey() } }
        // Some exports contain one complete JSON object per line, interspersed
        // with links. Never treat a pretty-printed config's inner rows as exports.
        val lines = text.lineSequence().map(String::trim)
        val hasRecords = lines.any { it.startsWith('{') && it.endsWith('}') } &&
            lines.none { it == "{" || it == "[" }
        return lines.flatMap { line ->
            if (hasRecords && line.startsWith('{') && line.endsWith('}')) {
                ConfigParser.parse(line).orEmpty().asSequence()
            } else sequenceOf(LinkParsers.parseHttpProxy(line) ?: LinkParsers.parse(line)).filterNotNull()
        }.distinctBy {
            if (hasRecords) it.configIdentity()
            else listOf(it.computeLinkKey())
        }.toList()
    }

    /**
     * Whether the whole body is one nested subscription URL rather than links — a single
     * http(s) line that is not itself a proxy link.
     */
    fun isNestedSubscriptionUrl(body: String): String? {
        val trimmed = contentBody(body).lineSequence()
            .map(String::trim)
            .filter { it.isNotEmpty() && !it.startsWith('#') }
            .singleOrNull() ?: return null
        if (!trimmed.startsWith("http://", ignoreCase = true) && !trimmed.startsWith("https://", ignoreCase = true)) return null
        return trimmed.takeUnless(::isAuthenticatedHttpProxy)
    }

    internal fun isAuthenticatedHttpProxy(text: String): Boolean =
        '@' in text && !LinkParsers.parseHttpProxy(text)?.username.isNullOrEmpty()

    private fun contentBody(body: String): String {
        val decoded = decodeBody(body)
        return decoded.lineSequence()
            .filter { SubscriptionHeaders.bodyParameter(it) == null }
            .joinToString("\n").trim()
    }

    internal fun decodeBody(body: String): String {
        val trimmed = body.trim().removePrefix("\uFEFF").trim()
        // A panel can put plain-text metadata before a wrapped Base64 payload.
        val payload = if (trimmed.startsWith('#')) {
            trimmed.lineSequence().dropWhile { it.isBlank() || it.trimStart().startsWith('#') }
                .joinToString("\n").trim()
        } else trimmed
        if (payload.isBlank() || payload.startsWith("//") || payload.startsWith("/*") ||
            payload.startsWith("{") || payload.startsWith("[") || payload.contains("://") ||
            payload.contains(':')) return trimmed
        val decoded = LinkUtils.decode(payload).trim().removePrefix("\uFEFF").trim()
        if (decoded.isBlank() || '\uFFFD' in decoded) return trimmed
        if (payload == trimmed) return decoded
        val headers = trimmed.lineSequence().takeWhile { it.isBlank() || it.trimStart().startsWith('#') }
            .filter { SubscriptionHeaders.bodyParameter(it) != null }.joinToString("\n")
        return if (headers.isEmpty()) decoded else "$headers\n$decoded"
    }
}

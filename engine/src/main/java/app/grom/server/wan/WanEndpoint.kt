// SPDX-License-Identifier: Apache-2.0
package app.grom.server.wan

/**
 * One WAN address a peer can be dialled at, as the rendezvous layer sees it
 * (D117).
 *
 * This is a *value*, not a connection: nothing here resolves a name, opens a
 * socket or learns a NAT type. It exists so a signed rendezvous record can
 * carry endpoints and so every consumer validates an address the same way.
 *
 * The accepted forms are deliberately narrow:
 *
 *  * an IPv4 literal (`203.0.113.7`),
 *  * a bracketed IPv6 literal (`[2001:db8::1]`), and
 *  * a DNS name of at least one label (`vps.example.com`).
 *
 * Query, path, userinfo and control characters are refused. A host that has to
 * reach a peer behind a TLS terminator composes the URL itself; this type never
 * carries a scheme, so a record cannot smuggle in a URL that embeds credentials.
 */
data class WanEndpoint(
    val host: String,
    val port: Int,
    val kind: Kind
) {

    /** How the endpoint was written. Kept so a caller can tell a literal from a name. */
    enum class Kind { IPV4, IPV6, HOSTNAME }

    /** `host:port`, with IPv6 bracketed — the form used in signed bytes. */
    fun authority(): String = if (kind == Kind.IPV6) "[$host]:$port" else "$host:$port"

    fun toJson(): Map<String, Any?> = linkedMapOf(
        "host" to host,
        "port" to port,
        "kind" to kind.name.lowercase()
    )

    companion object {

        const val MIN_PORT: Int = 1
        const val MAX_PORT: Int = 65_535
        const val MAX_HOST_CHARS: Int = 253
        const val MAX_LABEL_CHARS: Int = 63

        private val IPV4 = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")
        private val IPV6 = Regex("^[0-9a-fA-F:]+$")
        private val LABEL = Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?$")

        /**
         * Parses `host:port` or `[v6]:port`. Returns null for anything that is
         * not a plain address — never a partially accepted value.
         */
        fun parse(raw: String?): WanEndpoint? {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty() || text.length > MAX_HOST_CHARS + 8) return null
            // No scheme, no path, no query, no credentials. These are refused
            // rather than stripped: silently dropping a scheme would accept a
            // URL with userinfo as a bare `host:port`.
            if (text.any { it.isISOControl() || it == ' ' || it == '\t' }) return null
            if (text.contains("://") || text.contains('/') || text.contains('?') ||
                text.contains('#') || text.contains('@')
            ) {
                return null
            }

            val host: String
            val portText: String
            if (text.startsWith("[")) {
                val close = text.indexOf(']')
                if (close < 0) return null
                host = text.substring(1, close)
                if (close + 1 >= text.length || text[close + 1] != ':') return null
                portText = text.substring(close + 2)
                if (!IPV6.matches(host) || host.count { it == ':' } < 2) return null
                val port = parsePort(portText) ?: return null
                return WanEndpoint(host.lowercase(), port, Kind.IPV6)
            }

            val colon = text.lastIndexOf(':')
            if (colon <= 0 || colon == text.length - 1) return null
            host = text.substring(0, colon)
            portText = text.substring(colon + 1)
            if (host.contains(':')) return null

            val port = parsePort(portText) ?: return null
            val ipv4 = IPV4.matchEntire(host)
            if (ipv4 != null) {
                for (index in 1..4) {
                    val octet = ipv4.groupValues[index].toIntOrNull() ?: return null
                    if (octet !in 0..255) return null
                }
                return WanEndpoint(host, port, Kind.IPV4)
            }
            if (!validHostname(host)) return null
            return WanEndpoint(host.lowercase(), port, Kind.HOSTNAME)
        }

        /** Builds an endpoint from parts, refusing the same things [parse] does. */
        fun of(host: String, port: Int): WanEndpoint? = parse("$host:$port")

        /**
         * Rebuilds an endpoint from the [toJson] shape.
         *
         * The `kind` field is what makes IPv6 survive a round trip: an
         * unbracketed IPv6 literal is ambiguous with `host:port`, so the
         * bracketed form is restored from the declared kind. A document that
         * omits `kind` is still parsed when it is unambiguous.
         */
        fun fromJson(raw: Any?): WanEndpoint? {
            val map = raw as? Map<*, *> ?: return null
            val host = map["host"] as? String ?: return null
            val port = (map["port"] as? Number)?.toInt() ?: return null
            val kind = (map["kind"] as? String)?.let { wire ->
                Kind.entries.firstOrNull { it.name.equals(wire, ignoreCase = true) }
            }
            val text = if (kind == Kind.IPV6) "[$host]:$port" else "$host:$port"
            return parse(text)
        }

        private fun parsePort(text: String): Int? {
            if (text.isEmpty() || text.length > 5) return null
            if (!text.all { it in '0'..'9' }) return null
            val port = text.toIntOrNull() ?: return null
            return port.takeIf { it in MIN_PORT..MAX_PORT }
        }

        private fun validHostname(host: String): Boolean {
            if (host.isEmpty() || host.length > MAX_HOST_CHARS) return false
            if (!host.all { it.isLetterOrDigit() || it == '.' || it == '-' }) return false
            val labels = host.trimEnd('.').split('.')
            if (labels.isEmpty()) return false
            // A single-label name is legal on a LAN (`nas`), so it is accepted.
            return labels.all { label ->
                label.isNotEmpty() &&
                    label.length <= MAX_LABEL_CHARS &&
                    LABEL.matches(label.lowercase())
            }
        }
    }
}

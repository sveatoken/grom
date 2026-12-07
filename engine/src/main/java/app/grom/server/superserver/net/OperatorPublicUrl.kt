// SPDX-License-Identifier: Apache-2.0
package app.grom.server.superserver.net

import java.util.Locale

/**
 * The public `https` address the operator published for this phone (D150).
 *
 * A tunnel that Grom itself runs prints its address in a banner and Grom
 * **reads** it (D137). A tunnel the operator runs elsewhere — `cloudflared`
 * with a named tunnel, a paid Pinggy domain, Caddy on a VPS, Tailscale Funnel —
 * prints nothing to this process. The address exists, clients need it, and the
 * only honest way to obtain it is to ask the operator.
 *
 * This type is the one rule for that string: it is `https` (an app key sent over
 * plain `http` would be readable on the path), it is a **base** URL with no
 * path, query, fragment or credentials, and it is not this phone's own loopback
 * address (a published address that points at `127.0.0.1` is a typo, not a
 * destination).
 *
 * It says nothing about whether the address answers. Grom never probes it: a
 * phone reaching its own public address leaves through the carrier and comes
 * back, so a failure there is not evidence about the server (D148). Everything
 * that prints this URL MUST print it as operator-provided and unmeasured.
 *
 * Pure Kotlin — no `android.*`, no I/O — so the rule is a JVM test.
 */
object OperatorPublicUrl {

    /** The same ceiling the Lightning backend URL uses; a base URL is short. */
    const val MAX_LENGTH: Int = 512

    /** The only scheme a published address may use. */
    const val SCHEME: String = "https://"

    private const val MAX_HOST: Int = 253

    private val LABEL: Regex = Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?$")

    private val IPV4: Regex = Regex("^[0-9]{1,3}(\\.[0-9]{1,3}){3}$")

    /**
     * The normalised base URL, or `null` when [raw] is blank or not acceptable.
     * The scheme and the host are lower-cased so two spellings of one address
     * cannot be stored twice.
     */
    fun normalize(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || problem(text) != null) return null
        val rest = text.substring(SCHEME.length)
        val authority = if (rest.endsWith("/")) rest.dropLast(1) else rest
        return SCHEME + authority.lowercase(Locale.ROOT)
    }

    /**
     * A human problem with [raw], or `null` when it is acceptable — including
     * when it is blank, which means "no published address was given".
     *
     * The messages are shown to the operator and are therefore sentences, not
     * codes; the stable code belongs to [app.grom.server.superserver.SuperServerConfig.validate],
     * which wraps this answer as `BAD_OPERATOR_URL`.
     */
    fun problem(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        if (text.length > MAX_LENGTH) {
            return "the address must be at most $MAX_LENGTH characters"
        }
        if (text.any { it.isWhitespace() || it.isISOControl() }) {
            return "the address must not contain spaces or control characters"
        }
        val lower = text.lowercase(Locale.ROOT)
        if (!lower.startsWith(SCHEME)) {
            return if (lower.startsWith("http://")) {
                "a published address must use https://; plain http would send an app key in clear text"
            } else {
                "a published address must start with https://"
            }
        }
        val rest = text.substring(SCHEME.length)
        if (rest.isEmpty()) return "the address has no host"
        if (rest.contains('@')) return "the address must not carry a user name or password"
        if (rest.contains('?')) return "the address must not carry a query"
        if (rest.contains('#')) return "the address must not carry a fragment"
        val authority = if (rest.endsWith("/")) rest.dropLast(1) else rest
        if (authority.isEmpty()) return "the address has no host"
        if (authority.contains('/')) return "the address must be a base URL, without a path"
        if (authority.count { it == ':' } > 1) {
            return "an IPv6 literal is not supported here; use a host name"
        }
        val colon = authority.lastIndexOf(':')
        val host = if (colon >= 0) authority.substring(0, colon) else authority
        val port = if (colon >= 0) authority.substring(colon + 1) else null
        if (port != null) {
            val number = port.toIntOrNull()
            if (port.isEmpty() || port.any { !it.isDigit() } || number == null || number !in 1..65535) {
                return "the port must be a number between 1 and 65535"
            }
        }
        val hostProblem = hostProblem(host)
        if (hostProblem != null) return hostProblem
        return null
    }

    private fun hostProblem(raw: String): String? {
        val host = raw.lowercase(Locale.ROOT)
        if (host.isEmpty()) return "the address has no host"
        if (host.length > MAX_HOST) return "the host is longer than $MAX_HOST characters"
        if (IPV4.matches(host)) {
            if (host.split('.').any { it.toInt() !in 0..255 }) return "the IPv4 address is not valid"
            // The wildcard address is written as a literal only in the bind
            // policy (D39), so it is recognised here by shape: every octet is
            // zero. `127.0.0.0/8` is this device's own loopback.
            if (host.split('.').all { it.toInt() == 0 } || host.startsWith("127.")) {
                return "a published address cannot point at this phone"
            }
            return null
        }
        if (host == "localhost" || host.endsWith(".localhost")) {
            return "a published address cannot point at this phone"
        }
        if (host.startsWith('.') || host.endsWith('.') || host.contains("..")) {
            return "the host is not a valid name"
        }
        for (label in host.split('.')) {
            if (label.isEmpty() || label.length > 63 || !LABEL.matches(label)) {
                return "the host is not a valid name"
            }
        }
        return null
    }
}

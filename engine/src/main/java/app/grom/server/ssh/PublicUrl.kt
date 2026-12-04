// SPDX-License-Identifier: Apache-2.0
package app.grom.server.ssh

/**
 * The public address an edge prints on its session channel (D137).
 *
 * This is the whole of the parsing the tunnel needs, kept as a pure function so
 * every rule below is provable on a JVM without a socket, an account or an
 * edge:
 *
 *  - addresses are matched **by scheme**, never by a hard-coded domain. Pinggy
 *    has issued free tunnels on more than one domain over time, and a list of
 *    domains compiled into this file would silently stop matching the day that
 *    list changes — the tunnel would come up and report no address;
 *  - the edge's own pages are not the tunnel. `pinggy.io`, its documentation
 *    and its dashboard appear in the same session output, and handing one of
 *    them to the operator as "your public URL" would be worse than reporting
 *    nothing;
 *  - HTTPS wins. The tunnel carries both spellings; the one an app can paste
 *    into a "Server URL" field is the TLS one, so it is ranked first and is the
 *    address Grom reports as *the* URL.
 *
 * Nothing here is a network call, a file read or a clock read.
 */
object PublicUrl {

    /**
     * What a session's output said.
     *
     * [urls] is every address in rank order, [preferred] the one Grom reports
     * (the first HTTPS address, never a plain one while an HTTPS one exists),
     * and [lifetimeMs] the session length the edge stated, or null when it did
     * not state one. Null means "not measured" and is never filled in with a
     * guess.
     */
    data class Found(
        val urls: List<String>,
        val preferred: String?,
        val lifetimeMs: Long?
    ) {
        val isEmpty: Boolean get() = urls.isEmpty()
    }

    /** The whole parse, bounded so a hostile banner cannot cost unbounded work. */
    fun read(lines: Iterable<String>): Found {
        val bounded = ArrayList<String>(MAX_LINES)
        for (line in lines) {
            if (bounded.size >= MAX_LINES) break
            bounded.add(line.take(MAX_LINE_CHARS))
        }
        val urls = rank(bounded.flatMap { extract(it) })
        // A preferred address must be HTTPS: reporting an http:// URL as "the"
        // address would be a security regression dressed as convenience.
        val preferred = urls.firstOrNull { isSecure(it) }
        return Found(urls, preferred, lifetimeMs(bounded))
    }

    /** Every address on one line, in the order they appear. */
    fun extract(line: String): List<String> {
        val out = ArrayList<String>(2)
        for (match in URL.findAll(line)) {
            var url = match.value
            // Prose around an address leaves punctuation attached to it.
            url = url.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '>', '\'', '"')
            if (url.length <= MAX_URL_CHARS) {
                val host = hostOf(url) ?: continue
                if (host in NOT_THIS_TUNNEL) continue
                if (!hasUsableHost(host)) continue
                out.add(url)
            }
        }
        return out
    }

    /** HTTPS first, then HTTP, then anything else, each keeping its own order. */
    fun rank(urls: List<String>): List<String> {
        val seen = LinkedHashSet<String>()
        for (url in urls) {
            val trimmed = url.trim()
            if (trimmed.isEmpty()) continue
            seen.add(trimmed)
        }
        // One key only: `sortedWith` is stable, so the encounter order is kept
        // inside each scheme. A second `indexOf` key would make this quadratic
        // in the number of addresses a banner happens to contain.
        return seen.sortedWith(compareBy { schemeWeight(it) })
    }

    /**
     * The session length the edge stated, in milliseconds.
     *
     * The wording is matched loosely because it is prose: "expires in 60
     * minutes", "expire in 1 hour". When it is absent the answer is `null` — the
     * caller then falls back to a documented default and says so, rather than
     * presenting a guess as a measurement.
     */
    fun lifetimeMs(lines: Iterable<String>): Long? {
        for (line in lines) {
            val match = LIFETIME.find(line) ?: continue
            val value = match.groupValues[1].toLongOrNull() ?: continue
            if (value <= 0L) continue
            val unit = match.groupValues[2].lowercase()
            val factor = when (unit) {
                "second" -> SECOND_MS
                "minute" -> MINUTE_MS
                "hour" -> HOUR_MS
                "day" -> DAY_MS
                else -> continue
            }
            // Refuse *before* multiplying. `value * factor` wraps for a large
            // `value`, and a wrapped product is negative — which passes the
            // `> MAX_LIFETIME_MS` test below and would be returned as a
            // measured lifetime. A banner claiming a decade is not a session
            // length, and one claiming Long.MAX_VALUE minutes is not either.
            if (value > MAX_LIFETIME_MS / factor) continue
            val total = value * factor
            if (total > MAX_LIFETIME_MS) continue
            return total
        }
        return null
    }

    /** The host of a URL, lower-cased; null when it has none. */
    fun hostOf(url: String): String? {
        val separator = url.indexOf(SCHEME_SEPARATOR)
        if (separator <= 0) return null
        val rest = url.substring(separator + SCHEME_SEPARATOR.length)
        if (rest.isEmpty()) return null
        val end = rest.indexOfFirst { it == '/' || it == '?' || it == '#' || it == ':' }
        val host = if (end < 0) rest else rest.substring(0, end)
        val lowered = host.trim().lowercase()
        return lowered.ifEmpty { null }
    }

    /** True when [url] is an HTTPS address, i.e. one an app may be pointed at. */
    fun isSecure(url: String?): Boolean =
        url != null && url.regionMatches(0, SECURE_SCHEME, 0, SECURE_SCHEME.length, true)

    // ------------------------------------------------------------------ internals

    /** The URL regex matches case-insensitively, so the ranking must too. */
    private fun schemeWeight(url: String): Int = when {
        url.regionMatches(0, SECURE_SCHEME, 0, SECURE_SCHEME.length, true) -> 0
        url.regionMatches(0, PLAIN_SCHEME, 0, PLAIN_SCHEME.length, true) -> 1
        else -> 2
    }

    /**
     * A host must look like a name or an IPv4 literal. This is not a security
     * boundary — the URL is only ever shown and copied — but a banner line that
     * happens to contain `foo://bar baz` should not become a "public address".
     */
    private fun hasUsableHost(host: String): Boolean {
        if (host.length > MAX_HOST_CHARS) return false
        if (host.startsWith('.') || host.endsWith('.')) return false
        if (host.contains("..")) return false
        return host.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }
    }

    /**
     * Addresses the edge prints about itself rather than about this tunnel.
     *
     * Measured from the reference implementation's own list; the point is that
     * the edge's home page and documentation are not a tunnel endpoint.
     */
    private val NOT_THIS_TUNNEL: Set<String> = setOf(
        "localhost",
        "127.0.0.1",
        "pinggy.io",
        "www.pinggy.io",
        "dashboard.pinggy.io",
        "docs.pinggy.io",
        "blog.pinggy.io"
    )

    private const val SECURE_SCHEME = "https://"
    private const val PLAIN_SCHEME = "http://"
    private const val SCHEME_SEPARATOR = "://"

    /**
     * Matched by scheme on purpose (see the class comment). `tcp://` and
     * `tls://` are included because an edge may answer a TCP tunnel the same
     * way, and reporting it costs nothing.
     */
    private val URL: Regex = Regex(
        "(?:https?|tcp|tls)://[^\\s<>\"',;)\\]}]+",
        RegexOption.IGNORE_CASE
    )

    private val LIFETIME: Regex = Regex(
        "expire[sd]?\\s+in\\s+(\\d+)\\s*(second|minute|hour|day)s?",
        RegexOption.IGNORE_CASE
    )

    private const val MAX_LINES: Int = 200
    private const val MAX_LINE_CHARS: Int = 2_000
    private const val MAX_URL_CHARS: Int = 512
    private const val MAX_HOST_CHARS: Int = 253

    private const val SECOND_MS: Long = 1_000
    private const val MINUTE_MS: Long = 60_000
    private const val HOUR_MS: Long = 3_600_000
    private const val DAY_MS: Long = 86_400_000

    /** Nothing longer than a week is treated as a session length. */
    private const val MAX_LIFETIME_MS: Long = 7 * DAY_MS
}

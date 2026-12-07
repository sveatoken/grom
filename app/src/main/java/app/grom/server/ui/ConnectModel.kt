// SPDX-License-Identifier: Apache-2.0
package app.grom.server.ui

import java.util.Locale

/**
 * "How a client connects": the one place that turns the measured data-plane
 * status into the exact base URLs, header and command another app uses
 * (D142, D148).
 *
 * This file is deliberately pure Kotlin: no `android.*`, no resources, no I/O.
 * The activity decides how to say each state; this decides *whether there is a
 * URL at all* and what it is. That split is what makes "never show an address
 * that does not answer" a JVM test (D30, D56).
 *
 * The rule: a URL is offered only when the whole chain is measured — the plane
 * is enabled and running, it is not bound to an address the device lost
 * (`BindFreshness`), and, for a tunnel, the tunnel has printed its address.
 * Anything else answers `null`, and the screen says why instead of showing a
 * hopeful address.
 *
 * Three roads are named separately (D148), because they are three different
 * answers to "where is the server" and a client needs the one that applies:
 *
 *  * **local** — `127.0.0.1`, another app on this phone;
 *  * **LAN** — this phone's address on the local network;
 *  * **remote** — the tunnel's HTTPS address, when one is live.
 *
 * A fourth road is added by the operator (D150): the public `https` address they
 * published for this phone, for a tunnel Grom does not run and therefore cannot
 * read. It is never measured — a phone probing its own public address leaves
 * through the carrier and comes back (D148) — and the card prints it as
 * operator-provided, never as a green lamp.
 *
 * A socket bound to one specific address answers **only** on that address, so a
 * loopback bind has no LAN URL; a wildcard bind answers on both, so it has a
 * local URL and, when the device's LAN address was measured, a LAN one.
 */
enum class ConnectState {
    /** Not enabled, or not running: nothing listens. */
    OFF,

    /** A listen was attempted and failed (the `error` field of the super status). */
    ERROR,

    /** Running, but bound to an address that is no longer on this device. */
    STALE,

    /** Reachable from this phone only. */
    LOOPBACK,

    /** Reachable from the local network. */
    LAN,

    /** Bound to every interface; more than one address can be used. */
    PUBLIC,

    /** Reachable through a live public tunnel, which supplies the URL. */
    TUNNEL,

    /** The operator published an address; Grom prints it and cannot measure it. */
    PUBLISHED
}

/** Which road to the server an endpoint is. */
enum class EndpointKind { LOCAL, LAN, REMOTE, PUBLISHED }

/**
 * One URL that a client can configure, with what was *measured* about it.
 *
 * [reachable] is the answer of the last probe of this exact URL: `true` the
 * server answered, `false` it did not, `null` nobody asked yet (or the address
 * changed since the measurement, in which case the old answer is not about this
 * URL and is dropped).
 *
 * A [EndpointKind.PUBLISHED] endpoint is always `null`: the operator's published
 * address is never probed (D150, D148), and the card's own words say so.
 */
data class Endpoint(
    val kind: EndpointKind,
    /** The plane's `http` base for a host and port, or the tunnel's `https` one. */
    val url: String,
    val reachable: Boolean? = null,
    /** Round-trip time of the measured answer; null when not measured. */
    val latencyMs: Long? = null,
    /** When the answer was measured; 0 when it never was. */
    val probedAtMs: Long = 0L
) {
    /** True when a probe has produced an answer for this exact URL. */
    val measured: Boolean get() = reachable != null
}

/**
 * One projection of a status document, ready to render.
 *
 * [url] is the primary base a client configures — the widest road that exists:
 * the operator's published address, then the live tunnel, then LAN, then local.
 * The published address leads because it is the address the operator chose for
 * clients and the only one that survives a tunnel that Grom does not run; it is
 * also the only road printed as unmeasured. [endpoints] is the full list, so the
 * screen can offer every road with its own Copy action and its own measured
 * state.
 */
data class ConnectCard(
    val state: ConnectState,
    /** The primary base URL; null when nothing is reachable. */
    val url: String?,
    /** One copy-paste probe; null when there is no [url]. */
    val curl: String?,
    /** The scopes the enabled app keys share; empty when none, or when they differ. */
    val scopes: List<String>,
    /** How many app keys are enabled. */
    val keyCount: Int,
    /** True when the enabled keys do not all carry the same scopes. */
    val scopesVary: Boolean,
    /** True when at least one enabled key stores a scope list that cannot be read. */
    val scopesUnreadable: Boolean,
    /** The listening port when the status names one; 0 otherwise. */
    val port: Int,
    /** Every usable road, widest first; empty when nothing is reachable. */
    val endpoints: List<Endpoint> = emptyList()
) {
    /** True when there is something to copy: the primary URL, and nothing else. */
    val copyable: Boolean get() = url != null

    /** True when at least one app key exists, so the bearer header can work. */
    val hasKey: Boolean get() = keyCount > 0

    /** The loopback road, when this plane answers on it. */
    val localUrl: String? get() = endpoint(EndpointKind.LOCAL)?.url

    /** The local-network road, when one exists. */
    val lanUrl: String? get() = endpoint(EndpointKind.LAN)?.url

    /** The tunnel road, when one is live. */
    val remoteUrl: String? get() = endpoint(EndpointKind.REMOTE)?.url

    /** The address the operator published, when one is set (D150). */
    val publishedUrl: String? get() = endpoint(EndpointKind.PUBLISHED)?.url

    /** True when at least one road carries a measured answer. */
    val hasMeasuredAnswer: Boolean get() = endpoints.any { it.measured }

    fun endpoint(kind: EndpointKind): Endpoint? = endpoints.firstOrNull { it.kind == kind }
}

object ConnectModel {

    /** The one placeholder that may appear in UI text; never a real secret. */
    const val KEY_PLACEHOLDER: String = "YOUR_APP_KEY"

    /** The header an ordinary app sends, with the placeholder, never a key. */
    const val BEARER_HEADER: String = "Authorization: Bearer $KEY_PLACEHOLDER"

    /**
     * Written as a scheme with nothing after it: this compiles no host, which is
     * the rule the policy gate enforces, and the host always comes from the
     * measured status.
     */
    private const val HTTP_SCHEME: String = "http://"

    private const val HTTPS_SCHEME: String = "https://"

    /** The one address a loopback listener — and every non-loopback one — answers on. */
    private const val LOOPBACK_HOST: String = "127.0.0.1"

    private const val STATUS_PATH: String = "/v1/status"

    private const val HEALTH_PATH: String = "/v1/health"

    private val HOST_PORT: Regex = Regex("^[A-Za-z0-9][A-Za-z0-9.\\-]*:[0-9]{1,5}$")

    private val IPV4: Regex = Regex("^[0-9]{1,3}(\\.[0-9]{1,3}){3}$")

    /**
     * Builds the card from the two documents the screen already has: the
     * `super` block of `/v1/status`, and the top-level `publicUrl` of
     * `/v1/ssh/status` (the address is offered only when exactly one tunnel is
     * live). The operator's published address travels inside the `super` block
     * as `operatorUrl = {url, source, measured}`, so this model never reads the
     * configuration file itself (D150).
     *
     * [appKeyScopes] is one scope-name list per **enabled** key; `null` means
     * the stored list could not be decoded. Passing the stored records rather
     * than a count is deliberate: the screen must be able to say what a key may
     * do, and must not pretend a key carries a scope it does not.
     */
    fun build(
        superBlock: Map<*, *>?,
        publicUrl: String?,
        appKeyScopes: List<List<String>?>
    ): ConnectCard {
        val port = (superBlock?.get("port") as? Number)?.toInt() ?: 0
        val scopes = sharedScopes(appKeyScopes)
        val base = ConnectCard(
            state = ConnectState.OFF,
            url = null,
            curl = null,
            scopes = scopes.names,
            keyCount = appKeyScopes.size,
            scopesVary = scopes.vary,
            scopesUnreadable = scopes.unreadable,
            port = port
        )
        if (superBlock == null) return base

        val error = (superBlock["error"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val enabled = superBlock["enabled"] == true
        val running = superBlock["running"] == true
        val stale = superBlock["stale"] == true
        val bind = (superBlock["bind"] as? String)?.uppercase(Locale.ROOT)
        val address = (superBlock["address"] as? String)?.trim()
        // The operator's published address (D150). The status names its source,
        // and the card keeps it only while that source is the operator: a value
        // published as something else is not this card's to print.
        val operator = superBlock["operatorUrl"] as? Map<*, *>
        val published = publishedUrl(
            operator?.takeIf { (it["source"] as? String) == "operator" }?.get("url") as? String
        )

        val state = when {
            error != null -> ConnectState.ERROR
            !enabled || !running -> ConnectState.OFF
            stale -> ConnectState.STALE
            published != null -> ConnectState.PUBLISHED
            tunnelUrl(publicUrl) != null -> ConnectState.TUNNEL
            bind == "LAN" -> ConnectState.LAN
            bind == "PUBLIC" -> ConnectState.PUBLIC
            else -> ConnectState.LOOPBACK
        }

        if (state == ConnectState.ERROR || state == ConnectState.OFF || state == ConnectState.STALE) {
            // The state itself is the answer: there is no URL and the screen
            // says which sentence it is.
            return base.copy(state = state)
        }

        // The plane is live and the address it bound is still on the device. The
        // local and LAN roads below are measured; the operator's published road
        // is the one this process cannot check, and it says so.
        val remote = tunnelUrl(publicUrl)
        val local = when (bind) {
            "LOOPBACK" -> localUrl(address)
            // A wildcard listener answers on loopback too.
            "PUBLIC" -> loopbackUrl(port)
            // A LAN listener is bound to one address and answers nowhere else.
            else -> null
        }
        val lan = when (bind) {
            "LAN" -> localUrl(address)
            "PUBLIC" -> lanUrl((superBlock["lanAddress"] as? String), port)
            else -> null
        }

        val probed = ProbeReading.read(superBlock["probe"] as? Map<*, *>)
        val endpoints = listOfNotNull(
            // The operator's address leads: it is the one a client is meant to
            // hold, and the row beside it says it was not measured here.
            published?.let { Endpoint(EndpointKind.PUBLISHED, it) },
            remote?.let { endpointWith(EndpointKind.REMOTE, it, probed.at("remote", it)) },
            lan?.let { endpointWith(EndpointKind.LAN, it, probed.at("lan", it)) },
            local?.let { endpointWith(EndpointKind.LOCAL, it, probed.at("local", it)) }
        )
        val primary = endpoints.firstOrNull()?.url
        return base.copy(
            state = state,
            url = primary,
            curl = primary?.let { curlFor(it, hasKey = appKeyScopes.isNotEmpty()) },
            endpoints = endpoints
        )
    }

    /**
     * The tunnel's address, accepted only when it is a base URL a client may
     * hold: an `http(s)` scheme, a non-empty host, no path, no userinfo and no
     * query or fragment (S6-R002). A trailing slash is dropped so the paths
     * below never become `//v1/…`; a URL that already carries a path is refused,
     * because the base URL is the one thing a client configures.
     */
    fun tunnelUrl(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val lower = text.lowercase(Locale.ROOT)
        val scheme = when {
            lower.startsWith(HTTPS_SCHEME) -> HTTPS_SCHEME
            lower.startsWith(HTTP_SCHEME) -> HTTP_SCHEME
            else -> return null
        }
        val rest = text.substring(scheme.length)
        if (rest.isEmpty()) return null
        if (rest.any { it.isWhitespace() || it.isISOControl() }) return null
        if (rest.contains('@') || rest.contains('?') || rest.contains('#')) return null
        val authority = rest.trimEnd('/')
        if (authority.isEmpty() || authority.startsWith(":") || authority.contains('/')) return null
        return scheme + authority
    }

    /**
     * The operator's published address: a base URL that must be `https` (D150).
     *
     * `http` is refused even though [tunnelUrl] accepts it. A tunnel's plain
     * `http` is only ever a loopback or LAN road, while a published address is
     * reached across the internet, where an app key in clear text is readable on
     * the path.
     */
    fun publishedUrl(raw: String?): String? {
        val base = tunnelUrl(raw) ?: return null
        return if (base.startsWith(HTTPS_SCHEME)) base else null
    }

    /**
     * The plane's own listener as a URL. Only a `host:port` is accepted, and the
     * wildcard address is not a URL a client can use — it means "every
     * interface", which has no single address.
     */
    fun localUrl(address: String?): String? {
        val text = address?.trim().orEmpty()
        if (text.isEmpty() || text == "not bound") return null
        if (text.startsWith("0.0.0.0:")) return null
        if (!HOST_PORT.matches(text)) return null
        val port = text.substringAfterLast(':').toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        return HTTP_SCHEME + text
    }

    /** The loopback base for a wildcard bind, from the measured port only. */
    fun loopbackUrl(port: Int): String? =
        if (port in 1..65535) "$HTTP_SCHEME$LOOPBACK_HOST:$port" else null

    /**
     * A LAN base from the address the status measured and the port the listener
     * uses. The address must be a bare IPv4 literal: a hostname here would be a
     * name this model invented, and the status publishes addresses only.
     */
    fun lanUrl(address: String?, port: Int): String? {
        val host = address?.trim().orEmpty()
        if (host.isEmpty() || !IPV4.matches(host)) return null
        if (host.split('.').any { it.toIntOrNull() !in 0..255 }) return null
        if (host == "0.0.0.0" || host.startsWith("127.")) return null
        return baseUrl(host, port)
    }

    private fun baseUrl(host: String, port: Int): String? =
        if (port in 1..65535) "$HTTP_SCHEME$host:$port" else null

    /**
     * One command that proves both reachability and the credential. Without a
     * key it asks the one route that needs no credential (`/v1/health`); with
     * one it asks a scoped route, so a failure names the missing grant.
     */
    fun curlFor(url: String?, hasKey: Boolean): String? {
        val base = url?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return null
        return if (hasKey) {
            "curl -sS -H '$BEARER_HEADER' '$base$STATUS_PATH'"
        } else {
            "curl -sS '$base$HEALTH_PATH'"
        }
    }

    /**
     * The last probe document, projected to the one question a card asks: does
     * *this exact URL* have a measured answer?
     *
     * A measurement taken against a different address is not reused. A phone
     * changes network, the plane rebinds, and the old "up" would then be a green
     * lamp over an address that is no longer the one on screen.
     */
    private class ProbeReading(
        private val entries: Map<String, Map<*, *>>
    ) {
        fun at(name: String, url: String): Measured? {
            val entry = entries[name] ?: return null
            val measuredUrl = (entry["url"] as? String)?.trim() ?: return null
            if (measuredUrl.trimEnd('/') != url.trimEnd('/')) return null
            val state = (entry["state"] as? String)?.lowercase(Locale.ROOT) ?: return null
            if (state != "up" && state != "down") return null
            val latency = (entry["latencyMs"] as? Number)?.toLong()?.takeIf { it >= 0 }
            return Measured(
                reachable = state == "up",
                latencyMs = if (state == "up") latency else null,
                atMs = (entry["atMs"] as? Number)?.toLong() ?: 0L
            )
        }

        companion object {
            fun read(raw: Map<*, *>?): ProbeReading {
                if (raw == null) return ProbeReading(emptyMap())
                val entries = LinkedHashMap<String, Map<*, *>>()
                for (name in listOf("remote", "lan", "local")) {
                    (raw[name] as? Map<*, *>)?.let { entries[name] = it }
                }
                return ProbeReading(entries)
            }
        }
    }

    private data class Measured(val reachable: Boolean, val latencyMs: Long?, val atMs: Long)

    /** Expands one measured value into the endpoint's three extra fields. */
    private fun endpointWith(kind: EndpointKind, url: String, measured: Measured?): Endpoint =
        if (measured == null) {
            Endpoint(kind, url)
        } else {
            Endpoint(kind, url, measured.reachable, measured.latencyMs, measured.atMs)
        }

    /**
     * The scopes all enabled keys share. Keys may carry different grants — the
     * document allows it — so a union would overstate what any one key may do;
     * the honest answer is "they differ" and the screen sends the operator to
     * the per-key list. A list that could not be decoded is neither "empty" nor
     * "different": it is unreadable, and the card says so instead of inventing
     * a scope name.
     */
    private fun sharedScopes(appKeyScopes: List<List<String>?>): ScopeSummary {
        if (appKeyScopes.isEmpty()) return ScopeSummary(emptyList(), vary = false, unreadable = false)
        if (appKeyScopes.any { it == null }) {
            return ScopeSummary(emptyList(), vary = false, unreadable = true)
        }
        val sets = appKeyScopes.map { list ->
            list.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        }
        val first = sets.first()
        return if (sets.all { it == first }) {
            ScopeSummary(first.sorted(), vary = false, unreadable = false)
        } else {
            ScopeSummary(emptyList(), vary = true, unreadable = false)
        }
    }

    private data class ScopeSummary(
        val names: List<String>,
        val vary: Boolean,
        val unreadable: Boolean
    )
}

// SPDX-License-Identifier: Apache-2.0
package app.grom.server.ui

import java.util.Locale

/**
 * "How a client connects": the one place that turns the measured data-plane
 * status into the exact base URL, header and command another app uses (D142).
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

    /** Bound to every interface; no single address to print. */
    PUBLIC,

    /** Reachable through a live public tunnel, which supplies the URL. */
    TUNNEL
}

/**
 * One projection of a status document, ready to render.
 *
 * [url] is the base a client configures; it is never a secret and never the
 * control plane. [curl] uses [KEY_PLACEHOLDER], never a real key: the card is
 * on screen, and a key shown once must not be echoed by a status refresh.
 */
data class ConnectCard(
    val state: ConnectState,
    /** `http://<host>:<port>` or the tunnel's `https://<host>`; null when unreachable. */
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
    val port: Int
) {
    /** True when there is something to copy: the URL, and nothing else. */
    val copyable: Boolean get() = url != null

    /** True when at least one app key exists, so the bearer header can work. */
    val hasKey: Boolean get() = keyCount > 0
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

    private const val STATUS_PATH: String = "/v1/status"

    private const val HEALTH_PATH: String = "/v1/health"

    private val HOST_PORT: Regex = Regex("^[A-Za-z0-9][A-Za-z0-9.\\-]*:[0-9]{1,5}$")

    /**
     * Builds the card from the two documents the screen already has: the
     * `super` block of `/v1/status`, and the top-level `publicUrl` of
     * `/v1/ssh/status` (the address is offered only when exactly one tunnel is
     * live).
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

        val state = when {
            error != null -> ConnectState.ERROR
            !enabled || !running -> ConnectState.OFF
            stale -> ConnectState.STALE
            else -> when {
                tunnelUrl(publicUrl) != null -> ConnectState.TUNNEL
                bind == "PUBLIC" -> ConnectState.PUBLIC
                bind == "LAN" -> ConnectState.LAN
                else -> ConnectState.LOOPBACK
            }
        }
        val url = when (state) {
            ConnectState.TUNNEL -> tunnelUrl(publicUrl)
            ConnectState.LOOPBACK, ConnectState.LAN -> localUrl(address)
            else -> null
        }
        return base.copy(
            state = state,
            url = url,
            curl = url?.let { curlFor(it, hasKey = appKeyScopes.isNotEmpty()) }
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
     * The plane's own listener as a URL. Only a `host:port` is accepted, and the
     * wildcard address is not a URL a client can use — it means "every
     * interface", which is [ConnectState.PUBLIC] and has no single address.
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

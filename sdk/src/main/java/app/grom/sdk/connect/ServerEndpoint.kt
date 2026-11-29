// SPDX-License-Identifier: Apache-2.0
package app.grom.sdk.connect

/**
 * Where a client sends its requests: this phone's server, or a server somewhere
 * else (D122).
 *
 * The point of this type is that **the caller does not change when the server
 * moves**. A wallet that talks to an embedded Grom on the same device, a VPS
 * behind a tunnel, or a friend's phone on the LAN uses the same
 * [GromConnectClient] and the same calls; only the configuration value changes.
 *
 * Two forms, and no third:
 *
 *  * `local:47002` — the loopback server on this device. This is the form an
 *    embedding host uses, and it needs no DNS name and no certificate.
 *  * `https://host:port` or `http://host:port` — any other server. The URL is
 *    validated by [GromConnectClient.normalizeBaseUrl], which refuses a path, a
 *    query, a fragment and credentials, because every one of them would change
 *    the signed request string.
 *
 * A bare `host:port` with no scheme is **not** accepted. Guessing `http` or
 * `https` for an address the operator typed would silently pick a security
 * level; the caller has to say which one it means.
 */
data class ServerEndpoint(
    val baseUrl: String,
    val kind: Kind
) {

    enum class Kind { LOCAL, REMOTE }

    fun isLocal(): Boolean = kind == Kind.LOCAL

    /** A client for this endpoint, using the default transport. */
    fun client(): GromConnectClient = GromConnectClient(baseUrl)

    companion object {

        /** The loopback address an embedded server binds by default. */
        const val DEFAULT_LOCAL_PORT: Int = 47_002

        /** `http://127.0.0.1:<port>` — a local server never needs TLS. */
        fun local(port: Int = DEFAULT_LOCAL_PORT): ServerEndpoint {
            require(port in 1..65_535) { "the server port is out of range" }
            return ServerEndpoint("http://127.0.0.1:$port", Kind.LOCAL)
        }

        /** A remote server, given a scheme and authority. */
        fun remote(rawUrl: String): ServerEndpoint =
            ServerEndpoint(GromConnectClient.normalizeBaseUrl(rawUrl), Kind.REMOTE)

        /**
         * Reads one configuration value.
         *
         * `local:<port>` produces a loopback endpoint; anything else must be a
         * full URL. Returns null for an empty or unrecognised value rather than
         * defaulting to something the operator did not choose — a client that
         * silently falls back to a public host would be the worst possible
         * default.
         */
        fun fromConfig(raw: String?): ServerEndpoint? {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return null
            if (text.startsWith("local:", ignoreCase = true)) {
                val port = text.substringAfter(':').trim().toIntOrNull() ?: return null
                if (port !in 1..65_535) return null
                return local(port)
            }
            return runCatching { remote(text) }.getOrNull()
        }

        /** True when [raw] names the loopback form. Useful for a UI hint. */
        fun isLocalConfig(raw: String?): Boolean =
            raw?.trim()?.startsWith("local:", ignoreCase = true) == true
    }
}

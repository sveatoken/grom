// SPDX-License-Identifier: Apache-2.0
package app.grom.server.superserver

import app.grom.server.http.HttpRequest
import app.grom.server.superserver.net.LoopbackTransport
import java.util.Locale

/**
 * Everything the data plane may know about hosted programs (T-16, T-17, D133).
 *
 * One seam, five answers, and no more: what a program's port is, what exists,
 * what one program looks like, its recent log, and one control action. The
 * gateway needs a port and nothing else — no title, no environment, no secret.
 * A bridge that can see more than it needs is a bridge that can leak more than
 * it should.
 *
 * Every method has a default here so a host that installs no manager (the
 * peripheral role, or a host with no programs) answers "none" instead of
 * failing: an older server and a server with no programs must look the same to a
 * client.
 */
interface AppGatewayPort {

    /** The loopback port of a *running* program, or a named refusal. */
    fun target(id: String): AppTarget = AppTarget.Refused(503, "APPS_NOT_AVAILABLE")

    /** The catalogue for `GET /v1/apps`; ids, states and ports, never paths. */
    fun catalogue(): List<Map<String, Any?>> = emptyList()

    /** One program for `GET /v1/apps/{id}`, or null when it does not exist. */
    fun describe(id: String): Map<String, Any?>? = null

    /** The tail of one program's log, bounded by the implementation. */
    fun logs(id: String, limit: Int): Map<String, Any?> =
        mapOf("ok" to false, "id" to id, "code" to "APPS_NOT_AVAILABLE")

    /**
     * One control action. [action] has already been matched against a fixed
     * set, so an implementation must not treat it as free text.
     */
    fun control(id: String, action: String): Map<String, Any?> =
        mapOf("ok" to false, "id" to id, "code" to "APPS_NOT_AVAILABLE")

    /**
     * The stored releases of one program, and which one is current (T-03).
     *
     * Read-only and address-free: versions, sizes and pointers, never a path
     * inside the program's tree.
     */
    fun releases(id: String): Map<String, Any?> =
        mapOf("ok" to false, "id" to id, "code" to "APPS_NOT_AVAILABLE")

    /**
     * The rollback action, separate from [control] on purpose.
     *
     * [control] words are lifecycle words that any implementation may ignore;
     * a rollback replaces the code a program runs, so an implementation that
     * has no release store must answer "not available" rather than fall through
     * to a start or a restart.
     */
    fun rollback(id: String): Map<String, Any?> =
        mapOf("ok" to false, "id" to id, "code" to "APPS_NOT_AVAILABLE")

    /**
     * The last deploy health gate for one program (T-04).
     *
     * Read-only: it reports the verdict the manager already recorded and never
     * runs a gate. `proven` is the gate's answer, not a state guessed from a
     * process being alive — a program that restarted has not re-proven the
     * release it is on.
     */
    fun gate(id: String): Map<String, Any?> =
        mapOf("ok" to false, "id" to id, "code" to "APPS_NOT_AVAILABLE")

    companion object {

        /** Used when the runtime installed no manager (the peripheral role). */
        val DISABLED: AppGatewayPort = object : AppGatewayPort {}
    }
}

/** Where a request would go, or the stable code that says it will not. */
sealed interface AppTarget {

    /** Ready to be dialled on `127.0.0.1:[port]`. */
    data class Running(val port: Int) : AppTarget

    /** Refused before any socket is opened. */
    data class Refused(val status: Int, val code: String) : AppTarget
}

/**
 * The only route from the world to a hosted programme (master plan §C.1, §G.7).
 *
 * A programme binds `127.0.0.1:<allocated>` and nothing else. Everything that
 * reaches it from outside arrives here, on the authenticated data plane, and the
 * rules are the point of the class:
 *
 * - **One loopback socket per request.** No pooling, no keep-alive, no
 *   connection reuse: a proxied call cannot leave a socket open for the next
 *   caller.
 * - **A fixed target.** The port comes from [AppGatewayPort], never from the
 *   request. The path is a path, never an authority, so `//host` and `@host` in
 *   the path cannot redirect the socket.
 * - **Grom's own ports are refused by name.** A registry that pins a programme
 *   to `47001` (which `AppPorts` allows, because an operator may pick any port
 *   above 1024) would otherwise turn the gateway into a control-plane bypass.
 *   [forbiddenPorts] makes that a `502 PROXY_TARGET_REFUSED` instead.
 * - **No credential crosses the bridge.** `Authorization`, `Cookie` and every
 *   `X-Grom-*` header are stripped in both directions. The credential that
 *   authenticated this request belongs to Grom; a hosted programme is not
 *   entitled to it, and a stolen one must not be replayable from the app.
 * - **No upgrade.** `Upgrade` is refused with `501 NOT_SUPPORTED` naming
 *   `websocket` (D46). There is no upgrade path on either plane.
 * - **Bounded.** The body is capped at [maxBodyBytes] before a socket opens, the
 *   upstream response at [maxResponseBytes], and both directions time out.
 *
 * The class opens sockets, so it is not pure; the decision it implements is
 * tested against a real loopback fixture (`GatewayTest`), not a mock.
 */
class AppGateway(
    private val apps: AppGatewayPort,
    private val maxBodyBytes: Int,
    /**
     * Ports Grom itself binds. Defaults to the fixed control and data-plane
     * ports plus the LAN beacon; the host adds its own live ports.
     */
    private val forbiddenPorts: Set<Int> = DEFAULT_GROM_PORTS,
    private val transport: LoopbackTransport = LoopbackTransport()
) {

    /**
     * Proxies one request to [id]`'s` loopback port.
     *
     * @param id a program id that already matched [ID_PATTERN]
     * @param subPath the part after `/v1/apps/{id}/proxy`, always beginning `/`
     */
    fun proxy(id: String, subPath: String, request: HttpRequest): SuperResponse {
        if (!ID_PATTERN.matches(id)) return refusal(404, "APP_NOT_FOUND", "no such program")

        // An upgrade is refused before anything else: it is a request to change
        // the protocol, and this bridge speaks one protocol (D46).
        if (request.header("upgrade") != null) {
            return refusal(501, "NOT_SUPPORTED", "websocket upgrades are not proxied")
        }

        val path = sanitise(subPath)
            ?: return refusal(400, "BAD_PROXY_PATH", "the proxied path is not a path")

        val body = request.body.toByteArray(Charsets.UTF_8)
        if (body.size > maxBodyBytes) {
            return refusal(413, "PAYLOAD_TOO_LARGE", "the request body is over maxBodyBytes")
        }

        val chosen = apps.target(id)
        val port = when (chosen) {
            is AppTarget.Refused -> return refusal(chosen.status, chosen.code, sentence(chosen.code))
            is AppTarget.Running -> chosen.port
        }
        if (port !in 1..65_535 || port in forbiddenPorts) {
            // A program pinned to a port Grom listens on is a configuration
            // error; proxying it would hand the control plane to the app.
            return refusal(502, "PROXY_TARGET_REFUSED", "the program is not on an app port")
        }

        val query = queryOf(request)
        val origin = path + if (query.isEmpty()) "" else "?$query"
        val outcome = transport.exchange(
            port,
            LoopbackTransport.Request(
                method = request.method,
                target = origin,
                headers = forwardedHeaders(request),
                body = body
            )
        )
        return when (outcome) {
            is LoopbackTransport.Outcome.Failure ->
                refusal(502, outcome.code, sentence(outcome.code))
            is LoopbackTransport.Outcome.Reply -> SuperResponse.Raw(
                status = outcome.status,
                contentType = outcome.contentType,
                body = outcome.body,
                headers = outcome.headers
            )
        }
    }

    /** The headers a hosted program may see. The credential is not among them. */
    private fun forwardedHeaders(request: HttpRequest): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>(8)
        for ((rawName, value) in request.headers) {
            val name = rawName.trim()
            val lower = name.lowercase(Locale.ROOT)
            if (lower.isEmpty() || value.isEmpty()) continue
            if (lower in HOP_BY_HOP) continue
            if (lower in CREDENTIAL_HEADERS) continue
            if (lower.startsWith("x-grom-")) continue
            if (lower == "host" || lower == "content-length") continue
            out.add(name to value)
            if (out.size >= MAX_FORWARDED_HEADERS) break
        }
        return out
    }

    /**
     * The proxied path, or null when it is not a path.
     *
     * A path must begin `/` (and not `//`, which is an authority in some
     * parsers) and may not contain a control character, a backslash or a `..`
     * segment. Everything else is forwarded verbatim: the gateway does not
     * rewrite a program's URLs.
     */
    private fun sanitise(subPath: String): String? {
        val raw = subPath.ifEmpty { "/" }
        if (!raw.startsWith("/")) return null
        // `//host/path` reads as an authority to some parsers; a proxied path
        // has no authority, so the ambiguity is refused rather than resolved.
        if (raw.startsWith("//")) return null
        if (raw.length > MAX_PATH) return null
        for (ch in raw) {
            if (ch.code < 0x20 || ch.code == 0x7F) return null
            if (ch == '\\') return null
        }
        for (segment in raw.split('/')) {
            if (segment == ".." || segment == ".") return null
        }
        return raw
    }

    /** The query string exactly as the client sent it, never re-encoded. */
    private fun queryOf(request: HttpRequest): String {
        if (request.query.isEmpty()) return ""
        return request.query.entries.joinToString("&") { (name, value) ->
            if (value.isEmpty()) encode(name) else "${encode(name)}=${encode(value)}"
        }
    }

    private fun encode(value: String): String {
        val out = StringBuilder(value.length)
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val ch = byte.toInt() and 0xFF
            if (ch in 0x30..0x39 || ch in 0x41..0x5A || ch in 0x61..0x7A ||
                ch == '-'.code || ch == '_'.code || ch == '.'.code || ch == '~'.code
            ) {
                out.append(ch.toChar())
            } else {
                out.append('%').append(HEX[ch shr 4]).append(HEX[ch and 0x0F])
            }
        }
        return out.toString()
    }

    // -------------------------------------------------------------------- errors

    private fun refusal(status: Int, code: String, message: String): SuperResponse =
        SuperResponse.Json(
            status,
            app.grom.server.http.Json.encode(
                mapOf(
                    "ok" to false,
                    "error" to mapOf("code" to code, "message" to message)
                )
            )
        )

    private fun sentence(code: String): String = when (code) {
        "APP_NOT_RUNNING" -> "the program is not running"
        "APP_NOT_FOUND" -> "no such program"
        "APPS_NOT_AVAILABLE" -> "this server hosts no programs"
        "APP_TIMEOUT" -> "the program did not answer in time"
        "APP_UNREACHABLE" -> "the program is not accepting connections"
        "APP_BAD_RESPONSE" -> "the program did not answer with HTTP"
        "APP_RESPONSE_TOO_LARGE" -> "the program sent too much"
        else -> "the program cannot be reached"
    }

    companion object {

        /** Same grammar as `AppSpec.ID_PATTERN`, so an id is a name and never a path. */
        val ID_PATTERN: Regex = Regex("^[a-z][a-z0-9-]{2,47}$")

        /**
         * The ports Grom binds by itself: the control plane, the data plane and
         * the LAN beacon. `AppPorts` lets an operator pin a program anywhere
         * above 1024, so this set is the guard that keeps the proxy on the
         * program side of the bridge.
         */
        val DEFAULT_GROM_PORTS: Set<Int> = setOf(47_001, 47_002, 47_110)

        const val MAX_PATH: Int = 2_048
        const val MAX_FORWARDED_HEADERS: Int = 32

        /** Not forwarded either way (S5-R010 keeps connections single-response). */
        private val HOP_BY_HOP: Set<String> = setOf(
            "connection",
            "transfer-encoding",
            "upgrade",
            "keep-alive",
            "proxy-connection",
            "proxy-authenticate",
            "proxy-authorization",
            "te",
            "trailer"
        )

        /** Grom's credential, which a hosted program is not entitled to see. */
        private val CREDENTIAL_HEADERS: Set<String> = setOf(
            "authorization",
            "cookie"
        )

        private val HEX = "0123456789ABCDEF".toCharArray()
    }
}

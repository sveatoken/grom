// SPDX-License-Identifier: Apache-2.0
package app.grom.server.http

import app.grom.server.core.Token

/**
 * A response ready to be written to the socket.
 *
 * [bodyBytes] and [contentType] exist for the one route whose body did not come
 * from this process: the operator-only proxy to a hosted program (T-16). They
 * default to null, and a null means "the body is UTF-8 JSON", so every existing
 * caller is unchanged.
 */
data class HttpResponse(
    val status: Int,
    val body: String,
    val headers: Map<String, String> = emptyMap(),
    val bodyBytes: ByteArray? = null,
    val contentType: String? = null
)

/** A handler failure that maps onto a stable error code (S2-R030). */
class ApiException(
    val status: Int,
    val code: String,
    message: String
) : RuntimeException(message)

/**
 * Everything the router needs from the running server. Implemented by
 * `ServerRuntime`; the interface is pure so the router is JVM-testable (D30).
 */
interface GromApi {
    fun apiVersion(): Int
    fun authorize(candidate: String?): Boolean
    fun health(): Map<String, Any?>
    fun status(): Map<String, Any?>
    fun auditTail(limit: Int): Map<String, Any?>
    fun auditVerify(): Map<String, Any?>
    fun rotateToken(): String
    fun startAgent(): Map<String, Any?>
    fun stopAgent(): Map<String, Any?>
    fun restartAgent(): Map<String, Any?>
    fun resetAgent(): Map<String, Any?>

    /**
     * Executes a whitelisted op on the agent. The agent's own status and body
     * are returned unchanged: the server must never manufacture an `ok` that
     * the agent did not produce (S2-R025).
     */
    fun exec(op: String, argsJson: String?): HttpResponse

    /**
     * Hosted programs (D126): what is installed and what it is doing.
     *
     * Defaulted so a control plane without a manager answers "none" instead of
     * failing: an older server and a server with no programs must look the same
     * to a client.
     */
    fun appsStatus(): Map<String, Any?> = mapOf(
        "count" to 0,
        "apps" to emptyList<Map<String, Any?>>(),
        "available" to false
    )

    /** One exact control action on one hosted program. */
    fun appAction(id: String, action: String): Map<String, Any?> =
        mapOf("ok" to false, "id" to id, "code" to "APPS_NOT_AVAILABLE")

    /** The tail of one program's own log. */
    fun appLogs(id: String, limit: Int): Map<String, Any?> =
        mapOf("ok" to false, "id" to id, "code" to "APPS_NOT_AVAILABLE")

    /** Installs or replaces a program definition. */
    fun appInstall(body: String): Map<String, Any?> =
        mapOf("ok" to false, "code" to "APPS_NOT_AVAILABLE")

    /** Copies one program's data into a new archive (D129). */
    fun appBackup(body: String): Map<String, Any?> =
        mapOf("ok" to false, "code" to "APPS_NOT_AVAILABLE")

    /** The archives that exist for one program. */
    fun appBackups(id: String): Map<String, Any?> =
        mapOf("ok" to false, "id" to id, "code" to "APPS_NOT_AVAILABLE")

    /** Restores one archive over a program's state. */
    fun appRestore(body: String): Map<String, Any?> =
        mapOf("ok" to false, "code" to "APPS_NOT_AVAILABLE")

    /**
     * The stored releases of one program (T-03).
     *
     * Defaulted like the rest of the app surface: a control plane without a
     * manager answers "not available" instead of inventing a version list.
     */
    fun appReleases(id: String): Map<String, Any?> =
        mapOf("ok" to false, "id" to id, "code" to "APPS_NOT_AVAILABLE")

    /** Records the installed code as a release (T-03). */
    fun appCreateRelease(body: String): Map<String, Any?> =
        mapOf("ok" to false, "code" to "APPS_NOT_AVAILABLE")

    /** Rolls one program back to its previous release (T-03). */
    fun appRollback(body: String): Map<String, Any?> =
        mapOf("ok" to false, "code" to "APPS_NOT_AVAILABLE")

    /**
     * Runs the deploy health gate for one running program (T-04).
     *
     * Operator-only because it is an action, not a reading: it holds the
     * program's health endpoint open for up to the grace window and records the
     * verdict that a measured release depends on.
     */
    fun appGate(body: String): Map<String, Any?> =
        mapOf("ok" to false, "code" to "APPS_NOT_AVAILABLE")

    /**
     * Runs the deploy transaction for one staged candidate (T-11).
     *
     * Operator-only, and defaulted like the rest of the app surface: a control
     * plane with no manager answers "not available" instead of pretending a
     * deploy happened. A deploy stops and starts the program and can spend two
     * grace windows measuring it, so it is an action, never a route a caller
     * reaches by accident.
     */
    fun appDeploy(body: String): Map<String, Any?> =
        mapOf("ok" to false, "code" to "APPS_NOT_AVAILABLE")

    /**
     * Stages a deploy candidate from a ZIP archive (T-12).
     *
     * A source, not a deploy: it produces `releases/<version>.staging/` and
     * touches no program, no pointer and no port. Operator-only for the same
     * reason a deploy is — the archive becomes code the launcher may later run,
     * and no paired-device scope should mean that.
     */
    fun appStage(body: String): Map<String, Any?> =
        mapOf("ok" to false, "code" to "APPS_NOT_AVAILABLE")

    /**
     * Stages a deploy candidate fetched over HTTPS from an operator URL (T-13).
     *
     * A source like [appStage], and operator-only for the same reason: it
     * produces `releases/<version>.staging/`, which becomes code a deploy may
     * run. The operator names the URL; the server opens exactly that URL, with
     * no redirect and no plain-`http` fallback.
     */
    fun appStageUrl(body: String): Map<String, Any?> =
        mapOf("ok" to false, "code" to "APPS_NOT_AVAILABLE")

    /**
     * The operator-only proxy to one hosted program (T-16).
     *
     * This plane is loopback and bearer-authenticated, so "operator only" is not
     * an extra grant here: reaching this method at all already required the
     * token. It exists so an operator can debug a program from the phone without
     * publishing it, and it goes through the same `AppGateway` as the data
     * plane, so both bridges refuse the same things.
     */
    fun appProxy(id: String, subPath: String, request: HttpRequest): HttpResponse =
        HttpResponse(
            503,
            Json.encode(
                mapOf(
                    "ok" to false,
                    "error" to mapOf(
                        "code" to "APPS_NOT_AVAILABLE",
                        "message" to "this server hosts no programs"
                    )
                )
            )
        )
}

/**
 * Routing, authentication and the error envelope (S2-R010…S2-R032).
 *
 * Order matters: health is answered first (the only unauthenticated endpoint);
 * authentication is then checked before any path lookup, so an unauthenticated
 * caller cannot enumerate routes (S2-R013).
 */
class Router(
    private val api: GromApi,
    private val limiter: FailureLimiter = FailureLimiter()
) {

    fun handle(request: HttpRequest): HttpResponse {
        val path = request.path.trimEnd('/').ifEmpty { "/" }

        if (path == HEALTH) {
            return if (request.method == "GET") {
                ok(api.health())
            } else {
                methodNotAllowed(request.method, "GET")
            }
        }

        if (limiter.isBlocked()) {
            return error(429, "TOO_MANY_REQUESTS", "too many failed authentication attempts")
        }

        val credential = Token.fromHeaders(
            request.header("authorization"),
            request.header("x-grom-token")
        )
        if (credential == null || !api.authorize(credential)) {
            limiter.noteFailure()
            return error(401, "UNAUTHORIZED", "a valid bearer token is required")
        }
        limiter.noteSuccess()

        // The operator-only gateway to a hosted program (T-16). It is a prefix,
        // not an exact path, because the program owns everything after
        // `/proxy`. A bearer token was required to get this far.
        val proxied = proxyTargetFor(path)
        if (proxied != null) {
            return api.appProxy(proxied.first, proxied.second, request)
        }

        val allowed = ROUTES[path]
            ?: return error(404, "NOT_FOUND", "no such endpoint")
        if (request.method !in allowed.methods) {
            return methodNotAllowed(request.method, *allowed.methods.toTypedArray())
        }
        if (request.method == "POST" && request.body.isNotEmpty()) {
            val contentType = request.header("content-type")
            if (contentType != null && !contentType.lowercase().startsWith("application/json")) {
                return error(415, "UNSUPPORTED_MEDIA_TYPE", "request body must be application/json")
            }
        }

        return try {
            dispatch(allowed, request)
        } catch (failure: ApiException) {
            error(failure.status, failure.code, failure.message ?: "")
        }
    }

    /**
     * `/grom/v1/apps/{id}/proxy[/...]` → `(id, subPath)`, or null for anything
     * else. `/grom/v1/apps/action` is a different route and is not a proxy.
     */
    private fun proxyTargetFor(path: String): Pair<String, String>? {
        if (!path.startsWith(APP_PROXY_PREFIX)) return null
        val rest = path.removePrefix(APP_PROXY_PREFIX)
        val slash = rest.indexOf('/')
        if (slash <= 0) return null
        val id = rest.substring(0, slash)
        val tail = rest.substring(slash)
        if (tail != PROXY_MARKER && !tail.startsWith("$PROXY_MARKER/")) return null
        val subPath = tail.removePrefix(PROXY_MARKER)
        return id to subPath.ifEmpty { "/" }
    }

    private fun dispatch(route: Route, request: HttpRequest): HttpResponse = when (route.action) {
        Action.STATUS -> ok(api.status())
        Action.AUDIT -> ok(api.auditTail(limitOf(request)))
        Action.AUDIT_VERIFY -> ok(api.auditVerify())
        Action.TOKEN_ROTATE -> ok(mapOf("token" to api.rotateToken()))
        Action.AGENT_START -> ok(api.startAgent())
        Action.AGENT_STOP -> ok(api.stopAgent())
        Action.AGENT_RESTART -> ok(api.restartAgent())
        Action.AGENT_RESET -> ok(api.resetAgent())
        Action.APPS_STATUS -> ok(api.appsStatus())
        Action.APP_ACTION -> ok(
            api.appAction(
                requireField(request.body, "id"),
                requireField(request.body, "action")
            )
        )
        Action.APP_LOGS -> ok(api.appLogs(requireQuery(request, "id"), limitOf(request)))
        Action.APP_INSTALL -> ok(api.appInstall(request.body))
        Action.APP_BACKUP -> ok(api.appBackup(request.body))
        Action.APP_BACKUPS -> ok(api.appBackups(requireQuery(request, "id")))
        Action.APP_RESTORE -> ok(api.appRestore(request.body))
        Action.APP_RELEASES -> ok(api.appReleases(requireQuery(request, "id")))
        Action.APP_RELEASE -> ok(api.appCreateRelease(request.body))
        Action.APP_ROLLBACK -> ok(api.appRollback(request.body))
        Action.APP_GATE -> ok(api.appGate(request.body))
        Action.APP_DEPLOY -> ok(api.appDeploy(request.body))
        Action.APP_STAGE -> ok(api.appStage(request.body))
        Action.APP_STAGE_URL -> ok(api.appStageUrl(request.body))
        Action.AGENT_EXEC -> {
            val response = api.exec(requireOp(request.body), request.body)
            response.copy(
                headers = MAP_LIMITS +
                    ("Content-Type" to "application/json; charset=utf-8") +
                    response.headers
            )
        }
    }

    private fun limitOf(request: HttpRequest): Int {
        val raw = request.query["limit"] ?: return 20
        val value = raw.toIntOrNull()
            ?: throw ApiException(400, "BAD_REQUEST", "limit must be an integer")
        return value.coerceIn(1, 200)
    }

    private fun requireField(body: String, name: String): String {
        if (body.isBlank()) throw ApiException(400, "BAD_REQUEST", "body is required")
        return JsonField.string(body, name)
            ?: throw ApiException(400, "BAD_REQUEST", "missing field: $name")
    }

    private fun requireQuery(request: HttpRequest, name: String): String =
        request.query[name] ?: throw ApiException(400, "BAD_REQUEST", "missing query: $name")

    private fun requireOp(body: String): String {
        if (body.isBlank()) throw ApiException(400, "BAD_REQUEST", "body is required")
        val op = JsonField.string(body, "op")
            ?: throw ApiException(400, "BAD_REQUEST", "missing field: op")
        return op
    }

    private fun ok(payload: Map<String, Any?>): HttpResponse =
        HttpResponse(200, Json.encode(payload), MAP_LIMITS)

    private fun error(status: Int, code: String, message: String): HttpResponse =
        HttpResponse(
            status,
            Json.encode(mapOf("error" to mapOf("code" to code, "message" to message))),
            MAP_LIMITS
        )

    private fun methodNotAllowed(method: String, vararg allowed: String): HttpResponse =
        HttpResponse(
            405,
            Json.encode(
                mapOf(
                    "error" to mapOf(
                        "code" to "METHOD_NOT_ALLOWED",
                        "message" to "$method is not allowed here"
                    )
                )
            ),
            MAP_LIMITS + ("Allow" to allowed.joinToString(", "))
        )

    private enum class Action {
        STATUS,
        AUDIT,
        AUDIT_VERIFY,
        TOKEN_ROTATE,
        AGENT_START,
        AGENT_STOP,
        AGENT_RESTART,
        AGENT_RESET,
        AGENT_EXEC,
        APPS_STATUS,
        APP_ACTION,
        APP_LOGS,
        APP_INSTALL,
        APP_BACKUP,
        APP_BACKUPS,
        APP_RESTORE,
        APP_RELEASES,
        APP_RELEASE,
        APP_ROLLBACK,
        APP_GATE,
        APP_DEPLOY,
        APP_STAGE,
        APP_STAGE_URL
    }

    private class Route(val action: Action, val methods: Set<String>)

    companion object {
        const val HEALTH = "/grom/v1/health"

        /** `/grom/v1/apps/{id}/proxy/...` — the operator's bridge (T-16). */
        private const val APP_PROXY_PREFIX = "/grom/v1/apps/"
        private const val PROXY_MARKER = "/proxy"

        private val MAP_LIMITS = mapOf("X-Grom-Api" to "1")

        private val ROUTES: Map<String, Route> = mapOf(
            "/grom/v1/status" to Route(Action.STATUS, setOf("GET")),
            "/grom/v1/audit" to Route(Action.AUDIT, setOf("GET")),
            "/grom/v1/audit/verify" to Route(Action.AUDIT_VERIFY, setOf("GET")),
            "/grom/v1/token/rotate" to Route(Action.TOKEN_ROTATE, setOf("POST")),
            "/grom/v1/agent/start" to Route(Action.AGENT_START, setOf("POST")),
            "/grom/v1/agent/stop" to Route(Action.AGENT_STOP, setOf("POST")),
            "/grom/v1/agent/restart" to Route(Action.AGENT_RESTART, setOf("POST")),
            "/grom/v1/agent/reset" to Route(Action.AGENT_RESET, setOf("POST")),
            "/grom/v1/agent/exec" to Route(Action.AGENT_EXEC, setOf("POST")),
            "/grom/v1/apps" to Route(Action.APPS_STATUS, setOf("GET")),
            "/grom/v1/apps/action" to Route(Action.APP_ACTION, setOf("POST")),
            "/grom/v1/apps/logs" to Route(Action.APP_LOGS, setOf("GET")),
            "/grom/v1/apps/install" to Route(Action.APP_INSTALL, setOf("POST")),
            "/grom/v1/apps/backup" to Route(Action.APP_BACKUP, setOf("POST")),
            "/grom/v1/apps/backups" to Route(Action.APP_BACKUPS, setOf("GET")),
            "/grom/v1/apps/restore" to Route(Action.APP_RESTORE, setOf("POST")),
            "/grom/v1/apps/releases" to Route(Action.APP_RELEASES, setOf("GET")),
            "/grom/v1/apps/release" to Route(Action.APP_RELEASE, setOf("POST")),
            "/grom/v1/apps/rollback" to Route(Action.APP_ROLLBACK, setOf("POST")),
            "/grom/v1/apps/gate" to Route(Action.APP_GATE, setOf("POST")),
            "/grom/v1/apps/deploy" to Route(Action.APP_DEPLOY, setOf("POST")),
            "/grom/v1/apps/stage" to Route(Action.APP_STAGE, setOf("POST")),
            "/grom/v1/apps/stage-url" to Route(Action.APP_STAGE_URL, setOf("POST"))
        )
    }
}

/** The smallest useful reader: extract a top-level string field from a JSON object. */
object JsonField {

    fun string(body: String, name: String): String? {
        val pattern = Regex("\"${Regex.escape(name)}\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")
        val match = pattern.find(body) ?: return null
        return unescape(match.groupValues[1])
    }

    private fun unescape(value: String): String {
        val sb = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\\' && i + 1 < value.length) {
                when (val next = value[i + 1]) {
                    '"' -> { sb.append('"'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    '/' -> { sb.append('/'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'b' -> { sb.append('\b'); i += 2 }
                    'f' -> { sb.append('\u000C'); i += 2 }
                    'u' -> {
                        if (i + 5 < value.length) {
                            val code = value.substring(i + 2, i + 6).toIntOrNull(16)
                            if (code != null) {
                                sb.append(code.toChar())
                                i += 6
                            } else {
                                sb.append(next); i += 2
                            }
                        } else {
                            sb.append(next); i += 2
                        }
                    }
                    else -> { sb.append(next); i += 2 }
                }
            } else {
                sb.append(ch)
                i += 1
            }
        }
        return sb.toString()
    }
}

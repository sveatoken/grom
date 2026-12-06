// SPDX-License-Identifier: Apache-2.0
package app.grom.server.http

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RouterTest {

    private class FakeApi : GromApi {
        var authorized = true
        var lastLimit = -1
        var rotateCalls = 0
        var execStatus = 200
        var execBody = ""
        var lastArgs: String? = null

        override fun apiVersion(): Int = 1
        override fun authorize(candidate: String?): Boolean = authorized && candidate != null
        override fun health(): Map<String, Any?> = mapOf("api" to 1, "state" to "READY")
        override fun status(): Map<String, Any?> = mapOf("state" to "READY", "port" to 47001)
        override fun auditTail(limit: Int): Map<String, Any?> {
            lastLimit = limit
            return mapOf("entries" to emptyList<Any?>())
        }

        override fun auditVerify(): Map<String, Any?> = mapOf("ok" to true)
        override fun rotateToken(): String {
            rotateCalls += 1
            return "rotated-token"
        }

        override fun startAgent(): Map<String, Any?> = mapOf("state" to "STARTING")
        override fun stopAgent(): Map<String, Any?> = mapOf("state" to "STOPPED")
        override fun restartAgent(): Map<String, Any?> = mapOf("state" to "STARTING")
        override fun resetAgent(): Map<String, Any?> = mapOf("state" to "STOPPED")
        override fun exec(op: String, argsJson: String?): HttpResponse {
            lastArgs = argsJson
            val body = execBody.ifEmpty { "{\"op\":\"$op\",\"ok\":true}" }
            return HttpResponse(execStatus, body)
        }
    }

    private fun request(
        method: String,
        path: String,
        token: String? = null,
        body: String = "",
        query: Map<String, String> = emptyMap(),
        contentType: String? = "application/json"
    ): HttpRequest {
        val headers = LinkedHashMap<String, String>()
        if (token != null) headers["authorization"] = "Bearer $token"
        if (contentType != null) headers["content-type"] = contentType
        return HttpRequest(method, path, query, headers, "HTTP/1.1", body)
    }

    private fun router(api: FakeApi = FakeApi()): Router = Router(api)

    @Test
    fun `health is unauthenticated and carries the api header`() {
        val response = router().handle(request("GET", "/grom/v1/health"))
        assertEquals(200, response.status)
        assertTrue(response.body.contains("READY"))
        assertEquals("1", response.headers["X-Grom-Api"])
    }

    @Test
    fun `health with a wrong method is 405`() {
        val response = router().handle(request("POST", "/grom/v1/health"))
        assertEquals(405, response.status)
        assertEquals("GET", response.headers["Allow"])
    }

    @Test
    fun `status without a token is 401`() {
        val response = router().handle(request("GET", "/grom/v1/status"))
        assertEquals(401, response.status)
        assertTrue(response.body.contains("UNAUTHORIZED"))
    }

    @Test
    fun `status with a rejected token is 401`() {
        val api = FakeApi().apply { authorized = false }
        val response = router(api).handle(request("GET", "/grom/v1/status", token = "nope"))
        assertEquals(401, response.status)
    }

    @Test
    fun `status with a valid token is 200`() {
        val response = router().handle(request("GET", "/grom/v1/status", token = "good"))
        assertEquals(200, response.status)
        assertTrue(response.body.contains("47001"))
    }

    @Test
    fun `unauthenticated callers cannot enumerate paths`() {
        val api = FakeApi().apply { authorized = false }
        val known = router(api).handle(request("GET", "/grom/v1/status"))
        val unknown = router(api).handle(request("GET", "/grom/v1/nope"))
        assertEquals(known.status, unknown.status)
        assertEquals(known.body, unknown.body)
    }

    @Test
    fun `unknown path is 404 once authenticated`() {
        val response = router().handle(request("GET", "/grom/v1/nope", token = "good"))
        assertEquals(404, response.status)
        assertTrue(response.body.contains("NOT_FOUND"))
    }

    @Test
    fun `wrong method is 405 with Allow`() {
        val response = router().handle(request("GET", "/grom/v1/agent/start", token = "good"))
        assertEquals(405, response.status)
        assertEquals("POST", response.headers["Allow"])
    }

    @Test
    fun `exec without op is 400`() {
        val response = router().handle(
            request("POST", "/grom/v1/agent/exec", token = "good", body = "{}")
        )
        assertEquals(400, response.status)
    }

    @Test
    fun `exec with op is dispatched`() {
        val api = FakeApi()
        val response = router(api).handle(
            request("POST", "/grom/v1/agent/exec", token = "good", body = "{\"op\":\"ping\"}")
        )
        assertEquals(200, response.status)
        assertTrue(response.body.contains("ping"))
        assertEquals("{\"op\":\"ping\"}", api.lastArgs)
    }

    @Test
    fun `exec passes the agent status through instead of faking success`() {
        val api = FakeApi().apply {
            execStatus = 503
            execBody = "{\"ok\":false,\"code\":\"STORAGE_UNAVAILABLE\"}"
        }
        val response = router(api).handle(
            request("POST", "/grom/v1/agent/exec", token = "good", body = "{\"op\":\"kv.get\"}")
        )
        assertEquals(503, response.status)
        assertTrue(response.body.contains("STORAGE_UNAVAILABLE"))
    }

    @Test
    fun `exec response carries the api header`() {
        val response = router().handle(
            request("POST", "/grom/v1/agent/exec", token = "good", body = "{\"op\":\"ping\"}")
        )
        assertEquals("1", response.headers["X-Grom-Api"])
        assertTrue(response.headers["Content-Type"]!!.startsWith("application/json"))
    }

    @Test
    fun `audit limit is clamped to 1 through 200`() {
        val api = FakeApi()
        val subject = router(api)
        subject.handle(request("GET", "/grom/v1/audit", token = "good", query = mapOf("limit" to "1000")))
        assertEquals(200, api.lastLimit)
        subject.handle(request("GET", "/grom/v1/audit", token = "good", query = mapOf("limit" to "0")))
        assertEquals(1, api.lastLimit)
        subject.handle(request("GET", "/grom/v1/audit", token = "good", query = mapOf("limit" to "5")))
        assertEquals(5, api.lastLimit)
    }

    @Test
    fun `a non numeric limit is 400`() {
        val response = router().handle(
            request("GET", "/grom/v1/audit", token = "good", query = mapOf("limit" to "many"))
        )
        assertEquals(400, response.status)
    }

    @Test
    fun `non json body is 415`() {
        val response = router().handle(
            request(
                "POST", "/grom/v1/agent/start", token = "good",
                body = "op=ping", contentType = "application/x-www-form-urlencoded"
            )
        )
        assertEquals(415, response.status)
    }

    @Test
    fun `token rotation returns the new token once`() {
        val api = FakeApi()
        val response = router(api).handle(request("POST", "/grom/v1/token/rotate", token = "good"))
        assertEquals(200, response.status)
        assertTrue(response.body.contains("rotated-token"))
        assertEquals(1, api.rotateCalls)
    }

    @Test
    fun `repeated failures trigger 429`() {
        val api = FakeApi().apply { authorized = false }
        val subject = router(api)
        repeat(20) {
            assertEquals(401, subject.handle(request("GET", "/grom/v1/status", token = "bad")).status)
        }
        assertEquals(429, subject.handle(request("GET", "/grom/v1/status", token = "bad")).status)
    }

    @Test
    fun `a success clears the failure counter`() {
        val api = FakeApi().apply { authorized = false }
        val subject = router(api)
        repeat(19) { subject.handle(request("GET", "/grom/v1/status", token = "bad")) }
        api.authorized = true
        assertEquals(200, subject.handle(request("GET", "/grom/v1/status", token = "good")).status)
        api.authorized = false
        assertEquals(401, subject.handle(request("GET", "/grom/v1/status", token = "bad")).status)
    }

    @Test
    fun `trailing slash is tolerated`() {
        val response = router().handle(request("GET", "/grom/v1/status/", token = "good"))
        assertEquals(200, response.status)
    }

    @Test
    fun `error envelope has a stable code`() {
        val response = router().handle(request("GET", "/grom/v1/status"))
        assertTrue(response.body.contains("\"code\":\"UNAUTHORIZED\""))
        assertFalse(response.body.contains("Exception"))
    }
}

/**
 * The hosted-program routes (D126, D129).
 *
 * They are ordinary authenticated routes: they need the same bearer token as
 * every other control-plane path, a missing field is a `400` with a code rather
 * than a guessed default, and an unknown action never becomes one.
 */
class AppsRoutesTest {

    private class Api : GromApi {
        var lastAction: Pair<String, String>? = null
        var lastLogLimit: Int = -1
        var lastBackupId: String? = null
        var lastRestore: String? = null

        override fun apiVersion(): Int = 13
        override fun authorize(candidate: String?): Boolean = candidate == "good"
        override fun health(): Map<String, Any?> = mapOf("api" to 13)
        override fun status(): Map<String, Any?> = mapOf("state" to "READY")
        override fun auditTail(limit: Int): Map<String, Any?> = mapOf("entries" to emptyList<Any?>())
        override fun auditVerify(): Map<String, Any?> = mapOf("ok" to true)
        override fun rotateToken(): String = "t"
        override fun startAgent(): Map<String, Any?> = mapOf("state" to "STARTING")
        override fun stopAgent(): Map<String, Any?> = mapOf("state" to "STOPPED")
        override fun restartAgent(): Map<String, Any?> = mapOf("state" to "STARTING")
        override fun resetAgent(): Map<String, Any?> = mapOf("state" to "STOPPED")
        override fun exec(op: String, argsJson: String?): HttpResponse = HttpResponse(200, "{}")

        override fun appsStatus(): Map<String, Any?> = mapOf("count" to 1, "apps" to emptyList<Any?>())
        override fun appAction(id: String, action: String): Map<String, Any?> {
            lastAction = id to action
            return mapOf("ok" to true, "id" to id, "state" to action)
        }
        override fun appLogs(id: String, limit: Int): Map<String, Any?> {
            lastLogLimit = limit
            return mapOf("id" to id, "lines" to emptyList<Any?>())
        }
        override fun appInstall(body: String): Map<String, Any?> = mapOf("ok" to true, "id" to "x")
        override fun appBackup(body: String): Map<String, Any?> = mapOf("ok" to true, "name" to "1")
        override fun appBackups(id: String): Map<String, Any?> {
            lastBackupId = id
            return mapOf("ok" to true, "archives" to emptyList<Any?>())
        }
        override fun appRestore(body: String): Map<String, Any?> {
            lastRestore = body
            return mapOf("ok" to true)
        }
        var lastReleaseId: String? = null
        var lastReleaseBody: String? = null
        var lastRollbackBody: String? = null
        override fun appReleases(id: String): Map<String, Any?> {
            lastReleaseId = id
            return mapOf("ok" to true, "id" to id, "current" to "1.0.0", "releases" to emptyList<Any?>())
        }
        override fun appCreateRelease(body: String): Map<String, Any?> {
            lastReleaseBody = body
            return mapOf("ok" to true, "version" to "1.1.0")
        }
        override fun appRollback(body: String): Map<String, Any?> {
            lastRollbackBody = body
            return mapOf("ok" to true, "current" to "1.0.0")
        }
        var lastGateBody: String? = null
        override fun appGate(body: String): Map<String, Any?> {
            lastGateBody = body
            return mapOf("ok" to true, "id" to "wallet-api", "code" to "GATE_PASSED")
        }
        var lastDeployBody: String? = null
        override fun appDeploy(body: String): Map<String, Any?> {
            lastDeployBody = body
            return mapOf("ok" to true, "id" to "wallet-api", "deployed" to true)
        }
        var lastStageBody: String? = null
        override fun appStage(body: String): Map<String, Any?> {
            lastStageBody = body
            return mapOf("ok" to true, "id" to "wallet-api", "version" to "1.1.0")
        }
        var lastStageUrlBody: String? = null
        override fun appStageUrl(body: String): Map<String, Any?> {
            lastStageUrlBody = body
            return mapOf("ok" to true, "id" to "wallet-api", "version" to "1.1.0")
        }
    }

    private fun request(
        method: String,
        path: String,
        token: String? = "good",
        body: String = "",
        query: Map<String, String> = emptyMap()
    ): HttpRequest {
        val headers = LinkedHashMap<String, String>()
        if (token != null) headers["authorization"] = "Bearer $token"
        headers["content-type"] = "application/json"
        return HttpRequest(method, path, query, headers, "HTTP/1.1", body)
    }

    @Test
    fun `the program list needs the same token as every other route`() {
        val router = Router(Api())
        assertEquals(401, router.handle(request("GET", "/grom/v1/apps", token = null)).status)
        val ok = router.handle(request("GET", "/grom/v1/apps"))
        assertEquals(200, ok.status)
        assertTrue(ok.body.contains("\"count\":1"))
    }

    @Test
    fun `an action carries the exact word that was sent`() {
        val api = Api()
        val response = Router(api).handle(
            request("POST", "/grom/v1/apps/action", body = "{\"id\":\"wallet-api\",\"action\":\"restart\"}")
        )
        assertEquals(200, response.status)
        assertEquals("wallet-api" to "restart", api.lastAction)
    }

    @Test
    fun `an action without a field is a code, not a default`() {
        val router = Router(Api())
        val noAction = router.handle(
            request("POST", "/grom/v1/apps/action", body = "{\"id\":\"wallet-api\"}")
        )
        assertEquals(400, noAction.status)
        assertTrue(noAction.body.contains("BAD_REQUEST"))
        val noId = router.handle(
            request("POST", "/grom/v1/apps/action", body = "{\"action\":\"stop\"}")
        )
        assertEquals(400, noId.status)
    }

    @Test
    fun `logs require an id and clamp the limit`() {
        val api = Api()
        val router = Router(api)
        assertEquals(400, router.handle(request("GET", "/grom/v1/apps/logs")).status)
        router.handle(
            request(
                "GET",
                "/grom/v1/apps/logs",
                query = mapOf("id" to "wallet-api", "limit" to "9999")
            )
        )
        assertEquals(200, api.lastLogLimit)
    }

    @Test
    fun `backups and restore reach the api`() {
        val api = Api()
        val router = Router(api)
        router.handle(
            request("GET", "/grom/v1/apps/backups", query = mapOf("id" to "wallet-api"))
        )
        assertEquals("wallet-api", api.lastBackupId)

        router.handle(
            request(
                "POST",
                "/grom/v1/apps/restore",
                body = "{\"id\":\"wallet-api\",\"name\":\"1700000000000\",\"replace\":true}"
            )
        )
        assertTrue(api.lastRestore!!.contains("replace"))
    }

    @Test
    fun `a read-only route rejects the wrong method`() {
        val response = Router(Api()).handle(request("POST", "/grom/v1/apps"))
        assertEquals(405, response.status)
    }

    @Test
    fun `releases are read by id and reach the api`() {
        val api = Api()
        val router = Router(api)
        assertEquals(401, router.handle(request("GET", "/grom/v1/apps/releases", token = null)).status)
        val response = router.handle(
            request("GET", "/grom/v1/apps/releases", query = mapOf("id" to "wallet-api"))
        )
        assertEquals(200, response.status)
        assertEquals("wallet-api", api.lastReleaseId)
        assertTrue(response.body.contains("1.0.0"))
    }

    @Test
    fun `a release is recorded and a rollback requested through the control plane`() {
        val api = Api()
        val router = Router(api)
        val recorded = router.handle(
            request("POST", "/grom/v1/apps/release", body = "{\"id\":\"wallet-api\",\"version\":\"1.1.0\"}")
        )
        assertEquals(200, recorded.status)
        assertTrue(api.lastReleaseBody!!.contains("1.1.0"))

        val rolledBack = router.handle(
            request("POST", "/grom/v1/apps/rollback", body = "{\"id\":\"wallet-api\"}")
        )
        assertEquals(200, rolledBack.status)
        assertTrue(api.lastRollbackBody!!.contains("wallet-api"))
    }

    @Test
    fun `a release without an id is a code, not a default`() {
        val response = Router(Api()).handle(request("GET", "/grom/v1/apps/releases"))
        assertEquals(400, response.status)
        assertTrue(response.body.contains("BAD_REQUEST"))
    }

    @Test
    fun `the deploy gate is an operator action behind the same token`() {
        val api = Api()
        val router = Router(api)
        assertEquals(
            401,
            router.handle(request("POST", "/grom/v1/apps/gate", token = null, body = "{\"id\":\"wallet-api\"}")).status
        )
        val response = router.handle(
            request("POST", "/grom/v1/apps/gate", body = "{\"id\":\"wallet-api\"}")
        )
        assertEquals(200, response.status)
        assertTrue(api.lastGateBody!!.contains("wallet-api"))
        // The gate is an action, never a GET.
        assertEquals(405, router.handle(request("GET", "/grom/v1/apps/gate")).status)
    }

    @Test
    fun `a deploy is an operator action, never a GET`() {
        val api = Api()
        val router = Router(api)
        assertEquals(
            401,
            router.handle(
                request("POST", "/grom/v1/apps/deploy", token = null, body = "{\"id\":\"wallet-api\",\"version\":\"1.1.0\"}")
            ).status
        )
        val response = router.handle(
            request("POST", "/grom/v1/apps/deploy", body = "{\"id\":\"wallet-api\",\"version\":\"1.1.0\"}")
        )
        assertEquals(200, response.status)
        assertTrue(api.lastDeployBody!!.contains("1.1.0"))
        assertEquals(405, router.handle(request("GET", "/grom/v1/apps/deploy")).status)
    }

    @Test
    fun `a stage carries the archive name and is never a GET`() {
        val api = Api()
        val router = Router(api)
        assertEquals(
            401,
            router.handle(
                request("POST", "/grom/v1/apps/stage", token = null, body = "{\"id\":\"wallet-api\"}")
            ).status
        )
        val response = router.handle(
            request(
                "POST",
                "/grom/v1/apps/stage",
                body = "{\"id\":\"wallet-api\",\"version\":\"1.1.0\",\"zip\":\"wallet.zip\"}"
            )
        )
        assertEquals(200, response.status)
        assertTrue(api.lastStageBody!!.contains("wallet.zip"))
        assertEquals(405, router.handle(request("GET", "/grom/v1/apps/stage")).status)
    }

    @Test
    fun `a url stage carries the address and is never a GET`() {
        val api = Api()
        val router = Router(api)
        assertEquals(
            401,
            router.handle(
                request(
                    "POST",
                    "/grom/v1/apps/stage-url",
                    token = null,
                    body = "{\"id\":\"wallet-api\"}"
                )
            ).status
        )
        val response = router.handle(
            request(
                "POST",
                "/grom/v1/apps/stage-url",
                body = "{\"id\":\"wallet-api\",\"version\":\"1.1.0\",\"url\":\"https://example.test/wallet.zip\"}"
            )
        )
        assertEquals(200, response.status)
        assertTrue(api.lastStageUrlBody!!.contains("https://example.test/wallet.zip"))
        assertEquals(405, router.handle(request("GET", "/grom/v1/apps/stage-url")).status)
    }

    @Test
    fun `a release can ask to be measured before it is recorded`() {
        val api = Api()
        val response = Router(api).handle(
            request(
                "POST",
                "/grom/v1/apps/release",
                body = "{\"id\":\"wallet-api\",\"version\":\"1.1.0\",\"requireGate\":true,\"graceMs\":2000}"
            )
        )
        assertEquals(200, response.status)
        assertTrue(api.lastReleaseBody!!.contains("requireGate"))
        assertTrue(api.lastReleaseBody!!.contains("graceMs"))
    }
}

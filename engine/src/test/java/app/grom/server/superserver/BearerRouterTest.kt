// SPDX-License-Identifier: Apache-2.0
package app.grom.server.superserver

import app.grom.server.cluster.PeerScope
import app.grom.server.http.HttpRequest
import app.grom.server.http.JsonParser
import app.grom.server.superserver.auth.LoginLimiter
import app.grom.server.superserver.auth.NonceCache
import app.grom.server.superserver.auth.RateLimiter
import app.grom.server.superserver.auth.RequestSigner
import app.grom.server.superserver.auth.SessionStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A static bearer key at the routing layer (D138).
 *
 * The credential is proven in `BearerKeyTest`; what this class proves is the
 * consequence — that a key is a *scoped client*, so the routes decide for it
 * exactly as they decide for a paired device, and that the document a client
 * reads names `bearer` only when a key exists.
 */
class BearerRouterTest {

    private class FakeHosted : AppGatewayPort {
        override fun target(id: String): AppTarget = AppTarget.Refused(503, "FAKE_TARGET")
        override fun catalogue(): List<Map<String, Any?>> =
            listOf(mapOf("id" to "demo", "state" to "RUNNING", "health" to "UP"))
        override fun describe(id: String): Map<String, Any?>? =
            if (id == "demo") mapOf("id" to "demo", "state" to "RUNNING") else null
        override fun logs(id: String, limit: Int): Map<String, Any?> = mapOf("ok" to true)
        override fun control(id: String, action: String): Map<String, Any?> =
            mapOf("ok" to false, "code" to "NOT_ALLOWED")
        override fun releases(id: String): Map<String, Any?> = mapOf("ok" to true)
        override fun rollback(id: String): Map<String, Any?> = mapOf("ok" to false)
        override fun gate(id: String): Map<String, Any?> = mapOf("ok" to true)
    }

    private fun setup(scopes: Set<PeerScope>): Triple<SuperRouter, String, SuperServerConfig> {
        val (record, secret) = BearerKeyConfig.issue("app", scopes)
        val config = SuperServerConfig.defaults().copy(
            enabled = true,
            auth = AuthMode.BOTH,
            bearerKeys = listOf(record)
        )
        val auth = SuperAuth(
            config = config,
            passwords = null,
            sessions = SessionStore(),
            requestLimiter = RateLimiter(),
            loginLimiter = LoginLimiter(),
            signer = RequestSigner(
                keyLookup = { null },
                clock = { 1_700_000L },
                nonceCache = NonceCache(clock = { 1_700_000_000L })
            )
        )
        val router = SuperRouter(
            config = config,
            auth = auth,
            plugins = PluginRegistry(emptyList()),
            events = EventBus(),
            uptimeMs = { 1L },
            serverStatus = { emptyMap() },
            hosted = FakeHosted()
        )
        return Triple(router, secret, config)
    }

    private fun request(path: String, secret: String): HttpRequest = HttpRequest(
        "GET",
        path,
        emptyMap(),
        mapOf("authorization" to "Bearer $secret"),
        "HTTP/1.1",
        ""
    )

    /**
     * A request with no credential at all.
     *
     * It matters: `/grom/v1/connect` answers a credential-less caller with the
     * anonymous document, and an *invalid* credential with a 401 (D91). Sending
     * `Bearer ` (an empty token) is the second case, not the first.
     */
    private fun anonymous(path: String): HttpRequest = HttpRequest(
        "GET",
        path,
        emptyMap(),
        emptyMap(),
        "HTTP/1.1",
        ""
    )

    private fun documents(response: SuperResponse): Map<String, Any?> {
        val json = response as SuperResponse.Json
        return JsonParser.parseObjectOrNull(json.body) ?: emptyMap()
    }

    private fun errorCode(response: SuperResponse): String {
        val error = documents(response)["error"] as? Map<*, *> ?: return ""
        return error["code"] as? String ?: ""
    }

    @Test
    fun `a key with apps read may list programs`() {
        val (router, secret, _) = setup(setOf(PeerScope.APPS_READ))
        val response = router.handle(request("/v1/apps", secret), "app")
        assertEquals(200, (response as SuperResponse.Json).status)
        val apps = documents(response)["apps"] as List<*>
        assertEquals(1, apps.size)
    }

    @Test
    fun `a key without apps read is refused by the same scope check`() {
        val (router, secret, _) = setup(setOf(PeerScope.STATUS_READ))
        val response = router.handle(request("/v1/apps", secret), "app")
        assertEquals(403, (response as SuperResponse.Json).status)
        assertEquals("SCOPE_REQUIRED", errorCode(response))
    }

    @Test
    fun `a key with status read may read the status`() {
        val (router, secret, _) = setup(setOf(PeerScope.STATUS_READ))
        val response = router.handle(request("/v1/status", secret), "app")
        assertEquals(200, (response as SuperResponse.Json).status)
    }

    @Test
    fun `a key cannot reach a route it was not granted`() {
        val (router, secret, _) = setup(setOf(PeerScope.APPS_READ))
        val response = router.handle(request("/v1/status", secret), "app")
        assertEquals(403, (response as SuperResponse.Json).status)
        assertEquals("SCOPE_REQUIRED", errorCode(response))
    }

    @Test
    fun `a wrong key reaches nothing`() {
        val (router, _, _) = setup(setOf(PeerScope.STATUS_READ))
        val response = router.handle(request("/v1/status", "x".repeat(43)), "app")
        assertEquals(401, (response as SuperResponse.Json).status)
        assertEquals("UNAUTHORIZED", errorCode(response))
    }

    @Test
    fun `the connect document names bearer only when a key exists`() {
        val (withKey, secret, _) = setup(setOf(PeerScope.STATUS_READ))
        val listed = documents(withKey.handle(request("/grom/v1/connect", secret), "app"))
        val methods = ((listed["auth"] as Map<*, *>)["methods"] as List<*>).filterIsInstance<String>()
        assertTrue("methods were $methods", "bearer" in methods)

        val plain = SuperServerConfig.defaults().copy(enabled = true, auth = AuthMode.BOTH)
        val router = SuperRouter(
            config = plain,
            auth = SuperAuth(
                config = plain,
                passwords = null,
                sessions = SessionStore(),
                requestLimiter = RateLimiter(),
                loginLimiter = LoginLimiter(),
                signer = RequestSigner(
                    keyLookup = { null },
                    clock = { 1_700_000L },
                    nonceCache = NonceCache(clock = { 1_700_000_000L })
                )
            ),
            plugins = PluginRegistry(emptyList()),
            events = EventBus(),
            uptimeMs = { 1L },
            serverStatus = { emptyMap() }
        )
        val anonymousDoc = documents(router.handle(anonymous("/grom/v1/connect"), "app"))
        val anonymousMethods =
            ((anonymousDoc["auth"] as Map<*, *>)["methods"] as List<*>).filterIsInstance<String>()
        assertTrue(
            "methods were $anonymousMethods",
            "bearer" !in anonymousMethods
        )
    }
}

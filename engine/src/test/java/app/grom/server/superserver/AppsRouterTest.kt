// SPDX-License-Identifier: Apache-2.0
package app.grom.server.superserver

import app.grom.server.cluster.PeerScope
import app.grom.server.http.HttpRequest
import app.grom.server.http.JsonParser
import app.grom.server.superserver.auth.Ed25519
import app.grom.server.superserver.auth.LoginLimiter
import app.grom.server.superserver.auth.NonceCache
import app.grom.server.superserver.auth.RateLimiter
import app.grom.server.superserver.auth.RequestSigner
import app.grom.server.superserver.auth.SessionStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * The hosted-program routes on the data plane (T-17, D133).
 *
 * Three grants, deliberately separate: a peer may list programs (`apps.read`),
 * reach one (`apps.call`), and may **not** start or stop one (`apps.control`,
 * which is not grantable to a paired device). The gateway itself is tested
 * against a real socket in `GatewayTest`; here the bridge is a fake so a scope
 * decision is never confused with a network decision.
 */
class AppsRouterTest {

    private val now = 1_700_000_000L
    private val peerSeed = Ed25519.generatePrivateSeed()
    private val peerKey = Ed25519.derivePublicKey(peerSeed)
    private val peerId = Ed25519.keyId(peerKey)
    private val operatorSeed = Ed25519.generatePrivateSeed()
    private val operatorKey = Ed25519.derivePublicKey(operatorSeed)
    private val operatorId = Ed25519.keyId(operatorKey)

    /** Records what the router asked for, and refuses every dial by default. */
    private class FakeHosted : AppGatewayPort {
        val controls = mutableListOf<String>()
        var target: AppTarget = AppTarget.Refused(503, "FAKE_TARGET")
        override fun target(id: String): AppTarget = target
        override fun catalogue(): List<Map<String, Any?>> =
            listOf(mapOf("id" to "demo", "state" to "RUNNING", "health" to "UP"))
        override fun describe(id: String): Map<String, Any?>? =
            if (id == "demo") mapOf("id" to "demo", "state" to "RUNNING") else null
        override fun logs(id: String, limit: Int): Map<String, Any?> =
            mapOf("ok" to true, "id" to id, "limit" to limit)
        override fun control(id: String, action: String): Map<String, Any?> {
            controls.add("$id:$action")
            return mapOf("ok" to true, "id" to id, "action" to action)
        }
        val rollbacks = mutableListOf<String>()
        override fun releases(id: String): Map<String, Any?> = mapOf(
            "ok" to true,
            "id" to id,
            "current" to "1.1.0",
            "previous" to "1.0.0",
            "releases" to listOf(
                mapOf("version" to "1.1.0", "proven" to true),
                mapOf("version" to "1.0.0", "proven" to true)
            )
        )
        override fun rollback(id: String): Map<String, Any?> {
            rollbacks.add(id)
            return mapOf("ok" to true, "id" to id, "current" to "1.0.0", "previous" to "1.1.0")
        }
        val gateReads = mutableListOf<String>()
        override fun gate(id: String): Map<String, Any?> {
            gateReads.add(id)
            return mapOf(
                "ok" to true,
                "id" to id,
                "proven" to true,
                "gate" to mapOf(
                    "outcome" to "PASSED",
                    "code" to "GATE_PASSED",
                    "proven" to true
                )
            )
        }
    }

    private val hosted = FakeHosted()

    private fun router(scopes: Set<PeerScope>): SuperRouter {
        val config = SuperServerConfig.defaults().copy(auth = AuthMode.KEY)
        val keys = mapOf(peerId to peerKey, operatorId to operatorKey)
        val signer = RequestSigner(
            keyLookup = { keys[it] },
            clock = { now },
            nonceCache = NonceCache(clock = { now * 1_000 })
        )
        val auth = SuperAuth(
            config = config,
            passwords = null,
            sessions = SessionStore(),
            requestLimiter = RateLimiter(),
            loginLimiter = LoginLimiter(),
            signer = signer,
            principalOf = { id ->
                if (id == peerId) SuperAuth.Principal.Peer(peerId, scopes, emptySet())
                else SuperAuth.Principal.Operator
            }
        )
        return SuperRouter(
            config = config,
            auth = auth,
            plugins = PluginRegistry(emptyList()),
            events = EventBus(),
            uptimeMs = { 1L },
            serverStatus = { emptyMap() },
            hosted = hosted
        )
    }

    private fun signed(
        seed: ByteArray,
        path: String,
        nonce: String,
        method: String = "GET",
        body: String = ""
    ): HttpRequest {
        val key = Ed25519.derivePublicKey(seed)
        val canonical = RequestSigner.canonicalString(method, path, body, now.toString(), nonce)
        val headers = mapOf(
            RequestSigner.HEADER_KEY to Ed25519.keyId(key),
            RequestSigner.HEADER_TIMESTAMP to now.toString(),
            RequestSigner.HEADER_NONCE to nonce,
            RequestSigner.HEADER_SIGNATURE to Base64.getEncoder()
                .encodeToString(Ed25519.sign(seed, canonical.toByteArray()))
        )
        return HttpRequest(method, path, emptyMap(), headers, "HTTP/1.1", body)
    }

    private fun body(response: SuperResponse): Map<String, Any?> {
        val json = response as SuperResponse.Json
        return JsonParser.parseObjectOrNull(json.body) ?: emptyMap()
    }

    private fun code(response: SuperResponse): String {
        val error = body(response)["error"] as? Map<*, *> ?: return ""
        return error["code"] as? String ?: ""
    }

    // ------------------------------------------------------------------ reading

    @Test
    fun `listing programs needs apps read`() {
        val denied = router(setOf(PeerScope.STATUS_READ))
            .handle(signed(peerSeed, "/v1/apps", "apps-001"), "peer")
        assertEquals(403, (denied as SuperResponse.Json).status)
        assertEquals("SCOPE_REQUIRED", code(denied))

        val allowed = router(setOf(PeerScope.APPS_READ))
            .handle(signed(peerSeed, "/v1/apps", "apps-002"), "peer")
        assertEquals(200, (allowed as SuperResponse.Json).status)
        val apps = body(allowed)["apps"] as List<*>
        assertEquals(1, apps.size)
    }

    @Test
    fun `one program needs apps read and answers 404 for an unknown id`() {
        val denied = router(setOf(PeerScope.APPS_CALL))
            .handle(signed(peerSeed, "/v1/apps/demo", "apps-003"), "peer")
        assertEquals(403, (denied as SuperResponse.Json).status)

        val missing = router(setOf(PeerScope.APPS_READ))
            .handle(signed(peerSeed, "/v1/apps/other", "apps-004"), "peer")
        assertEquals(404, (missing as SuperResponse.Json).status)
        assertEquals("APP_NOT_FOUND", code(missing))

        val present = router(setOf(PeerScope.APPS_READ))
            .handle(signed(peerSeed, "/v1/apps/demo", "apps-015"), "peer")
        assertEquals(200, (present as SuperResponse.Json).status)
        assertEquals("demo", (body(present)["app"] as Map<*, *>)["id"])
    }

    // ------------------------------------------------------------------ the bridge

    @Test
    fun `the proxy needs apps call, not apps read`() {
        val readOnly = router(setOf(PeerScope.APPS_READ))
            .handle(signed(peerSeed, "/v1/apps/demo/proxy/x", "apps-005"), "peer")
        assertEquals(403, (readOnly as SuperResponse.Json).status)
        assertEquals("SCOPE_REQUIRED", code(readOnly))

        val call = router(setOf(PeerScope.APPS_CALL))
            .handle(signed(peerSeed, "/v1/apps/demo/proxy/x", "apps-006"), "peer")
        // It reached the bridge: the fake refused the dial, which is a 503 the
        // gateway produced, not a 403 the router produced.
        assertEquals(503, (call as SuperResponse.Json).status)
        assertEquals("FAKE_TARGET", code(call))
    }

    // -------------------------------------------------------------------- control

    @Test
    fun `a paired device can use a program but cannot restart it`() {
        val peer = router(setOf(PeerScope.APPS_READ, PeerScope.APPS_CALL))
            .handle(signed(peerSeed, "/v1/apps/demo/restart", "apps-007", "POST"), "peer")
        assertEquals(403, (peer as SuperResponse.Json).status)
        assertEquals("SCOPE_REQUIRED", code(peer))
        assertTrue(hosted.controls.isEmpty())
    }

    @Test
    fun `an operator may restart and read a log`() {
        val restarted = router(emptySet())
            .handle(signed(operatorSeed, "/v1/apps/demo/restart", "apps-008", "POST"), "op")
        assertEquals(200, (restarted as SuperResponse.Json).status)
        assertEquals(listOf("demo:restart"), hosted.controls)

        val logs = router(emptySet())
            .handle(signed(operatorSeed, "/v1/apps/demo/logs", "apps-009"), "op")
        assertEquals(200, (logs as SuperResponse.Json).status)
        assertEquals("demo", body(logs)["id"])
    }

    @Test
    fun `an unknown control word is 404, never a default`() {
        val response = router(emptySet())
            .handle(signed(operatorSeed, "/v1/apps/demo/uninstall", "apps-010", "POST"), "op")
        assertEquals(404, (response as SuperResponse.Json).status)
        assertTrue(hosted.controls.isEmpty())
    }

    // ------------------------------------------------------------------ releases

    @Test
    fun `listing releases is a read, not a lifecycle decision`() {
        val readOnly = router(setOf(PeerScope.APPS_READ))
            .handle(signed(peerSeed, "/v1/apps/demo/releases", "apps-020"), "peer")
        assertEquals(200, (readOnly as SuperResponse.Json).status)
        assertEquals("1.1.0", body(readOnly)["current"])
        assertEquals(2, (body(readOnly)["releases"] as List<*>).size)

        val denied = router(setOf(PeerScope.APPS_CALL))
            .handle(signed(peerSeed, "/v1/apps/demo/releases", "apps-021"), "peer")
        assertEquals(403, (denied as SuperResponse.Json).status)
        assertEquals("SCOPE_REQUIRED", code(denied))
    }

    @Test
    fun `a paired device can read releases and cannot roll one back`() {
        val peer = router(setOf(PeerScope.APPS_READ, PeerScope.APPS_CALL))
            .handle(signed(peerSeed, "/v1/apps/demo/rollback", "apps-022", "POST"), "peer")
        assertEquals(403, (peer as SuperResponse.Json).status)
        assertEquals("SCOPE_REQUIRED", code(peer))
        assertTrue(hosted.rollbacks.isEmpty())
    }

    @Test
    fun `an operator may roll a program back`() {
        val response = router(emptySet())
            .handle(signed(operatorSeed, "/v1/apps/demo/rollback", "apps-023", "POST"), "op")
        assertEquals(200, (response as SuperResponse.Json).status)
        assertEquals(listOf("demo"), hosted.rollbacks)
        assertEquals("1.0.0", body(response)["current"])
    }

    @Test
    fun `rollback needs POST, and releases need GET`() {
        val wrongMethod = router(emptySet())
            .handle(signed(operatorSeed, "/v1/apps/demo/rollback", "apps-024", "GET"), "op")
        assertEquals(405, (wrongMethod as SuperResponse.Json).status)

        val postToRead = router(emptySet())
            .handle(signed(operatorSeed, "/v1/apps/demo/releases", "apps-025", "POST"), "op")
        assertEquals(405, (postToRead as SuperResponse.Json).status)
    }

    @Test
    fun `a control action needs POST`() {
        val response = router(emptySet())
            .handle(signed(operatorSeed, "/v1/apps/demo/restart", "apps-012", "GET"), "op")
        assertEquals(405, (response as SuperResponse.Json).status)
    }

    // ---------------------------------------------------------------------- gate

    @Test
    fun `the last gate is a read, and running one is not reachable here`() {
        val readOnly = router(setOf(PeerScope.APPS_READ))
            .handle(signed(peerSeed, "/v1/apps/demo/gate", "apps-030"), "peer")
        assertEquals(200, (readOnly as SuperResponse.Json).status)
        assertEquals(true, body(readOnly)["proven"])
        assertEquals(listOf("demo"), hosted.gateReads)

        val denied = router(setOf(PeerScope.APPS_CALL))
            .handle(signed(peerSeed, "/v1/apps/demo/gate", "apps-031"), "peer")
        assertEquals(403, (denied as SuperResponse.Json).status)
        assertEquals("SCOPE_REQUIRED", code(denied))

        // There is no POST: measuring a program is an operator action on the
        // loopback plane, so a paired device cannot hold the health endpoint open.
        val noPost = router(setOf(PeerScope.APPS_READ))
            .handle(signed(peerSeed, "/v1/apps/demo/gate", "apps-032", "POST"), "peer")
        assertEquals(405, (noPost as SuperResponse.Json).status)
    }

    // -------------------------------------------------------------- the grant model

    @Test
    fun `apps control is not grantable to a paired device`() {
        assertFalse(PeerScope.APPS_CONTROL in PeerScope.PEER_GRANTABLE)
        assertTrue(PeerScope.APPS_READ in PeerScope.PEER_GRANTABLE)
        assertTrue(PeerScope.APPS_CALL in PeerScope.PEER_GRANTABLE)
    }

    @Test
    fun `an empty runtime answers no programs instead of failing`() {
        val config = SuperServerConfig.defaults().copy(auth = AuthMode.KEY)
        val keys = mapOf(operatorId to operatorKey)
        val signer = RequestSigner(
            keyLookup = { keys[it] },
            clock = { now },
            nonceCache = NonceCache(clock = { now * 1_000 })
        )
        val auth = SuperAuth(
            config = config,
            passwords = null,
            sessions = SessionStore(),
            requestLimiter = RateLimiter(),
            loginLimiter = LoginLimiter(),
            signer = signer,
            principalOf = { SuperAuth.Principal.Operator }
        )
        val bare = SuperRouter(
            config = config,
            auth = auth,
            plugins = PluginRegistry(emptyList()),
            events = EventBus(),
            uptimeMs = { 1L },
            serverStatus = { emptyMap() }
        )

        val list = bare.handle(signed(operatorSeed, "/v1/apps", "apps-013"), "op")
        assertEquals(200, (list as SuperResponse.Json).status)
        assertEquals(0, (body(list)["apps"] as List<*>).size)

        val proxy = bare.handle(
            signed(operatorSeed, "/v1/apps/demo/proxy/x", "apps-014"), "op"
        )
        assertEquals(503, (proxy as SuperResponse.Json).status)
        assertEquals("APPS_NOT_AVAILABLE", code(proxy))
    }
}

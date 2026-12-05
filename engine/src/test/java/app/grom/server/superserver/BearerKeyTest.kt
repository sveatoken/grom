// SPDX-License-Identifier: Apache-2.0
package app.grom.server.superserver

import app.grom.server.cluster.PeerScope
import app.grom.server.superserver.auth.LoginLimiter
import app.grom.server.superserver.auth.NonceCache
import app.grom.server.superserver.auth.RateLimiter
import app.grom.server.superserver.auth.RequestSigner
import app.grom.server.superserver.auth.SessionStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A static bearer key for an app that can only send one header (D138).
 *
 * The secret is shown once and only its digest is stored; the principal it maps
 * to is a *scoped client*, never the operator. Every rule below is proven on a
 * JVM with no socket and no configuration file.
 */
class BearerKeyTest {

    private fun auth(config: SuperServerConfig): SuperAuth = SuperAuth(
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

    private fun header(value: String): (String) -> String? = { name ->
        if (name.equals("authorization", ignoreCase = true)) value else null
    }

    @Test
    fun `an issued key is stored as a digest and verified from its secret`() {
        val (record, secret) = BearerKeyConfig.issue("phone-app")
        assertEquals(BearerKeyConfig.SECRET_LENGTH, secret.length)
        assertEquals(BearerKeyConfig.DIGEST_LENGTH, record.secretSha256.length)
        assertFalse(record.secretSha256.contains(secret))
        assertTrue(record.matches(secret))
        assertFalse(record.matches(secret.dropLast(1)))
        assertFalse(record.matches(""))
        assertFalse(record.matches(null))
    }

    @Test
    fun `two keys are different even when created back to back`() {
        val (first, firstSecret) = BearerKeyConfig.issue("a")
        val (second, secondSecret) = BearerKeyConfig.issue("a")
        assertNotEquals(first.keyId, second.keyId)
        assertNotEquals(firstSecret, secondSecret)
        assertFalse(first.matches(secondSecret))
    }

    @Test
    fun `a key with a digest that is not a digest never matches`() {
        val (record, secret) = BearerKeyConfig.issue("a")
        assertFalse(record.copy(secretSha256 = "not-a-digest").matches(secret))
        assertFalse(record.copy(secretSha256 = "").matches(secret))
        // Upper-case hex is the same digest, not a different one.
        assertTrue(record.copy(secretSha256 = record.secretSha256.uppercase()).matches(secret))
    }

    @Test
    fun `a bearer key authenticates as a scoped client, never as the operator`() {
        val (record, secret) = BearerKeyConfig.issue(
            "app",
            setOf(PeerScope.STATUS_READ, PeerScope.APPS_CALL)
        )
        val auth = auth(
            SuperServerConfig.defaults().copy(
                enabled = true,
                auth = AuthMode.BOTH,
                bearerKeys = listOf(record)
            )
        )
        val outcome = auth.authenticate("GET", "/v1/status", "", header("Bearer $secret"))
        assertTrue(outcome is SuperAuth.Outcome.Authenticated)
        val principal = (outcome as SuperAuth.Outcome.Authenticated).principal
        assertTrue(principal is SuperAuth.Principal.Peer)
        val peer = principal as SuperAuth.Principal.Peer
        assertEquals("key:${record.keyId}", peer.nodeId)
        assertEquals(setOf(PeerScope.STATUS_READ, PeerScope.APPS_CALL), peer.scopes)
        // The audit name identifies the key without carrying the secret.
        assertEquals("bearer:${record.keyId}", outcome.actor)
        assertFalse(outcome.actor.contains(secret))
    }

    @Test
    fun `a wrong secret is the same 401 as no credential at all`() {
        val (record, _) = BearerKeyConfig.issue("app")
        val auth = auth(
            SuperServerConfig.defaults().copy(
                auth = AuthMode.BOTH,
                bearerKeys = listOf(record)
            )
        )
        val wrong = auth.authenticate("GET", "/v1/status", "", header("Bearer ${"x".repeat(43)}"))
        val none = auth.authenticate("GET", "/v1/status", "", header(""))
        assertEquals(401, (wrong as SuperAuth.Outcome.Rejected).status)
        assertEquals("UNAUTHORIZED", wrong.code)
        assertEquals(401, (none as SuperAuth.Outcome.Rejected).status)
        assertEquals("UNAUTHORIZED", none.code)
    }

    @Test
    fun `a disabled key is refused`() {
        val (record, secret) = BearerKeyConfig.issue("app")
        val auth = auth(
            SuperServerConfig.defaults().copy(
                auth = AuthMode.BOTH,
                bearerKeys = listOf(record.copy(enabled = false))
            )
        )
        val outcome = auth.authenticate("GET", "/v1/status", "", header("Bearer $secret"))
        assertTrue(outcome is SuperAuth.Outcome.Rejected)
    }

    @Test
    fun `a password-only configuration does not accept a static key`() {
        val (record, secret) = BearerKeyConfig.issue("app")
        val auth = auth(
            SuperServerConfig.defaults().copy(
                auth = AuthMode.PASSWORD,
                passwordHash = "pbkdf2-sha256\$1\$a\$b",
                bearerKeys = listOf(record)
            )
        )
        val outcome = auth.authenticate("GET", "/v1/status", "", header("Bearer $secret"))
        assertTrue(outcome is SuperAuth.Outcome.Rejected)
    }

    @Test
    fun `the x-grom-token header carries a key too`() {
        val (record, secret) = BearerKeyConfig.issue("app")
        val auth = auth(
            SuperServerConfig.defaults().copy(
                auth = AuthMode.BOTH,
                bearerKeys = listOf(record)
            )
        )
        val outcome = auth.authenticate(
            "GET",
            "/v1/status",
            "",
            { name -> if (name.equals("x-grom-token", ignoreCase = true)) secret else null }
        )
        assertTrue(outcome is SuperAuth.Outcome.Authenticated)
    }

    @Test
    fun `revoking one key leaves the other accepted`() {
        val (phone, phoneSecret) = BearerKeyConfig.issue("phone")
        val (tablet, tabletSecret) = BearerKeyConfig.issue("tablet")
        val both = SuperServerConfig.defaults().copy(
            auth = AuthMode.BOTH,
            bearerKeys = listOf(phone, tablet)
        )
        assertTrue(
            auth(both).authenticate("GET", "/v1/status", "", header("Bearer $phoneSecret"))
                is SuperAuth.Outcome.Authenticated
        )
        // Revoking a key is precisely removing its record (D143): the phone's
        // secret stops working, the tablet's is untouched.
        val after = both.copy(bearerKeys = listOf(tablet))
        assertTrue(
            auth(after).authenticate("GET", "/v1/status", "", header("Bearer $phoneSecret"))
                is SuperAuth.Outcome.Rejected
        )
        assertTrue(
            auth(after).authenticate("GET", "/v1/status", "", header("Bearer $tabletSecret"))
                is SuperAuth.Outcome.Authenticated
        )
    }

    @Test
    fun `each key carries only the scopes it was given`() {
        val (narrow, narrowSecret) = BearerKeyConfig.issue("narrow", setOf(PeerScope.STATUS_READ))
        val (wide, wideSecret) = BearerKeyConfig.issue(
            "wide",
            setOf(PeerScope.AI_CHAT, PeerScope.APPS_READ)
        )
        val config = SuperServerConfig.defaults().copy(
            auth = AuthMode.BOTH,
            bearerKeys = listOf(narrow, wide)
        )
        val narrowPrincipal = (
            auth(config)
                .authenticate("GET", "/v1/status", "", header("Bearer $narrowSecret"))
                as SuperAuth.Outcome.Authenticated
            ).principal as SuperAuth.Principal.Peer
        val widePrincipal = (
            auth(config)
                .authenticate("GET", "/v1/status", "", header("Bearer $wideSecret"))
                as SuperAuth.Outcome.Authenticated
            ).principal as SuperAuth.Principal.Peer
        assertEquals(setOf(PeerScope.STATUS_READ), narrowPrincipal.scopes)
        assertEquals(setOf(PeerScope.AI_CHAT, PeerScope.APPS_READ), widePrincipal.scopes)
        assertNotEquals(narrowPrincipal.nodeId, widePrincipal.nodeId)
    }

    @Test
    fun `the key round-trips through the configuration document`() {
        val (record, secret) = BearerKeyConfig.issue(
            "app",
            setOf(PeerScope.APPS_READ, PeerScope.AI_CHAT)
        )
        val config = SuperServerConfig.defaults().copy(
            auth = AuthMode.KEY,
            bearerKeys = listOf(record)
        )
        val text = config.toJson()
        assertFalse("the secret must never be written", text.contains(secret))

        val parsed = SuperServerConfig.fromJson(text)
        assertNotNull(parsed)
        assertEquals(1, parsed!!.bearerKeys.size)
        val restored = parsed.bearerKeys.single()
        assertEquals(record.keyId, restored.keyId)
        assertEquals(record.secretSha256, restored.secretSha256)
        assertTrue(restored.matches(secret))
        assertEquals(setOf(PeerScope.APPS_READ, PeerScope.AI_CHAT), restored.decodedScopes())
        // And the document still validates as a whole.
        assertTrue(parsed.validate(47001) is ConfigCheck.Ok)
    }

    @Test
    fun `a bearer key alone is a credential for a non-loopback bind`() {
        val (record, _) = BearerKeyConfig.issue("app")
        val config = SuperServerConfig.defaults().copy(
            enabled = true,
            bind = app.grom.server.core.BindMode.LAN,
            auth = AuthMode.BOTH,
            bearerKeys = listOf(record)
        )
        assertTrue(config.hasCredential())
        assertTrue(config.validate(47001) is ConfigCheck.Ok)
    }

    @Test
    fun `a scope a client may not hold is refused by validation`() {
        val (record, _) = BearerKeyConfig.issue("app")
        val bad = record.copy(
            scopes = listOf(
                PeerScope.APPS_READ.wireName,
                PeerScope.APPS_CONTROL.wireName
            )
        )
        val check = SuperServerConfig.defaults().copy(
            enabled = true,
            auth = AuthMode.KEY,
            bearerKeys = listOf(bad)
        ).validate(47001)
        assertTrue(check is ConfigCheck.Invalid)
        assertEquals("BAD_BEARER_SCOPE", (check as ConfigCheck.Invalid).code)
    }

    @Test
    fun `an unknown scope name is refused rather than silently dropped`() {
        val (record, _) = BearerKeyConfig.issue("app")
        val bad = record.copy(scopes = listOf("everything"))
        val check = SuperServerConfig.defaults().copy(
            enabled = true,
            auth = AuthMode.KEY,
            bearerKeys = listOf(bad)
        ).validate(47001)
        assertTrue(check is ConfigCheck.Invalid)
        assertEquals("BAD_BEARER_SCOPE", (check as ConfigCheck.Invalid).code)
    }

    @Test
    fun `a key whose stored value is not a digest is refused`() {
        val (record, _) = BearerKeyConfig.issue("app")
        val check = SuperServerConfig.defaults().copy(
            enabled = true,
            auth = AuthMode.KEY,
            bearerKeys = listOf(record.copy(secretSha256 = "plaintext"))
        ).validate(47001)
        assertTrue(check is ConfigCheck.Invalid)
        assertEquals("BAD_BEARER_KEY", (check as ConfigCheck.Invalid).code)
    }

    @Test
    fun `two keys with the same id are refused`() {
        val (record, _) = BearerKeyConfig.issue("a")
        val check = SuperServerConfig.defaults().copy(
            enabled = true,
            auth = AuthMode.KEY,
            bearerKeys = listOf(record, record)
        ).validate(47001)
        assertTrue(check is ConfigCheck.Invalid)
        assertEquals("DUPLICATE_BEARER_KEY", (check as ConfigCheck.Invalid).code)
    }

    @Test
    fun `the connect document advertises bearer only when a key exists`() {
        // The method list is built from the configuration, so a document that
        // names `bearer` with no key stored would advertise a mechanism that
        // refuses every caller.
        assertNull(
            SuperServerConfig.defaults()
                .copy(auth = AuthMode.BOTH)
                .enabledBearerKeys()
                .firstOrNull()
        )
        val (record, _) = BearerKeyConfig.issue("app")
        assertEquals(
            1,
            SuperServerConfig.defaults()
                .copy(auth = AuthMode.BOTH, bearerKeys = listOf(record))
                .enabledBearerKeys()
                .size
        )
    }
}

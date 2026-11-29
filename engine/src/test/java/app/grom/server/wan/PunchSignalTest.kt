// SPDX-License-Identifier: Apache-2.0
package app.grom.server.wan

import app.grom.server.superserver.auth.Ed25519
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Hole-punch signalling (D117).
 *
 * The signature must cover everything that decides *who* is punching and
 * *where*; the relay's observation is deliberately outside it, because only the
 * relay can know it and it must never become an identity.
 */
class PunchSignalTest {

    private val seed = ByteArray(32) { (it + 3).toByte() }
    private val now = 1_700_000_000_000L
    private val endpoint = WanEndpoint.parse("203.0.113.7:47002")!!
    private val sessionId = "0123456789abcdef0123456789abcdef"

    private fun signal(kind: PunchSignal.Kind = PunchSignal.Kind.OFFER): PunchSignal =
        PunchSignal(
            nodeId = "",
            publicKey = "",
            sessionId = sessionId,
            kind = kind,
            endpoint = endpoint,
            observed = WanEndpoint.parse("198.51.100.4:51000"),
            createdAtMs = now,
            signature = ""
        ).sign(seed)

    @Test
    fun `a signed signal verifies`() {
        assertTrue(signal().verify(now))
    }

    @Test
    fun `the relay observation is not part of the signature`() {
        val signed = signal()
        val relayLied = signed.copy(observed = WanEndpoint.parse("192.0.2.99:1"))
        assertTrue("the observation must stay informational", relayLied.verify(now))
    }

    @Test
    fun `changing the kind or endpoint breaks the signature`() {
        val signed = signal()
        assertFalse(signed.copy(kind = PunchSignal.Kind.ANSWER).verify(now))
        assertFalse(signed.copy(endpoint = WanEndpoint.parse("192.0.2.1:9")).verify(now))
    }

    @Test
    fun `a stale signal outside the replay window is refused`() {
        val signed = signal()
        assertFalse(signed.verify(now + PunchSignal.WINDOW_MS + 1))
        assertFalse(signed.verify(now - PunchSignal.WINDOW_MS - 1))
        // Inside the window on either side is accepted.
        assertTrue(signed.verify(now + PunchSignal.WINDOW_MS - 1))
    }

    @Test
    fun `the exchange only accepts the next kind`() {
        assertEquals(setOf(PunchSignal.Kind.OFFER), PunchSignal.acceptsAfter(null))
        assertEquals(setOf(PunchSignal.Kind.ANSWER), PunchSignal.acceptsAfter(PunchSignal.Kind.OFFER))
        assertEquals(setOf(PunchSignal.Kind.CONFIRM), PunchSignal.acceptsAfter(PunchSignal.Kind.ANSWER))
        assertTrue(PunchSignal.acceptsAfter(PunchSignal.Kind.CONFIRM).isEmpty())
    }

    @Test
    fun `a signal survives a json round trip`() {
        val signed = signal()
        val parsed = PunchSignal.fromJson(signed.toJson())
        assertNotNull(parsed)
        assertEquals(signed, parsed)
        assertTrue(parsed!!.verify(now))
    }

    @Test
    fun `a bad session id or unknown kind is refused`() {
        val badSession = signal().copy(sessionId = "short")
        assertFalse(badSession.verify(now))
        assertEquals(null, PunchSignal.Kind.fromWire("nope"))
        assertTrue(Ed25519.keyId(Ed25519.derivePublicKey(seed)).isNotEmpty())
    }
}

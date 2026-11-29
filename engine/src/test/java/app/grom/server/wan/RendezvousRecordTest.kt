// SPDX-License-Identifier: Apache-2.0
package app.grom.server.wan

import app.grom.server.superserver.auth.Ed25519
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The signed rendezvous claim (D117).
 *
 * Every refusal here is a case where a rendezvous node could otherwise move a
 * peer to an address it did not sign for.
 */
class RendezvousRecordTest {

    private val seed = ByteArray(32) { (it + 1).toByte() }
    private val publicKey = Ed25519.derivePublicKey(seed)
    private val publicKeyHex = RendezvousRecord.hex(publicKey)
    private val nodeId = Ed25519.keyId(publicKey)
    private val now = 1_700_000_000_000L

    private fun record(
        sequence: Long = 1,
        issuedAtMs: Long = now,
        expiresAtMs: Long = now + 60_000,
        endpoints: List<WanEndpoint> = listOf(WanEndpoint.parse("203.0.113.7:47002")!!)
    ): RendezvousRecord = RendezvousRecord.signOver(
        seed = seed,
        nodeId = nodeId,
        publicKeyHex = publicKeyHex,
        endpoints = endpoints,
        issuedAtMs = issuedAtMs,
        expiresAtMs = expiresAtMs,
        sequence = sequence
    )

    @Test
    fun `a fresh record verifies`() {
        assertTrue(record().verify(now))
    }

    @Test
    fun `a changed endpoint breaks the signature`() {
        val tampered = record().copy(
            endpoints = listOf(WanEndpoint.parse("198.51.100.9:47002")!!)
        )
        assertFalse(tampered.verify(now))
    }

    @Test
    fun `a node id that is not the key hash is refused`() {
        val other = Ed25519.keyId(Ed25519.derivePublicKey(ByteArray(32) { 9 }))
        assertFalse(record().copy(nodeId = other).verify(now))
    }

    @Test
    fun `an expired record is not valid even with a good signature`() {
        // A well-formed window that has already closed: this is the branch the
        // book relies on to forget a peer that moved.
        val expired = record(issuedAtMs = now - 120_000, expiresAtMs = now - 1)
        assertFalse(expired.verify(now))
        assertFalse(expired.isFresh(now))
    }

    @Test
    fun `a ttl beyond the maximum is refused`() {
        val tooLong = record(expiresAtMs = now + RendezvousRecord.MAX_TTL_MS + 1)
        assertFalse(tooLong.verify(now))
    }

    @Test
    fun `an endpoint list that is empty or duplicated is refused`() {
        assertFalse(record(endpoints = emptyList()).verify(now))
        val endpoint = WanEndpoint.parse("203.0.113.7:47002")!!
        assertFalse(record(endpoints = listOf(endpoint, endpoint)).verify(now))
    }

    @Test
    fun `the canonical bytes cover every field`() {
        val base = record().canonicalBytes().toString(Charsets.UTF_8)
        assertTrue(base.contains(nodeId))
        assertTrue(base.contains(publicKeyHex))
        assertTrue(base.contains("203.0.113.7:47002"))
        assertTrue(base.contains("grom-rendezvous/1"))
    }

    @Test
    fun `a record survives a json round trip`() {
        val original = record(sequence = 7)
        val parsed = RendezvousRecord.fromJson(original.toJson())
        assertNotNull(parsed)
        assertEquals(original, parsed)
        assertTrue(parsed!!.verify(now))
    }

    @Test
    fun `json with an unparseable endpoint is refused`() {
        val body = record().toJson().toMutableMap()
        body["endpoints"] = listOf(mapOf("host" to "bad host", "port" to 1))
        assertEquals(null, RendezvousRecord.fromJson(body))
    }
}

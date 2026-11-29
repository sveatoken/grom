// SPDX-License-Identifier: Apache-2.0
package app.grom.server.wan

import app.grom.server.superserver.auth.Ed25519
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bounded book of signed claims (D117).
 *
 * The two rules under test are "highest sequence wins" and "a full book never
 * evicts a fresh entry to admit a new one".
 */
class RendezvousBookTest {

    private val seed = ByteArray(32) { (it + 1).toByte() }
    private val publicKey = Ed25519.derivePublicKey(seed)
    private val publicKeyHex = RendezvousRecord.hex(publicKey)
    private val nodeId = Ed25519.keyId(publicKey)
    private val now = 1_700_000_000_000L
    private val endpoint = WanEndpoint.parse("203.0.113.7:47002")!!

    private fun record(
        sequence: Long,
        host: String = "203.0.113.7",
        issuedAtMs: Long = now,
        expiresAtMs: Long = now + 60_000
    ): RendezvousRecord = RendezvousRecord.signOver(
        seed = seed,
        nodeId = nodeId,
        publicKeyHex = publicKeyHex,
        endpoints = listOf(WanEndpoint.parse("$host:47002")!!),
        issuedAtMs = issuedAtMs,
        expiresAtMs = expiresAtMs,
        sequence = sequence
    )

    @Test
    fun `a new identity is accepted and can be looked up`() {
        val book = RendezvousBook()
        assertEquals(RendezvousBook.Offer.ACCEPTED_NEW, book.offer(record(1), now))
        assertEquals(nodeId, book.lookup(nodeId, now)?.nodeId)
        assertEquals(endpoint, book.endpointsFor(nodeId, now).single())
    }

    @Test
    fun `offering the same document twice is idempotent`() {
        val book = RendezvousBook()
        val first = record(1)
        assertEquals(RendezvousBook.Offer.ACCEPTED_NEW, book.offer(first, now))
        assertEquals(RendezvousBook.Offer.REJECTED_DUPLICATE, book.offer(first, now))
        assertEquals(1, book.size())
    }

    @Test
    fun `a newer sequence replaces an older one`() {
        val book = RendezvousBook()
        book.offer(record(1), now)
        assertEquals(RendezvousBook.Offer.ACCEPTED_NEWER, book.offer(record(2, host = "198.51.100.9"), now))
        assertEquals("198.51.100.9", book.lookup(nodeId, now)?.endpoints?.single()?.host)
    }

    @Test
    fun `an older sequence cannot move a peer back`() {
        val book = RendezvousBook()
        book.offer(record(5), now)
        assertEquals(RendezvousBook.Offer.REJECTED_STALE, book.offer(record(4), now))
        assertEquals(5L, book.lookup(nodeId, now)?.sequence)
    }

    @Test
    fun `two different documents at one sequence are refused, not resolved`() {
        val book = RendezvousBook()
        book.offer(record(3, host = "203.0.113.7"), now)
        // Same identity and sequence, different content: the book may not pick
        // one, or a relay could choose which address a peer is presumed at.
        assertEquals(
            RendezvousBook.Offer.REJECTED_STALE,
            book.offer(record(3, host = "198.51.100.9"), now)
        )
        assertEquals("203.0.113.7", book.lookup(nodeId, now)?.endpoints?.single()?.host)
    }

    @Test
    fun `a malformed or expired record is rejected as invalid`() {
        val book = RendezvousBook()
        val expired = record(1, issuedAtMs = now - 120_000, expiresAtMs = now - 1)
        assertEquals(RendezvousBook.Offer.REJECTED_INVALID, book.offer(expired, now))
        val tampered = record(1).copy(signature = "not-a-signature")
        assertEquals(RendezvousBook.Offer.REJECTED_INVALID, book.offer(tampered, now))
        assertEquals(0, book.size())
    }

    @Test
    fun `a full book does not evict a fresh entry`() {
        val small = RendezvousBook(maxEntries = 1)
        small.offer(record(1), now)
        val otherSeed = ByteArray(32) { 42 }
        val otherKey = Ed25519.derivePublicKey(otherSeed)
        val other = RendezvousRecord.signOver(
            seed = otherSeed,
            nodeId = Ed25519.keyId(otherKey),
            publicKeyHex = RendezvousRecord.hex(otherKey),
            endpoints = listOf(endpoint),
            issuedAtMs = now,
            expiresAtMs = now + 60_000,
            sequence = 1
        )
        assertEquals(RendezvousBook.Offer.REJECTED_FULL, small.offer(other, now))
        assertEquals(1, small.size())
    }

    @Test
    fun `an expired entry is forgotten, not returned`() {
        val book = RendezvousBook()
        book.offer(record(1, expiresAtMs = now + 1_000), now)
        assertEquals(1, book.size())
        assertEquals(1, book.prune(now + 10_000))
        assertEquals(0, book.size())
        assertNull(book.lookup(nodeId, now + 10_000))
    }

    @Test
    fun `counters carry no address`() {
        val book = RendezvousBook()
        book.offer(record(1), now)
        val counters = book.counters()
        assertTrue(counters.containsKey("entries"))
        assertTrue(counters.none { it.toString().contains("203.0.113.7") })
    }
}

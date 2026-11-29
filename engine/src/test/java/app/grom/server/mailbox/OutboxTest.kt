// SPDX-License-Identifier: Apache-2.0
package app.grom.server.mailbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The sender's retry queue (D118).
 *
 * Dedupe, per-recipient order, backoff and ACK-before-removal are the four
 * properties that make "send it when the peer wakes up" safe.
 */
class OutboxTest {

    private val now = 1_700_000_000_000L
    private val sender = "0123456789abcdef"
    private val alice = "aaaaaaaaaaaaaaaa"
    private val bob = "bbbbbbbbbbbbbbbb"

    private fun envelope(
        id: String,
        recipient: String = alice,
        createdAtMs: Long = now,
        ttlMs: Long = 60_000
    ): MailboxEnvelope = MailboxEnvelope.create(
        id = id.padEnd(32, '0'),
        senderNodeId = sender,
        recipientNodeId = recipient,
        ciphertext = ByteArray(16),
        nonce = ByteArray(12),
        createdAtMs = createdAtMs,
        ttlMs = ttlMs
    )!!

    @Test
    fun `an accepted message is due immediately`() {
        val outbox = Outbox()
        assertEquals(EnqueueResult.ACCEPTED, outbox.enqueue(envelope("a1"), now))
        val due = outbox.due(now)
        assertEquals(1, due.size)
        assertEquals(DeliveryState.PENDING, due.single().state)
        assertEquals(0, due.single().attempts)
    }

    @Test
    fun `re-enqueuing the same id is a no-op`() {
        val outbox = Outbox()
        assertEquals(EnqueueResult.ACCEPTED, outbox.enqueue(envelope("a1"), now))
        assertEquals(EnqueueResult.DUPLICATE, outbox.enqueue(envelope("a1"), now))
        assertEquals(1, outbox.size())
    }

    @Test
    fun `order is preserved per recipient without blocking another`() {
        val outbox = Outbox()
        outbox.enqueue(envelope("a1"), now)
        outbox.enqueue(envelope("a2"), now)
        outbox.enqueue(envelope("b1", recipient = bob), now)

        val first = outbox.due(now).map { it.envelope.id }
        // a1 and b1 are the heads of their own queues; a2 waits behind a1.
        assertEquals(listOf("a1".padEnd(32, '0'), "b1".padEnd(32, '0')), first)
    }

    @Test
    fun `acknowledging the head releases the next message`() {
        val outbox = Outbox()
        outbox.enqueue(envelope("a1"), now)
        outbox.enqueue(envelope("a2"), now)
        val head = outbox.due(now).single()
        assertTrue(outbox.ack(head.envelope.id))
        assertEquals(
            listOf("a2".padEnd(32, '0')),
            outbox.due(now).map { it.envelope.id }
        )
    }

    @Test
    fun `a nack backs off and does not retry immediately`() {
        val outbox = Outbox()
        outbox.enqueue(envelope("a1"), now)
        val id = outbox.due(now).single().envelope.id
        assertEquals(DeliveryState.PENDING, outbox.nack(id, now))
        assertTrue(outbox.due(now).isEmpty())
        assertEquals(1, outbox.due(now + Outbox.backoffFor(1)).size)
    }

    @Test
    fun `a message is given up after the retry budget`() {
        val outbox = Outbox()
        outbox.enqueue(envelope("a1"), now)
        val id = "a1".padEnd(32, '0')
        var time = now
        repeat(MailboxLimits.MAX_ATTEMPTS) {
            outbox.nack(id, time)
            time += MailboxLimits.MAX_BACKOFF_MS
        }
        assertEquals(DeliveryState.EXPIRED, outbox.get(id)?.state)
        assertTrue(outbox.due(time + MailboxLimits.MAX_BACKOFF_MS).isEmpty())
    }

    @Test
    fun `an in flight message is not handed out twice`() {
        val outbox = Outbox()
        outbox.enqueue(envelope("a1"), now)
        val id = outbox.due(now).single().envelope.id
        assertTrue(outbox.markInFlight(id))
        assertTrue(outbox.due(now).isEmpty())
        assertFalse(outbox.markInFlight(id))
    }

    @Test
    fun `an ack removes the durable copy when a store is attached`() {
        val root: File = Files.createTempDirectory("grom-outbox").toFile()
        try {
            val store = FileMailboxStore(root)
            val outbox = Outbox(store = store)
            outbox.enqueue(envelope("a1"), now)
            assertEquals(1, store.list(alice, now).size)
            assertTrue(outbox.ack("a1".padEnd(32, '0')))
            assertTrue(store.list(alice, now).isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `an already expired envelope is refused`() {
        val outbox = Outbox()
        val stale = envelope("a1", createdAtMs = now - 60_000, ttlMs = 30_000)
        assertEquals(EnqueueResult.EXPIRED, outbox.enqueue(stale, now))
        assertEquals(0, outbox.size())
    }

    @Test
    fun `a full queue refuses rather than dropping something old`() {
        val outbox = Outbox(maxEntries = 1)
        outbox.enqueue(envelope("a1"), now)
        assertEquals(EnqueueResult.FULL, outbox.enqueue(envelope("a2"), now))
        assertEquals(1, outbox.size())
    }

    @Test
    fun `an unknown ack or nack is harmless`() {
        val outbox = Outbox()
        assertFalse(outbox.ack("missing"))
        assertNull(outbox.nack("missing"))
    }

    @Test
    fun `counters and compaction follow the states`() {
        val outbox = Outbox()
        outbox.enqueue(envelope("a1"), now)
        outbox.enqueue(envelope("a2"), now)
        outbox.ack("a1".padEnd(32, '0'))
        val counters = outbox.counters()
        assertEquals(1, counters["queued"])
        assertEquals(1, counters["delivered"])
        assertEquals(1, outbox.compact())
        assertEquals(1, outbox.size())
        assertNotNull(outbox.get("a2".padEnd(32, '0')))
    }
}

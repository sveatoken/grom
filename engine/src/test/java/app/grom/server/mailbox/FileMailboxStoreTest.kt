// SPDX-License-Identifier: Apache-2.0
package app.grom.server.mailbox

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The filesystem mailbox (D118).
 *
 * The store must delete on delivery, skip damage instead of dying, and never let
 * a document file itself under a recipient it does not name.
 */
class FileMailboxStoreTest {

    private lateinit var root: File
    private lateinit var store: FileMailboxStore
    private val now = 1_700_000_000_000L
    private val sender = "0123456789abcdef"
    private val recipient = "fedcba9876543210"

    @Before
    fun setUp() {
        root = Files.createTempDirectory("grom-mailbox").toFile()
        store = FileMailboxStore(root)
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun envelope(
        id: String = "ab".repeat(16),
        recipient: String = this.recipient,
        createdAtMs: Long = now,
        ttlMs: Long = 60_000,
        bytes: Int = 32
    ): MailboxEnvelope = MailboxEnvelope.create(
        id = id,
        senderNodeId = sender,
        recipientNodeId = recipient,
        ciphertext = ByteArray(bytes) { it.toByte() },
        nonce = ByteArray(12),
        createdAtMs = createdAtMs,
        ttlMs = ttlMs
    )!!

    @Test
    fun `a message is stored, listed and deleted on delivery`() {
        assertEquals(PutResult.ACCEPTED, store.put(envelope(), now))
        assertEquals(1, store.list(recipient, now).size)
        assertTrue(store.remove(recipient, "ab".repeat(16)))
        assertTrue(store.list(recipient, now).isEmpty())
        assertFalse(store.remove(recipient, "ab".repeat(16)))
    }

    @Test
    fun `the same id twice is a duplicate, not a second copy`() {
        assertEquals(PutResult.ACCEPTED, store.put(envelope(), now))
        assertEquals(PutResult.DUPLICATE, store.put(envelope(), now))
        assertEquals(1, store.list(recipient, now).size)
    }

    @Test
    fun `an expired but well formed message is refused`() {
        // Created a minute ago with a thirty-second life: valid as a document,
        // expired as a delivery.
        val stale = envelope(createdAtMs = now - 60_000, ttlMs = 30_000)
        assertEquals(PutResult.EXPIRED, store.put(stale, now))
        assertEquals(0, store.list(recipient, now).size)
    }

    @Test
    fun `a malformed id is refused and cannot escape the directory`() {
        val bad = envelope().copy(id = "../../etc/passwd")
        assertEquals(PutResult.INVALID, store.put(bad, now))
        assertTrue(store.list(recipient, now).isEmpty())
    }

    @Test
    fun `no temp file survives a successful write`() {
        store.put(envelope(), now)
        val leftovers = File(root, recipient).listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue(leftovers.isEmpty())
    }

    @Test
    fun `a corrupt file is skipped, not fatal`() {
        store.put(envelope(), now)
        File(root, recipient).resolve("${"cd".repeat(16)}.json").writeText("{not json")
        assertEquals(1, store.list(recipient, now).size)
    }

    @Test
    fun `a document filed under the wrong recipient is skipped`() {
        val other = "1111222233334444"
        val forOther = envelope(recipient = other)
        val directory = File(root, recipient).apply { mkdirs() }
        File(directory, "${forOther.id}.json").writeText(
            app.grom.server.http.Json.encode(forOther.toJson())
        )
        assertTrue(store.list(recipient, now).isEmpty())
    }

    @Test
    fun `expired messages are pruned`() {
        store.put(envelope(id = "aa".repeat(16), createdAtMs = now, ttlMs = 1_000), now)
        store.put(envelope(id = "bb".repeat(16), createdAtMs = now, ttlMs = 60_000), now)
        assertEquals(2, store.list(recipient, now).size)
        assertEquals(1, store.pruneExpired(now + 5_000))
        assertEquals(1, store.list(recipient, now + 5_000).size)
    }

    @Test
    fun `counters report recipients, messages and bytes`() {
        store.put(envelope(id = "aa".repeat(16)), now)
        store.put(envelope(id = "bb".repeat(16)), now)
        val counters = store.counters(now)
        assertEquals(1, counters["recipients"])
        assertEquals(2, counters["messages"])
        assertTrue((counters["bytes"] as Int) > 0)
    }

    @Test
    fun `removeAll empties one recipient only`() {
        store.put(envelope(id = "aa".repeat(16)), now)
        store.put(envelope(id = "bb".repeat(16), recipient = "1111222233334444"), now)
        assertEquals(1, store.removeAll(recipient))
        assertTrue(store.list(recipient, now).isEmpty())
        assertEquals(1, store.list("1111222233334444", now).size)
    }
}

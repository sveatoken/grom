// SPDX-License-Identifier: Apache-2.0
package app.grom.server.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The shared-state merge (D119).
 *
 * Idempotent, commutative, and totally ordered: two phones applying the same
 * pair of batches must end up with the same map, or the sync never converges.
 */
class StateSyncTest {

    private fun entry(
        key: String = "theme",
        value: String = "dark",
        version: Long = 1,
        updatedAtMs: Long = 1_000,
        deviceId: String = "phone-a",
        deleted: Boolean = false
    ): SyncEntry = SyncEntry(key, value, version, updatedAtMs, deviceId, deleted)

    @Test
    fun `a higher version wins`() {
        val local = listOf(entry(version = 1, value = "light"))
        val remote = listOf(entry(version = 2, value = "dark"))
        val merged = StateSync.merge(local, remote)
        assertEquals("dark", merged.entries.single().value)
        assertEquals(1, merged.updated)
    }

    @Test
    fun `on a version tie the later write wins`() {
        val local = listOf(entry(version = 2, updatedAtMs = 1_000, value = "light"))
        val remote = listOf(entry(version = 2, updatedAtMs = 2_000, value = "dark"))
        assertEquals("dark", StateSync.merge(local, remote).entries.single().value)
    }

    @Test
    fun `on a full tie the greater device id wins deterministically`() {
        val a = listOf(entry(version = 2, updatedAtMs = 1_000, deviceId = "phone-a", value = "a"))
        val b = listOf(entry(version = 2, updatedAtMs = 1_000, deviceId = "phone-b", value = "b"))
        assertEquals("b", StateSync.merge(a, b).entries.single().value)
        assertEquals("b", StateSync.merge(b, a).entries.single().value)
    }

    @Test
    fun `the merge is commutative`() {
        val a = listOf(entry(key = "one", version = 1), entry(key = "two", version = 3, value = "x"))
        val b = listOf(entry(key = "two", version = 2, value = "y"), entry(key = "three", version = 1))
        assertEquals(StateSync.merge(a, b).entries, StateSync.merge(b, a).entries)
    }

    @Test
    fun `the merge is idempotent`() {
        val a = listOf(entry())
        val b = listOf(entry(version = 2, value = "dark"))
        val once = StateSync.merge(a, b).entries
        val twice = StateSync.merge(once, b).entries
        assertEquals(once, twice)
        assertEquals(0, StateSync.merge(once, b).updated)
    }

    @Test
    fun `a delete tombstone wins and carries no value`() {
        val live = listOf(entry(version = 1, value = "dark"))
        val tombstone = listOf(entry(version = 2, value = "", deleted = true))
        val merged = StateSync.merge(live, tombstone)
        assertTrue(merged.entries.single().deleted)
        assertEquals("", merged.entries.single().value)
    }

    @Test
    fun `an older live copy cannot resurrect a tombstone`() {
        val tombstone = listOf(entry(version = 5, value = "", deleted = true))
        val older = listOf(entry(version = 4, value = "dark"))
        assertTrue(StateSync.merge(tombstone, older).entries.single().deleted)
    }

    @Test
    fun `a tombstone that carries text is refused`() {
        assertFalse(StateSync.valid(entry(value = "smuggled", deleted = true)))
        assertEquals(1, StateSync.merge(emptyList(), listOf(entry(value = "x", deleted = true))).rejected)
    }

    @Test
    fun `a secret-shaped value is refused at merge time`() {
        val secrets = listOf(
            "-----BEGIN PRIVATE KEY-----",
            "nsec1abcdef",
            "authorization: bearer abc",
            "password=hunter2",
            "token=abc"
        )
        for (value in secrets) {
            assertFalse("accepted '$value'", StateSync.valid(entry(value = value)))
        }
        assertEquals(secrets.size, StateSync.merge(emptyList(), secrets.map { entry(value = it) }).rejected)
    }

    @Test
    fun `bad keys and negative clocks are refused`() {
        assertFalse(StateSync.valid(entry(key = "Bad Key")))
        assertFalse(StateSync.valid(entry(key = "")))
        assertFalse(StateSync.valid(entry(version = -1)))
        assertFalse(StateSync.valid(entry(updatedAtMs = -1)))
        assertFalse(StateSync.valid(entry(deviceId = "")))
    }

    @Test
    fun `the result is bounded and sorted by key`() {
        val many = (1..StateSync.MAX_ENTRIES + 5).map { entry(key = "key-$it", version = 1) }
        val merged = StateSync.merge(emptyList(), many)
        assertEquals(StateSync.MAX_ENTRIES, merged.entries.size)
        assertEquals(5, merged.rejected)
        assertEquals(merged.entries.map { it.key }.sorted(), merged.entries.map { it.key })
    }

    @Test
    fun `an added key and an updated key are counted apart`() {
        val local = listOf(entry(key = "one", version = 1))
        val remote = listOf(
            entry(key = "one", version = 2),
            entry(key = "two", version = 1)
        )
        val merged = StateSync.merge(local, remote)
        assertEquals(1, merged.added)
        assertEquals(1, merged.updated)
        assertEquals(0, merged.rejected)
    }
}

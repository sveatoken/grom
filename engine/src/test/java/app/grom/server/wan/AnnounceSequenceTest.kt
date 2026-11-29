// SPDX-License-Identifier: Apache-2.0
package app.grom.server.wan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The publish counter (D117, D124).
 *
 * A rendezvous record is only accepted while its sequence is strictly newer
 * than the one the relay holds, so this counter is what stops a replayed old
 * address from winning. It has to survive a clock that moves backwards and two
 * announcements in one millisecond.
 */
class AnnounceSequenceTest {

    @Test
    fun `the first announcement is at least one`() {
        assertTrue(AnnounceSequence.isFirst(AnnounceSequence.next(0, 0)))
        assertTrue(AnnounceSequence.isFirst(AnnounceSequence.next(Long.MIN_VALUE, 1)))
        assertFalse(AnnounceSequence.isFirst(0))
    }

    @Test
    fun `time is used while it keeps moving forward`() {
        val now = 1_700_000_000_000L
        assertEquals(now, AnnounceSequence.next(now - 60_000, now))
    }

    @Test
    fun `two announcements in the same millisecond are still ordered`() {
        val now = 1_700_000_000_000L
        val first = AnnounceSequence.next(0, now)
        val second = AnnounceSequence.next(first, now)
        assertEquals(first + 1, second)
        assertTrue(AnnounceSequence.accepts(first, second))
    }

    @Test
    fun `a clock that moved backwards cannot move the sequence back`() {
        val now = 1_700_000_000_000L
        val first = AnnounceSequence.next(0, now)
        // The device rebooted and its clock is now an hour behind.
        val second = AnnounceSequence.next(first, now - 3_600_000)
        assertEquals(first + 1, second)
        assertTrue(AnnounceSequence.accepts(first, second))
    }

    @Test
    fun `equal is not newer`() {
        // Two different documents at one sequence are a disagreement; the relay
        // keeps what it has rather than letting the last sender win.
        assertFalse(AnnounceSequence.accepts(7, 7))
        assertFalse(AnnounceSequence.accepts(8, 7))
        assertTrue(AnnounceSequence.accepts(7, 8))
    }

    @Test
    fun `a restart with a persisted counter continues the sequence`() {
        val now = 1_700_000_000_000L
        var last = 0L
        repeat(3) { last = AnnounceSequence.next(last, now) }
        // The host persisted `last`; a fresh process reads it back.
        val afterRestart = AnnounceSequence.next(last, now - 10)
        assertTrue(AnnounceSequence.accepts(last, afterRestart))
        assertEquals(last + 1, afterRestart)
    }
}

// SPDX-License-Identifier: Apache-2.0
package app.grom.server.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wait for an address (D137).
 *
 * `TunnelSession` needs a real session to open a channel; the wait itself does
 * not, so it is a plain function and every case here is a supplier, a clock and
 * a list of sleeps. No socket, no edge, no real second.
 */
class TunnelSessionWaitTest {

    @Test
    fun `an address that arrives immediately is returned at once`() {
        val sleeps = mutableListOf<Long>()
        var now = 0L
        val found = awaitUrl(
            read = { listOf("https://abc.a.example") },
            clock = { now },
            sleep = { sleeps.add(it); now += it },
            timeoutMs = 5_000,
            pollMs = 250
        )
        assertEquals("https://abc.a.example", found.preferred)
        assertTrue("nothing should be waited for", sleeps.isEmpty())
    }

    @Test
    fun `an address that arrives later is found by polling`() {
        val sleeps = mutableListOf<Long>()
        var now = 0L
        var polls = 0
        val found = awaitUrl(
            read = {
                polls++
                if (polls >= 3) listOf("https://late.a.example") else listOf("warming up")
            },
            clock = { now },
            sleep = { sleeps.add(it); now += it },
            timeoutMs = 5_000,
            pollMs = 250
        )
        assertEquals("https://late.a.example", found.preferred)
        assertEquals(3, polls)
        assertEquals(listOf(250L, 250L), sleeps)
    }

    @Test
    fun `the wait never runs past the deadline`() {
        val sleeps = mutableListOf<Long>()
        var now = 1_000L
        val found = awaitUrl(
            read = { listOf("no address here") },
            clock = { now },
            sleep = { sleeps.add(it); now += it },
            timeoutMs = 600,
            pollMs = 250
        )
        assertNull(found.preferred)
        assertTrue(found.isEmpty)
        // Three polls of 250 would overshoot 600; the last sleep is clamped.
        assertTrue("slept $sleeps", sleeps.sum() <= 600)
        assertTrue(now <= 1_000L + 600)
    }

    @Test
    fun `a zero-length poll still sleeps and still terminates`() {
        val sleeps = mutableListOf<Long>()
        var now = 0L
        awaitUrl(
            read = { listOf("nothing") },
            clock = { now },
            sleep = { sleeps.add(it); now += it },
            timeoutMs = 100,
            pollMs = 0
        )
        assertTrue(sleeps.all { it >= 1L })
        assertTrue(now <= 100)
    }

    @Test
    fun `a stated lifetime travels with the address`() {
        val found = awaitUrl(
            read = { listOf("https://abc.a.example", "expires in 30 minutes") },
            clock = { 0L },
            sleep = {},
            timeoutMs = 5_000,
            pollMs = 250
        )
        assertEquals("https://abc.a.example", found.preferred)
        assertEquals(30L * 60_000, found.lifetimeMs)
    }
}

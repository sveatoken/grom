// SPDX-License-Identifier: Apache-2.0
package app.grom.server.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The renewal schedule (D137).
 *
 * A session has a stated end, and the replacement has to start before it. These
 * are the two decisions the loop asks for, proven without a thread or a clock.
 */
class PublicTunnelScheduleTest {

    private val started = 1_700_000_000_000L

    @Test
    fun `a stated length is the end of the session`() {
        assertEquals(started + 60 * 60_000L, PublicTunnelSchedule.expiresAt(started, 60 * 60_000L))
        assertEquals(started + 15 * 60_000L, PublicTunnelSchedule.expiresAt(started, 15 * 60_000L))
    }

    @Test
    fun `an absent length falls back to the documented default`() {
        assertEquals(
            started + PublicTunnelSchedule.DEFAULT_SESSION_MS,
            PublicTunnelSchedule.expiresAt(started, null)
        )
        // The default is the documented free-plan hour, and the value is a
        // constant so a test can name it rather than repeat a number.
        assertEquals(60L * 60_000, PublicTunnelSchedule.DEFAULT_SESSION_MS)
    }

    @Test
    fun `a length too short to renew inside is replaced by the default`() {
        // Refreshing a 30-second session two minutes before its end would mean
        // renewing a session that has not started.
        assertEquals(
            started + PublicTunnelSchedule.DEFAULT_SESSION_MS,
            PublicTunnelSchedule.expiresAt(started, 30_000L)
        )
    }

    @Test
    fun `renewal is due before the session ends, not at the end`() {
        val expiresAt = started + 60 * 60_000L
        val renewAt = PublicTunnelSchedule.renewAt(expiresAt)
        assertTrue(renewAt < expiresAt)
        assertEquals(expiresAt - PublicTunnelSchedule.RENEW_LEAD_MS, renewAt)
        assertFalse(PublicTunnelSchedule.shouldRenew(renewAt - 1, expiresAt))
        assertTrue(PublicTunnelSchedule.shouldRenew(renewAt, expiresAt))
        assertTrue(PublicTunnelSchedule.shouldRenew(expiresAt + 10_000, expiresAt))
    }

    @Test
    fun `the lead is long enough to reconnect and short enough not to churn`() {
        assertEquals(2L * 60_000, PublicTunnelSchedule.RENEW_LEAD_MS)
    }

    @Test
    fun `a failed renewal backs off and stops doubling eventually`() {
        assertEquals(5_000L, PublicTunnelSchedule.retryDelayMs(0))
        assertEquals(10_000L, PublicTunnelSchedule.retryDelayMs(1))
        assertEquals(20_000L, PublicTunnelSchedule.retryDelayMs(2))
        assertEquals(60_000L, PublicTunnelSchedule.retryDelayMs(20))
        assertEquals(60_000L, PublicTunnelSchedule.retryDelayMs(Int.MAX_VALUE))
        // A negative count is a caller bug, not a reason to sleep forever.
        assertEquals(5_000L, PublicTunnelSchedule.retryDelayMs(-3))
    }
}

/**
 * The bounded capture (D137).
 *
 * It is the only thing between an edge's output and the parser, so its bounds
 * are worth proving: a chatty or hostile edge must not be able to grow it.
 */
class BannerCaptureTest {

    @Test
    fun `lines are split the way a terminal would split them`() {
        val capture = BannerCapture(1024)
        capture.write("one\ntwo\r\nthree".toByteArray())
        assertEquals(listOf("one", "two", "three"), capture.lines())
    }

    @Test
    fun `nothing past the cap is kept`() {
        val capture = BannerCapture(8)
        capture.write("0123456789abcdef".toByteArray())
        assertEquals(8, capture.text().length)
        assertEquals("01234567", capture.text())
    }

    @Test
    fun `a byte at a time produces the same text`() {
        val whole = BannerCapture(64)
        whole.write("https://a.example\n".toByteArray())
        val single = BannerCapture(64)
        for (byte in "https://a.example\n".toByteArray()) single.write(byte.toInt() and 0xff)
        assertEquals(whole.text(), single.text())
    }

    @Test
    fun `a utf8 sequence that lands on the cap is truncated, never crashed`() {
        val capture = BannerCapture(3)
        capture.write("ž".toByteArray())
        // Three bytes of a two-byte character: the first character is complete
        // and the rest is dropped. What matters is that nothing throws.
        assertTrue(capture.text().length <= 3)
    }

    /**
     * The capture is the channel's stdout *and* stderr, and SSH pumps those on
     * two threads. Unsynchronised, two bulk appends interleave inside the
     * builder — a line comes out as `ABAB…` instead of all `A` or all `B`, and
     * the address the edge printed is gone.
     *
     * Each payload is one `write` call, so the only thing that may separate them
     * is the monitor: with it, every line is a whole payload.
     */
    @Test
    fun `two pump threads never interleave a line`() {
        val capture = BannerCapture(1 shl 20)
        val payloads = listOf("A".repeat(50_000) + "\n", "B".repeat(50_000) + "\n")
        val start = CountDownLatch(1)
        val done = CountDownLatch(payloads.size)
        for (payload in payloads) {
            Thread {
                start.await()
                capture.write(payload.toByteArray())
                done.countDown()
            }.also { it.isDaemon = true }.start()
        }
        start.countDown()
        assertTrue("both pumps must finish", done.await(20, TimeUnit.SECONDS))

        for (line in capture.lines()) {
            if (line.isEmpty()) continue
            assertTrue(
                "a line was torn across two pumps: ${line.take(24)}…",
                line.all { it == 'A' } || line.all { it == 'B' }
            )
        }
        // Nothing lost and nothing duplicated either.
        assertEquals(100_002, capture.text().length)
    }
}

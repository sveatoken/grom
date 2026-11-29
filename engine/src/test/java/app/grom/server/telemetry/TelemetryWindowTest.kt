// SPDX-License-Identifier: Apache-2.0
package app.grom.server.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bounded device window (D120).
 *
 * It is what a real-phone test reads back: network switches, screen off, memory
 * and battery. Every entry is a kind and a number — never an address or a
 * message — and the window cannot grow without bound.
 */
class TelemetryWindowTest {

    private val now = 1_700_000_000_000L

    @Test
    fun `samples are recorded in order`() {
        val window = TelemetryWindow()
        assertTrue(window.record(SampleKind.SCREEN_OFF, atMs = now))
        assertTrue(window.record(SampleKind.MEMORY, 10_000, now + 10))
        assertTrue(window.record(SampleKind.BATTERY, 80, now + 20))
        assertEquals(3, window.size())
        assertEquals(listOf(SampleKind.SCREEN_OFF, SampleKind.MEMORY, SampleKind.BATTERY), window.recent().map { it.kind })
    }

    @Test
    fun `memory and battery need a value in range`() {
        val window = TelemetryWindow()
        assertFalse(window.record(SampleKind.MEMORY, null, now))
        assertFalse(window.record(SampleKind.MEMORY, -1, now))
        assertFalse(window.record(SampleKind.MEMORY, TelemetryWindow.MAX_MEMORY_BYTES + 1, now))
        assertFalse(window.record(SampleKind.BATTERY, 101, now))
        assertFalse(window.record(SampleKind.BATTERY, null, now))
        assertEquals(0, window.size())
    }

    @Test
    fun `an event kind ignores a value it does not define`() {
        val window = TelemetryWindow()
        assertTrue(window.record(SampleKind.NETWORK_CHANGE, 999, now))
        assertNull(window.recent().single().value)
    }

    @Test
    fun `the window is bounded by count`() {
        val window = TelemetryWindow(maxSamples = 4)
        repeat(10) { window.record(SampleKind.SCREEN_ON, atMs = now + it) }
        assertEquals(4, window.size())
    }

    @Test
    fun `the window is bounded by age`() {
        val window = TelemetryWindow(retainMs = 1_000)
        window.record(SampleKind.SCREEN_OFF, atMs = now)
        window.record(SampleKind.SCREEN_ON, atMs = now + 100)
        assertEquals(2, window.size())
        // At now+1100 the first sample is older than the window and the second
        // is exactly at the boundary, which is still inside it.
        assertEquals(1, window.prune(now + 1_100))
        assertEquals(1, window.size())
        assertEquals(SampleKind.SCREEN_ON, window.recent().single().kind)
    }

    @Test
    fun `the snapshot aggregates without exposing anything`() {
        val window = TelemetryWindow()
        window.record(SampleKind.MEMORY, 100, now)
        window.record(SampleKind.MEMORY, 300, now + 1)
        window.record(SampleKind.BATTERY, 90, now)
        window.record(SampleKind.BATTERY, 85, now + 2)
        window.record(SampleKind.NETWORK_CHANGE, atMs = now + 3)
        window.record(SampleKind.PROCESS_RESTART, atMs = now + 4)

        val snapshot = window.snapshot(now + 5)
        assertEquals(100L, snapshot["memoryMinBytes"])
        assertEquals(300L, snapshot["memoryMaxBytes"])
        assertEquals(90L, snapshot["batteryStart"])
        assertEquals(85L, snapshot["batteryEnd"])
        assertEquals(-5L, snapshot["batteryDelta"])
        assertEquals(1, snapshot["networkChanges"])
        assertEquals(1, snapshot["processRestarts"])
        assertEquals(now + 3, snapshot["lastNetworkChangeMs"])
        assertFalse(snapshot.values.any { it is String })
    }

    @Test
    fun `a battery delta needs two samples`() {
        val window = TelemetryWindow()
        window.record(SampleKind.BATTERY, 90, now)
        assertNull(window.snapshot(now + 1)["batteryDelta"])
    }

    @Test
    fun `a negative clock is refused`() {
        val window = TelemetryWindow()
        assertFalse(window.record(SampleKind.SCREEN_OFF, atMs = -1))
    }

    @Test
    fun `kind wire names round trip`() {
        SampleKind.entries.forEach { assertEquals(it, SampleKind.fromWire(it.wireName)) }
        assertNull(SampleKind.fromWire("nope"))
    }
}

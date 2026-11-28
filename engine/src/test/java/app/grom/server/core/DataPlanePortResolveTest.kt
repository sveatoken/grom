// SPDX-License-Identifier: Apache-2.0
package app.grom.server.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The data plane's port decision (D113).
 *
 * The control port started moving in D85/D89, and that was not enough: two
 * embedded servers still both asked for 47002, so the second one could never
 * bind its data plane while the control plane looked healthy. This is the same
 * matrix one plane over, and the same four rules:
 *
 *  1. an explicit port is used exactly, and a taken one is named;
 *  2. a remembered automatic choice is stable between runs;
 *  3. an automatic choice never lands on the standalone default (47002) nor on
 *     the control plane's port;
 *  4. an exhausted band is a refusal, never a quiet fallback.
 */
class DataPlanePortResolveTest {

    /** Every port is free unless a test says otherwise. */
    private val free: (Int) -> Boolean = { true }

    /** Only the documented automatic band is free. */
    private val freeInAutoRange: (Int) -> Boolean = { it in DataPlanePort.AUTO_RANGE }

    @Test
    fun `an explicit free port is used as asked`() {
        val choice = DataPlanePort.resolve(47_020, stored = 47_002, controlPort = 47_001, isFree = free)
        assertEquals(47_020, choice.port)
        assertNull(choice.refusal)
        assertTrue(choice.usable)
    }

    @Test
    fun `an explicit taken port is named, not silently replaced`() {
        val choice = DataPlanePort.resolve(
            47_020, stored = 47_002, controlPort = 47_001, isFree = { false }
        )
        assertEquals(DataPlanePort.PORT_IN_USE, choice.refusal)
        assertEquals(47_020, choice.port)
    }

    @Test
    fun `an explicit port outside the range is refused before any socket`() {
        assertEquals(
            DataPlanePort.NOT_ALLOWED,
            DataPlanePort.resolve(-1, stored = 47_002, controlPort = 47_001, isFree = free).refusal
        )
        assertEquals(
            DataPlanePort.NOT_ALLOWED,
            DataPlanePort.resolve(70_000, stored = 47_002, controlPort = 47_001, isFree = free).refusal
        )
    }

    @Test
    fun `the data plane may not take the control plane's port`() {
        val choice = DataPlanePort.resolve(
            47_001, stored = 47_002, controlPort = 47_001, isFree = free
        )
        assertEquals(DataPlanePort.PORT_CONFLICT, choice.refusal)

        // Even a remembered choice that collides is refused rather than used.
        val kept = DataPlanePort.resolve(
            null, stored = 47_001, controlPort = 47_001, isFree = free
        )
        assertEquals(DataPlanePort.PORT_CONFLICT, kept.refusal)
    }

    @Test
    fun `zero is the auto sentinel, not an invalid port`() {
        val choice = DataPlanePort.resolve(
            DataPlanePort.AUTO_PORT, stored = 47_002, controlPort = 47_001, isFree = freeInAutoRange
        )
        assertEquals(DataPlanePort.AUTO_RANGE.first, choice.port)
        assertNull(choice.refusal)
    }

    @Test
    fun `an automatic choice is remembered between runs`() {
        // The second run finds the port it chose last time still free.
        val choice = DataPlanePort.resolve(
            DataPlanePort.AUTO_PORT, stored = 47_042, controlPort = 47_001, isFree = free
        )
        assertEquals(47_042, choice.port)
    }

    @Test
    fun `an automatic choice never reuses the standalone default`() {
        // 47002 is what an installed Grom holds, so "auto" must not land there
        // even though it is stored and free.
        val choice = DataPlanePort.resolve(
            DataPlanePort.AUTO_PORT,
            stored = SuperBindPolicy.DEFAULT_PORT,
            controlPort = 47_001,
            isFree = free
        )
        assertEquals(DataPlanePort.AUTO_RANGE.first, choice.port)
    }

    @Test
    fun `an automatic choice skips the control plane's port`() {
        // The control plane already took the first slot of the scanner's walk.
        val choice = DataPlanePort.resolve(
            DataPlanePort.AUTO_PORT,
            stored = 47_002,
            controlPort = DataPlanePort.AUTO_RANGE.first,
            isFree = free
        )
        assertEquals(DataPlanePort.AUTO_RANGE.first + 1, choice.port)
    }

    @Test
    fun `a full band is a refusal, never a fallback`() {
        val choice = DataPlanePort.resolve(
            DataPlanePort.AUTO_PORT,
            stored = 47_002,
            controlPort = 47_001,
            isFree = { false }
        )
        assertEquals(DataPlanePort.PORT_IN_USE, choice.refusal)
    }

    @Test
    fun `no request keeps the stored port and probes it`() {
        assertEquals(
            47_002,
            DataPlanePort.resolve(null, stored = 47_002, controlPort = 47_001, isFree = free).port
        )
        assertEquals(
            DataPlanePort.PORT_IN_USE,
            DataPlanePort.resolve(null, stored = 47_002, controlPort = 47_001, isFree = { false })
                .refusal
        )
    }

    @Test
    fun `the automatic band avoids both the control band and the default`() {
        assertTrue(DataPlanePort.AUTO_RANGE.first > SuperBindPolicy.DEFAULT_PORT)
        assertTrue(DataPlanePort.AUTO_RANGE.last < ControlPort.AUTO_RANGE.first)
        assertTrue(SuperBindPolicy.DEFAULT_PORT !in DataPlanePort.AUTO_RANGE)
        assertTrue(BindPolicy.DEFAULT_PORT !in DataPlanePort.AUTO_RANGE)
    }

    @Test
    fun `auto is the same sentinel on both planes`() {
        assertEquals(ControlPort.AUTO_PORT, DataPlanePort.AUTO_PORT)
        assertEquals(ControlPort.PORT_IN_USE, DataPlanePort.PORT_IN_USE)
    }

    @Test
    fun `a probe on a taken loopback port is false`() {
        // A real socket, because this is the one function that decides whether
        // a host is told "free" — an injected probe cannot check it.
        java.net.ServerSocket().use { held ->
            held.reuseAddress = true
            held.bind(java.net.InetSocketAddress(BindPolicy.loopbackAddress(), 0), 1)
            val port = held.localPort
            assertTrue(
                "a port held on loopback is not free",
                !DataPlanePort.isFree(port)
            )
        }
    }

    @Test
    fun `a probe outside the port range is never free`() {
        assertTrue(!DataPlanePort.isFree(-1))
        assertTrue(!DataPlanePort.isFree(0))
        assertTrue(!DataPlanePort.isFree(70_000))
    }
}

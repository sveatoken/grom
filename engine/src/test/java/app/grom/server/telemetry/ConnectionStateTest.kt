// SPDX-License-Identifier: Apache-2.0
package app.grom.server.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The reachability state (D120).
 *
 * The matrix exists because "the server is running" and "a peer can reach it"
 * are different sentences, and the old dashboard only knew the first.
 */
class ConnectionStateTest {

    private fun decide(
        serving: Boolean?,
        bind: BindKind,
        lan: Boolean? = true,
        relay: Boolean? = false
    ): LinkState = ConnectionState.decide(serving, bind, lan, relay)

    @Test
    fun `loopback only is local, not LAN`() {
        assertEquals(LinkState.LOCAL, decide(true, BindKind.LOOPBACK))
        assertFalse(decide(true, BindKind.LOOPBACK).isReachable())
    }

    @Test
    fun `a network bind with a live network is LAN`() {
        assertEquals(LinkState.LAN, decide(true, BindKind.LAN, lan = true))
        assertTrue(decide(true, BindKind.LAN, lan = true).isReachable())
        assertEquals(LinkState.LAN, decide(true, BindKind.PUBLIC, lan = true))
    }

    @Test
    fun `a network bind on a network the phone lost is offline, not LAN`() {
        // This is the D114 case: the socket is up but the address is gone.
        assertEquals(LinkState.OFFLINE, decide(true, BindKind.LAN, lan = false))
    }

    @Test
    fun `an unmeasured network is unknown, never LAN`() {
        assertEquals(LinkState.UNKNOWN, decide(true, BindKind.LAN, lan = null))
    }

    @Test
    fun `a live relay makes the server reachable from anywhere`() {
        assertEquals(LinkState.RELAY, decide(true, BindKind.LOOPBACK, relay = true))
        assertEquals(LinkState.RELAY, decide(false, BindKind.NONE, relay = true))
        assertTrue(decide(true, BindKind.LOOPBACK, relay = true).isReachable())
    }

    @Test
    fun `no server and no relay is offline`() {
        assertEquals(LinkState.OFFLINE, decide(false, BindKind.NONE, relay = false))
    }

    @Test
    fun `nothing measured is unknown`() {
        assertEquals(LinkState.UNKNOWN, decide(null, BindKind.NONE, relay = null))
        assertEquals(LinkState.UNKNOWN, decide(false, BindKind.NONE, relay = null))
    }

    @Test
    fun `the status projection is a state and a boolean, no address`() {
        val json = ConnectionState.toJson(LinkState.LAN)
        assertEquals("lan", json["state"])
        assertEquals(true, json["reachable"])
        assertEquals(2, json.size)
    }

    @Test
    fun `wire names round trip`() {
        LinkState.entries.forEach { assertEquals(it, LinkState.fromWire(it.wireName)) }
        assertEquals(null, LinkState.fromWire("typo"))
    }
}

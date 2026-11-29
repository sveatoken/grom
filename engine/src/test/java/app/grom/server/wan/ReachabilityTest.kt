// SPDX-License-Identifier: Apache-2.0
package app.grom.server.wan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The route decision (D117).
 *
 * A wrong "direct" costs a timeout on every call, so the matrix is stated
 * exhaustively: direct needs a public side, punch needs two cone NATs or a
 * confirmed datagram, and everything unmeasured falls to the relay.
 */
class ReachabilityTest {

    private fun decide(
        local: NatType,
        remote: NatType? = NatType.CONE,
        endpoint: Boolean = true,
        punched: Boolean = false,
        relay: Boolean = true
    ): ReachabilityPlan = Reachability.decide(local, remote, endpoint, punched, relay)

    @Test
    fun `a public side is a direct dial`() {
        val plan = decide(NatType.OPEN, NatType.SYMMETRIC)
        assertEquals(Path.DIRECT, plan.path)
        assertEquals(ReachabilityReason.PUBLIC_ENDPOINT, plan.reason)
        assertTrue(plan.isDirect())
    }

    @Test
    fun `a remote public side is also direct`() {
        assertEquals(Path.DIRECT, decide(NatType.CONE, NatType.OPEN).path)
    }

    @Test
    fun `two cone nats punch`() {
        val plan = decide(NatType.CONE, NatType.CONE)
        assertEquals(Path.HOLE_PUNCH, plan.path)
        assertEquals(ReachabilityReason.CONE_BOTH, plan.reason)
    }

    @Test
    fun `a confirmed datagram outranks every nat guess`() {
        val plan = decide(NatType.SYMMETRIC, NatType.SYMMETRIC, punched = true)
        assertEquals(Path.HOLE_PUNCH, plan.path)
        assertEquals(ReachabilityReason.PUNCH_CONFIRMED, plan.reason)
    }

    @Test
    fun `a symmetric side falls back to the relay`() {
        val plan = decide(NatType.SYMMETRIC, NatType.CONE)
        assertEquals(Path.RELAY, plan.path)
        assertEquals(ReachabilityReason.SYMMETRIC_NAT, plan.reason)
        assertTrue(plan.needsRelay())
    }

    @Test
    fun `an unmeasured nat is never called direct or punchable`() {
        assertEquals(Path.RELAY, decide(NatType.UNKNOWN, NatType.CONE).path)
        assertEquals(Path.RELAY, decide(NatType.CONE, null).path)
        assertEquals(
            ReachabilityReason.NAT_UNKNOWN,
            decide(NatType.UNKNOWN, NatType.CONE).reason
        )
    }

    @Test
    fun `no endpoint means relay, or none when there is no relay`() {
        assertEquals(Path.RELAY, decide(NatType.CONE, NatType.CONE, endpoint = false).path)
        val none = decide(NatType.CONE, NatType.CONE, endpoint = false, relay = false)
        assertEquals(Path.NONE, none.path)
        assertEquals(ReachabilityReason.NO_PEER_ENDPOINT, none.reason)
        assertFalse(none.isDirect())
        assertFalse(none.needsRelay())
    }

    @Test
    fun `a symmetric side with no relay is none, not a hopeful punch`() {
        val plan = decide(NatType.SYMMETRIC, NatType.CONE, relay = false)
        assertEquals(Path.NONE, plan.path)
        assertEquals(ReachabilityReason.SYMMETRIC_NAT, plan.reason)
    }

    @Test
    fun `the json is a path and a reason, nothing else`() {
        val json = decide(NatType.CONE, NatType.CONE).toJson()
        assertEquals("hole_punch", json["path"])
        assertEquals("cone_both", json["reason"])
        assertEquals(2, json.size)
    }
}

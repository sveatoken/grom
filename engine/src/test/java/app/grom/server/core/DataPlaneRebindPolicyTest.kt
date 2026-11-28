// SPDX-License-Identifier: Apache-2.0
package app.grom.server.core

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The decision behind `ServerRuntime.refreshDataPlane()` (D114).
 *
 * The callback itself is Android and cannot run here. What can, and what
 * actually needs holding, is the rule: a network change may rebuild the data
 * plane in exactly one combination of its two inputs. Everything else — a
 * stopped plane, a healthy address, an unreadable interface list — must be left
 * alone, because the cost of being wrong is tearing down a server that works.
 */
class DataPlaneRebindPolicyTest {

    @Test
    fun aServingPlaneOnAVanishedAddressIsRebuilt() {
        assertEquals(
            RebindDecision.REBIND,
            DataPlaneRebindPolicy.decide(serving = true, freshness = BindFreshness.STALE)
        )
    }

    @Test
    fun aServingPlaneOnAHealthyAddressIsLeftAlone() {
        assertEquals(
            RebindDecision.HOLD,
            DataPlaneRebindPolicy.decide(serving = true, freshness = BindFreshness.FRESH)
        )
    }

    @Test
    fun anUnmeasuredAddressNeverMovesAHealthyPlane() {
        // The interfaces could not be read. "Not measured" is not "gone".
        assertEquals(
            RebindDecision.HOLD,
            DataPlaneRebindPolicy.decide(serving = true, freshness = BindFreshness.UNKNOWN)
        )
    }

    @Test
    fun aStoppedOrDisabledPlaneIsNeverBoundForIt() {
        // Nothing listens, so nothing can be stale. Binding here would create
        // the listener nobody asked for — the same refusal as SERVER_STOPPED.
        for (freshness in BindFreshness.values()) {
            assertEquals(
                "serving=false, $freshness",
                RebindDecision.HOLD,
                DataPlaneRebindPolicy.decide(serving = false, freshness = freshness)
            )
        }
    }

    @Test
    fun everyCombinationIsDecidedAndOnlyOneRebinds() {
        val rebinding = BindFreshness.values().map { freshness ->
            DataPlaneRebindPolicy.decide(serving = true, freshness = freshness)
        }.count { it == RebindDecision.REBIND }
        assertEquals(1, rebinding)
    }
}

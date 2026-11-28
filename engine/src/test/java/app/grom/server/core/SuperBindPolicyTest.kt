// SPDX-License-Identifier: Apache-2.0
package app.grom.server.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class SuperBindPolicyTest {

    private fun address(value: String): InetAddress = InetAddress.getByName(value)

    @Test
    fun loopbackResolvesToLoopback() {
        val resolved = SuperBindPolicy.resolve(BindMode.LOOPBACK, emptyList())
        assertTrue(resolved is BindResolution.Bound)
        assertTrue((resolved as BindResolution.Bound).address.isLoopbackAddress)
        assertEquals("127.0.0.1", resolved.display)
    }

    @Test
    fun lanPrefersThePrivateAddressOverLinkLocalAndPublic() {
        val candidates = listOf(
            address("127.0.0.1"),
            address("169.254.10.20"),
            address("8.8.8.8"),
            address("192.168.1.50")
        )
        val resolved = SuperBindPolicy.resolve(BindMode.LAN, candidates)
        assertTrue(resolved is BindResolution.Bound)
        assertEquals("192.168.1.50", (resolved as BindResolution.Bound).display)
    }

    @Test
    fun lanFallsBackToAnyNonLoopbackIpv4() {
        val resolved = SuperBindPolicy.resolve(BindMode.LAN, listOf(address("8.8.8.8")))
        assertTrue(resolved is BindResolution.Bound)
        assertEquals("8.8.8.8", (resolved as BindResolution.Bound).display)
    }

    @Test
    fun lanWithoutAnAddressIsRejectedNotSilentlyDowngraded() {
        val resolved = SuperBindPolicy.resolve(
            BindMode.LAN,
            listOf(address("127.0.0.1"), address("169.254.1.1"))
        )
        assertTrue(resolved is BindResolution.Rejected)
        assertEquals("NO_LAN_ADDRESS", (resolved as BindResolution.Rejected).code)
    }

    @Test
    fun publicResolvesToTheWildcardAddress() {
        val resolved = SuperBindPolicy.resolve(BindMode.PUBLIC, emptyList())
        assertTrue(resolved is BindResolution.Bound)
        val bound = resolved as BindResolution.Bound
        assertTrue(bound.address.isAnyLocalAddress)
        assertTrue(SuperBindPolicy.isWildcard(bound.address))
    }

    @Test
    fun describeNeverReportsARejectedBindAsBound() {
        assertEquals(
            "192.168.1.50:47002",
            SuperBindPolicy.describe(
                BindResolution.Bound(address("192.168.1.50"), "192.168.1.50"),
                47_002
            )
        )
        assertEquals(
            "not bound (NO_LAN_ADDRESS)",
            SuperBindPolicy.describe(BindResolution.Rejected("NO_LAN_ADDRESS", "x"), 47_002)
        )
    }

    // ------------------------------------------- D114: is the bound address stale

    private fun bound(value: String) =
        BindResolution.Bound(address(value), value)

    @Test
    fun aLoopbackBindIsNeverStaleBecauseLoopbackIsAlwaysAssigned() {
        assertEquals(
            BindFreshness.FRESH,
            SuperBindPolicy.isStale(bound("127.0.0.1"), emptyList())
        )
        // Even with the enumeration entirely unavailable: loopback cannot leave.
        assertEquals(
            BindFreshness.FRESH,
            SuperBindPolicy.isStale(bound("127.0.0.1"), null)
        )
    }

    @Test
    fun aWildcardBindIsNeverStaleBecauseItFollowsTheInterfaces() {
        assertEquals(
            BindFreshness.FRESH,
            SuperBindPolicy.isStale(bound("0.0.0.0"), emptyList())
        )
        assertEquals(
            BindFreshness.FRESH,
            SuperBindPolicy.isStale(bound("0.0.0.0"), null)
        )
    }

    @Test
    fun aLanAddressThatIsStillAssignedIsFresh() {
        assertEquals(
            BindFreshness.FRESH,
            SuperBindPolicy.isStale(
                bound("192.168.1.50"),
                listOf(address("127.0.0.1"), address("192.168.1.50"))
            )
        )
    }

    @Test
    fun aLanAddressThatLeftTheDeviceIsStale() {
        // The phone moved to another network: the socket still exists, the
        // address does not. This is the whole point of D114.
        assertEquals(
            BindFreshness.STALE,
            SuperBindPolicy.isStale(
                bound("192.168.1.50"),
                listOf(address("127.0.0.1"), address("10.0.0.7"))
            )
        )
        assertEquals(
            BindFreshness.STALE,
            SuperBindPolicy.isStale(
                BindResolution.Bound(address("192.168.1.50"), "192.168.1.50"),
                emptyList()
            )
        )
    }

    @Test
    fun anUnreadableInterfaceListIsUnknownNotStale() {
        // A locked-down ROM refuses enumeration. "I could not look" must never
        // become "your server is broken" — that would rebind a healthy plane.
        assertEquals(
            BindFreshness.UNKNOWN,
            SuperBindPolicy.isStale(bound("192.168.1.50"), null)
        )
    }

    @Test
    fun aRefusedOrAbsentBindHasNothingToBeStale() {
        assertEquals(
            BindFreshness.UNKNOWN,
            SuperBindPolicy.isStale(
                BindResolution.Rejected("NO_LAN_ADDRESS", "x"),
                listOf(address("192.168.1.50"))
            )
        )
        assertEquals(
            BindFreshness.UNKNOWN,
            SuperBindPolicy.isStale(null as java.net.InetAddress?, listOf(address("192.168.1.50")))
        )
    }

    @Test
    fun theAddressFormAndTheResolutionFormAgree() {
        val candidate = address("192.168.1.50")
        val current = listOf(address("192.168.1.50"))
        assertEquals(
            SuperBindPolicy.isStale(bound("192.168.1.50"), current),
            SuperBindPolicy.isStale(candidate, current)
        )
        assertEquals(
            SuperBindPolicy.isStale(bound("10.9.9.9"), current),
            SuperBindPolicy.isStale(address("10.9.9.9"), current)
        )
    }

    @Test
    fun theEnumerationKeepsNotMeasuredApartFromTheList() {
        // Whatever this host has, the two entry points must agree: the list
        // form collapses a failure, the nullable form does not.
        val nullable = SuperBindPolicy.localAddressesOrNull()
        assertEquals(SuperBindPolicy.localAddresses(), nullable ?: emptyList<InetAddress>())
    }
}

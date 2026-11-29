// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * When the server may keep the CPU awake (D130).
 *
 * The lock exists for hosted programs and for nothing else, and every window is
 * short enough that a leak costs minutes rather than a night.
 */
class AppPowerPolicyTest {

    @Test
    fun `nothing hosted means nothing held`() {
        assertFalse(AppPowerPolicy.shouldHold(0))
    }

    @Test
    fun `one running program is the whole reason`() {
        assertTrue(AppPowerPolicy.shouldHold(1))
        assertTrue(AppPowerPolicy.shouldHold(4))
    }

    @Test
    fun `a fresh window is not renewed`() {
        assertFalse(AppPowerPolicy.shouldRenew(heldSinceMs = 0, nowMs = 1_000))
        assertFalse(AppPowerPolicy.shouldRenew(heldSinceMs = 0, nowMs = AppPowerPolicy.RENEW_BEFORE_MS - 1))
    }

    @Test
    fun `the window is renewed before it closes`() {
        assertTrue(
            AppPowerPolicy.shouldRenew(
                heldSinceMs = 0,
                nowMs = AppPowerPolicy.MAX_HOLD_MS - AppPowerPolicy.RENEW_BEFORE_MS
            )
        )
        assertTrue(AppPowerPolicy.shouldRenew(heldSinceMs = 0, nowMs = AppPowerPolicy.MAX_HOLD_MS))
    }

    @Test
    fun `the lock is bounded`() {
        assertTrue("a window longer than an hour is a battery bug", AppPowerPolicy.MAX_HOLD_MS <= 3_600_000L)
        assertTrue("renewing later than the window would drop it", AppPowerPolicy.RENEW_BEFORE_MS < AppPowerPolicy.MAX_HOLD_MS)
    }
}

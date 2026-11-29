// SPDX-License-Identifier: Apache-2.0
package app.grom.server.embed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The notification's two buttons, as a decision (D116).
 *
 * The point of these tests is not that `Stop` stops. It is that **nothing else
 * does**: a stop is the destructive answer, so an intent whose action is absent,
 * foreign, or merely similar must never reach it. Each case below is a way a
 * caller could get that wrong with a prefix match or a fallback branch.
 */
class NotificationActionTest {

    @Test
    fun `the stop action stops`() {
        assertEquals(NotificationAction.Command.STOP, NotificationAction.decide(NotificationAction.ACTION_STOP))
    }

    @Test
    fun `the restart action restarts`() {
        assertEquals(
            NotificationAction.Command.RESTART,
            NotificationAction.decide(NotificationAction.ACTION_RESTART)
        )
    }

    @Test
    fun `an intent with no action does nothing`() {
        assertEquals(NotificationAction.Command.IGNORE_NONE, NotificationAction.decide(null))
    }

    @Test
    fun `a foreign action does nothing`() {
        assertEquals(
            NotificationAction.Command.IGNORE_UNKNOWN,
            NotificationAction.decide("android.intent.action.SOMETHING_ELSE")
        )
    }

    @Test
    fun `a lookalike is not a stop`() {
        // Prefix and suffix matches are the classic way a destructive branch is
        // reached by accident; neither is a stop here.
        val lookalikes = listOf(
            NotificationAction.ACTION_STOP + "_X",
            NotificationAction.ACTION_STOP.dropLast(1),
            NotificationAction.ACTION_STOP.lowercase(),
            "app.grom.server.action.NOTIFICATION_STOPPED",
            "prefix." + NotificationAction.ACTION_STOP,
            " "
        )
        for (action in lookalikes) {
            assertEquals(
                "a lookalike reached a command: $action",
                NotificationAction.Command.IGNORE_UNKNOWN,
                NotificationAction.decide(action)
            )
        }
    }

    @Test
    fun `an empty action does nothing`() {
        assertEquals(NotificationAction.Command.IGNORE_UNKNOWN, NotificationAction.decide(""))
    }

    @Test
    fun `only the two issued actions are issued`() {
        assertTrue(NotificationAction.isIssued(NotificationAction.ACTION_STOP))
        assertTrue(NotificationAction.isIssued(NotificationAction.ACTION_RESTART))
        assertFalse(NotificationAction.isIssued(null))
        assertFalse(NotificationAction.isIssued(""))
        assertFalse(NotificationAction.isIssued("app.grom.server.action.OTHER"))
    }

    @Test
    fun `the two actions are distinct and in the app namespace`() {
        assertFalse(NotificationAction.ACTION_STOP == NotificationAction.ACTION_RESTART)
        assertTrue(NotificationAction.ACTION_STOP.startsWith("app.grom."))
        assertTrue(NotificationAction.ACTION_RESTART.startsWith("app.grom."))
    }
}

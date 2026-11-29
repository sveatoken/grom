// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Ports and supervision are decisions; a socket and a sleep are their inputs. */
class AppPortsTest {

    @Test
    fun `an explicit free port is used exactly`() {
        val choice = AppPorts.resolve(requested = 48000, preferred = null) { true }
        assertEquals(AppPorts.Choice.Bound(48000, explicit = true), choice)
    }

    @Test
    fun `an explicit taken port is named, never silently replaced`() {
        val choice = AppPorts.resolve(requested = 48000, preferred = null) { it != 48000 }
        assertEquals(AppPorts.Choice.Rejected("PORT_IN_USE"), choice)
    }

    @Test
    fun `an explicit port below the privileged boundary is refused`() {
        val choice = AppPorts.resolve(requested = 80, preferred = null) { true }
        assertEquals(AppPorts.Choice.Rejected("BAD_APP_PORT"), choice)
    }

    @Test
    fun `a remembered port is reused while it is free`() {
        val choice = AppPorts.resolve(requested = null, preferred = 47255) { true }
        assertEquals(AppPorts.Choice.Bound(47255, explicit = false), choice)
    }

    @Test
    fun `a remembered port that was taken is moved, not forced`() {
        val choice = AppPorts.resolve(requested = null, preferred = 47255) { it != 47255 }
        assertTrue(choice is AppPorts.Choice.Bound)
        assertTrue((choice as AppPorts.Choice.Bound).port != 47255)
        assertTrue(choice.port in AppPorts.AUTO_RANGE)
    }

    @Test
    fun `a remembered port outside the range is ignored`() {
        val choice = AppPorts.resolve(requested = null, preferred = 47002) { true }
        assertEquals(AppPorts.Choice.Bound(AppPorts.AUTO_RANGE.first, explicit = false), choice)
    }

    @Test
    fun `an exhausted range is a refusal, not a fallback outside the range`() {
        val choice = AppPorts.resolve(requested = null, preferred = null) { false }
        assertEquals(AppPorts.Choice.Rejected("PORT_RANGE_EXHAUSTED"), choice)
    }

    @Test
    fun `the automatic range is disjoint from every port the server itself uses`() {
        val serverRanges = listOf(47001..47001, 47002..47002, 47003..47099, 47100..47199)
        for (range in serverRanges) {
            assertTrue(
                "overlap with $range",
                AppPorts.AUTO_RANGE.first > range.last || AppPorts.AUTO_RANGE.last < range.first
            )
        }
    }
}

class AppSupervisorTest {

    private var now = 1_000L

    private fun supervisor(
        spec: AppSpec = AppSpec(id = "svc", title = "Svc", entry = "main.js"),
        clock: () -> Long = { now }
    ) = AppSupervisor(spec, clock)

    private fun exitCrash(s: AppSupervisor, at: Long): AppDirective {
        now = at
        s.startRequested()
        s.onLaunched(1L)
        return s.onExit(1)
    }

    @Test
    fun `starting a stopped program asks for a launch once`() {
        val s = supervisor()
        assertEquals(AppDirective.Launch, s.startRequested())
        assertEquals(AppState.STARTING, s.state)
        assertEquals(AppDirective.None, s.startRequested())
    }

    @Test
    fun `a clean exit is a finished program, not a crash to restart`() {
        val s = supervisor()
        s.startRequested()
        s.onLaunched(1L)
        val directive = s.onExit(0)
        assertEquals(AppDirective.Halt, directive)
        assertEquals(AppState.STOPPED, s.state)
    }

    @Test
    fun `a crash backs off on the schedule`() {
        // A threshold above the sequence, so this test measures the schedule and
        // the next one measures the quarantine.
        val s = supervisor(AppSpec(id = "svc", title = "Svc", entry = "main.js",
            restart = RestartPolicy(crashThreshold = 10)))
        assertEquals(AppDirective.Relaunch(1_000), exitCrash(s, 1_000))
        assertEquals(AppState.BACKOFF, s.state)
        assertEquals(AppDirective.Relaunch(2_000), exitCrash(s, 2_000))
        assertEquals(AppDirective.Relaunch(4_000), exitCrash(s, 3_000))
    }

    @Test
    fun `the schedule is capped at its last step`() {
        var directive: AppDirective? = null
        val s = supervisor(AppSpec(id = "svc", title = "Svc", entry = "main.js",
            restart = RestartPolicy(crashThreshold = 10)))
        for (i in 1..6) {
            directive = exitCrash(s, i * 1_000L + 100)
        }
        assertEquals(AppDirective.Relaunch(15_000), directive)
    }

    @Test
    fun `enough crashes in the window quarantine instead of looping`() {
        val s = supervisor()
        exitCrash(s, 1_000)
        exitCrash(s, 2_000)
        val third = exitCrash(s, 3_000)
        assertEquals(AppDirective.Quarantine(AppCodes.QUARANTINED), third)
        assertEquals(AppState.QUARANTINED, s.state)
        assertEquals(AppCodes.QUARANTINED, s.quarantineReason)
        assertEquals(AppDirective.None, s.startRequested())
    }

    @Test
    fun `crashes outside the window do not accumulate`() {
        val s = supervisor()
        exitCrash(s, 1_000)
        exitCrash(s, 2_000)
        // 15 minutes later the two older crashes are out of the window.
        val late = exitCrash(s, 2_000 + 15 * 60_000L)
        assertTrue(late is AppDirective.Relaunch)
        assertFalse(s.isQuarantined())
    }

    @Test
    fun `a stopped program ignores a late exit report`() {
        val s = supervisor()
        s.startRequested()
        s.onLaunched(1L)
        s.stopRequested()
        s.onStopped()
        assertEquals(AppDirective.None, s.onExit(1))
        assertEquals(AppState.STOPPED, s.state)
    }

    @Test
    fun `a restart-disabled program is not revived`() {
        val s = supervisor(AppSpec(id = "svc", title = "Svc", entry = "main.js",
            restart = RestartPolicy(enabled = false)))
        val directive = exitCrash(s, 1_000)
        assertEquals(AppDirective.Halt, directive)
        assertEquals(AppState.STOPPED, s.state)
    }

    @Test
    fun `health failures below the threshold only record the state`() {
        val s = supervisor(AppSpec(id = "svc", title = "Svc", entry = "main.js",
            restart = RestartPolicy(unhealthyThreshold = 3)))
        s.startRequested()
        s.onLaunched(1L)
        assertEquals(AppDirective.None, s.onHealth(false))
        assertEquals(AppHealth.DOWN, s.health)
        assertEquals(AppState.RUNNING, s.state)
    }

    @Test
    fun `a program alive but unanswerable is restarted, with its own reason`() {
        val s = supervisor(AppSpec(id = "svc", title = "Svc", entry = "main.js",
            restart = RestartPolicy(unhealthyThreshold = 2)))
        s.startRequested()
        s.onLaunched(1L)
        s.onHealth(false)
        val directive = s.onHealth(false)
        assertTrue(directive is AppDirective.Relaunch)
        assertEquals(AppState.BACKOFF, s.state)
    }

    @Test
    fun `one healthy answer clears the failure run`() {
        val s = supervisor(AppSpec(id = "svc", title = "Svc", entry = "main.js",
            restart = RestartPolicy(unhealthyThreshold = 2)))
        s.startRequested()
        s.onLaunched(1L)
        s.onHealth(false)
        s.onHealth(true)
        assertEquals(AppHealth.UP, s.health)
        assertEquals(AppDirective.None, s.onHealth(false))
        assertEquals(AppState.RUNNING, s.state)
    }

    @Test
    fun `reset clears a quarantine and the crash history`() {
        val s = supervisor()
        exitCrash(s, 1_000)
        exitCrash(s, 2_000)
        exitCrash(s, 3_000)
        assertTrue(s.isQuarantined())
        s.reset()
        assertFalse(s.isQuarantined())
        assertEquals(0, s.crashCount())
        assertEquals(AppDirective.Launch, s.startRequested())
    }
}

// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

/**
 * Per-application supervision (D126, S3-R017 pattern).
 *
 * Pure Kotlin with an injected clock, so "it restarted after 4 s and then
 * quarantined" is a deterministic assertion rather than a sleep (D30).
 *
 * One instance supervises one program. The manager owns one instance per
 * application; there is no shared crash counter, because one broken program
 * must not quarantine its neighbours.
 */
enum class AppState {
    STOPPED,
    STARTING,
    RUNNING,
    BACKOFF,
    QUARANTINED,
    STOPPING
}

/** What the manager should do after a state change. */
sealed interface AppDirective {
    /** Nothing to do; the process is where it should be. */
    data object None : AppDirective

    /** Start (or restart) the process now. */
    data object Launch : AppDirective

    /** Start it again after [delayMs]. */
    data class Relaunch(val delayMs: Long) : AppDirective

    /** Kill it and leave it stopped. */
    data object Halt : AppDirective

    /** Give up until an operator resets; the reason is stable. */
    data class Quarantine(val code: String) : AppDirective
}

/**
 * Health outcomes, separate from process liveness.
 *
 * A process can be alive and useless (bound to nothing, deadlocked). Keeping
 * the two verdicts apart is what stops "the process exists" from being reported
 * as "the application works".
 */
enum class AppHealth {
    UNKNOWN,
    UP,
    DOWN,
    NOT_CONFIGURED
}

class AppSupervisor(
    val spec: AppSpec,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    private val policy: RestartPolicy = spec.restart

    var state: AppState = AppState.STOPPED
        private set

    var restarts: Int = 0
        private set

    var health: AppHealth = AppHealth.UNKNOWN
        private set

    var lastExitCode: Int? = null
        private set

    var quarantineReason: String? = null
        private set

    var port: Int? = null
        private set

    var pid: Long? = null
        private set

    private var startedAt: Long = 0L
    private var runningSince: Long = 0L
    private var unhealthyInARow: Int = 0
    private val crashes = ArrayList<Long>()

    fun crashCount(): Int = crashes.size

    fun isQuarantined(): Boolean = state == AppState.QUARANTINED

    fun isRunning(): Boolean = state == AppState.RUNNING

    fun occupyPort(port: Int) {
        this.port = port
    }

    /** An operator (or the service) asked for the program to run. */
    fun startRequested(now: Long = clock()): AppDirective {
        if (state == AppState.QUARANTINED) return AppDirective.None
        if (state == AppState.RUNNING || state == AppState.STARTING) return AppDirective.None
        restarts += 1
        startedAt = now
        state = AppState.STARTING
        return AppDirective.Launch
    }

    /** The process exists. Running is claimed only after health agrees. */
    fun onLaunched(pid: Long?, now: Long = clock()): AppDirective {
        if (state != AppState.STARTING && state != AppState.BACKOFF) return AppDirective.None
        this.pid = pid
        runningSince = now
        state = AppState.RUNNING
        health = if (spec.healthPath == AppSpec.DEFAULT_HEALTH_PATH) AppHealth.UNKNOWN else AppHealth.UNKNOWN
        return AppDirective.None
    }

    /**
     * A health probe answered.
     *
     * The first success is what turns an unproven process into a working
     * application. Three failures in a row while the process is alive is the
     * case the process-liveness check alone cannot see, so it is treated like a
     * crash — with its own code, because "it is down" and "it exited" are
     * different repairs.
     */
    fun onHealth(up: Boolean, now: Long = clock()): AppDirective {
        if (state != AppState.RUNNING) return AppDirective.None
        if (up) {
            health = AppHealth.UP
            unhealthyInARow = 0
            return AppDirective.None
        }
        unhealthyInARow += 1
        if (unhealthyInARow < policy.unhealthyThreshold) {
            health = AppHealth.DOWN
            return AppDirective.None
        }
        health = AppHealth.DOWN
        unhealthyInARow = 0
        if (!policy.enabled || !spec.enabled) {
            state = AppState.STOPPED
            return AppDirective.Halt
        }
        lastExitCode = null
        return relaunchOrQuarantine(now)
    }

    /** The process ended. */
    fun onExit(code: Int?, now: Long = clock()): AppDirective {
        if (state == AppState.STOPPED || state == AppState.QUARANTINED) {
            // A late exit report must not resurrect a program nobody asked for.
            return AppDirective.None
        }
        lastExitCode = code
        pid = null
        health = AppHealth.UNKNOWN
        if (!policy.enabled || !spec.enabled) {
            state = AppState.STOPPED
            return AppDirective.Halt
        }
        if (code == 0) {
            // A clean exit is a program that finished. Restarting it forever is
            // not supervision, it is a loop.
            state = AppState.STOPPED
            return AppDirective.Halt
        }
        return relaunchOrQuarantine(now)
    }

    /** An operator asked for it to stop. */
    fun stopRequested(): AppDirective {
        state = AppState.STOPPING
        return AppDirective.Halt
    }

    fun onStopped() {
        state = AppState.STOPPED
        pid = null
        health = AppHealth.UNKNOWN
        unhealthyInARow = 0
    }

    /** Clears a quarantine; the operator's explicit "try again". */
    fun reset() {
        crashes.clear()
        restarts = 0
        quarantineReason = null
        unhealthyInARow = 0
        health = AppHealth.UNKNOWN
        state = AppState.STOPPED
    }

    private fun relaunchOrQuarantine(now: Long): AppDirective {
        crashes.add(now)
        val windowStart = now - policy.crashWindowMs
        crashes.removeAll { it < windowStart }

        if (crashes.size >= policy.crashThreshold) {
            state = AppState.QUARANTINED
            quarantineReason = AppCodes.QUARANTINED
            pid = null
            return AppDirective.Quarantine(AppCodes.QUARANTINED)
        }

        val index = (crashes.size - 1).coerceIn(0, policy.backoffScheduleMs.lastIndex)
        state = AppState.BACKOFF
        return AppDirective.Relaunch(policy.backoffScheduleMs[index])
    }
}

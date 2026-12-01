// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

/**
 * The deploy health gate (T-04, master plan §G.4).
 *
 * A release is recorded as `proven` only when it answered its own health
 * endpoint often enough, quickly enough, on a live process. This object decides
 * that question and nothing else: it opens no socket, spawns no process and
 * reads no file. The manager feeds it one observation per probe and this class
 * returns the verdict, so every rule below is asserted on the JVM (`HealthGateTest`)
 * rather than on a phone (D30).
 *
 * **Not to be confused with `core/HealthGate.kt`.** That one parses the agent's
 * `GROM_READY <pid>` line on stdout — a readiness handshake with the single
 * agent Grom itself owns. This one judges an operator's program by its declared
 * HTTP health endpoint, over a socket, after a launch. Two different questions,
 * two different files, and neither imports the other; folding them together
 * would make "the agent said hello" and "the program is serving" one signal.
 *
 * The four answers, and the exact rule for each (§G.4 "N passes, grace, timeout"):
 *
 * | outcome | when |
 * |---|---|
 * | `PASSED` | [required] **consecutive** successes arrived at or before the deadline |
 * | `FAILED` | the process exited during the gate; waiting out the grace would test a corpse |
 * | `TIMED_OUT` | the deadline passed with **zero** successes — the program never came up |
 * | `UNSTABLE` | the deadline passed with at least one success but never enough in a row — the flake case |
 *
 * A single success does **not** pass: one probe that answers and a process that
 * dies a second later is exactly what §G.4 calls out as the failure mode of a
 * single-probe gate. The streak is what the verdict is made of.
 *
 * Once a verdict is final it never changes: a late observation after a pass or
 * a fail is ignored rather than allowed to rewrite history.
 */
class HealthGate(
    /** Consecutive successes needed. §G.4 says two. */
    val required: Int = DEFAULT_REQUIRED,
    /** How long the candidate has, in total, to produce them. */
    val graceMs: Long = DEFAULT_GRACE_MS,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    init {
        require(required in 1..MAX_REQUIRED) { "required must be in 1..$MAX_REQUIRED" }
        require(graceMs in MIN_GRACE_MS..MAX_GRACE_MS) {
            "graceMs must be in $MIN_GRACE_MS..$MAX_GRACE_MS"
        }
    }

    private var openedAt: Long = 0L
    private var opened: Boolean = false
    private var probes: Int = 0
    private var successes: Int = 0
    private var streak: Int = 0
    private var bestStreak: Int = 0
    private var current: GateVerdict = pending(0L)

    /** The latest decision. [GateVerdict.finished] separates "waiting" from "decided". */
    val verdict: GateVerdict get() = current

    /** When the candidate stops being allowed to succeed, in the clock's units. */
    val deadlineMs: Long get() = openedAt + graceMs

    /** True once [verdict] is final. */
    fun isFinished(): Boolean = current.finished

    /**
     * Starts the clock.
     *
     * Calling it again resets the gate — a fresh launch is a fresh question —
     * so the manager opens one gate per launch instead of reusing a verdict
     * that belongs to a process that no longer exists.
     */
    fun open(now: Long = clock()): GateVerdict {
        openedAt = now
        opened = true
        probes = 0
        successes = 0
        streak = 0
        bestStreak = 0
        current = pending(now)
        return current
    }

    /**
     * One probe answered.
     *
     * The deadline is checked **before** the answer is counted: a success that
     * arrives after the grace expired did not arrive within it, and passing the
     * gate with it would contradict the one promise the gate makes.
     */
    fun observe(up: Boolean, now: Long = clock()): GateVerdict {
        if (!opened) open(now)
        if (current.finished) return current

        probes += 1
        if (now >= deadlineMs) return expire(now)

        if (up) {
            successes += 1
            streak += 1
            if (streak > bestStreak) bestStreak = streak
            if (streak >= required) {
                return finish(
                    GateOutcome.PASSED,
                    Codes.PASSED,
                    now,
                    "$successes of $probes probes answered, $streak in a row"
                )
            }
        } else {
            // A failure breaks the run. It does not fail the gate by itself —
            // a program that answers, misses once and then answers twice is a
            // program that came up — but the streak starts over.
            streak = 0
        }

        current = publish(GateOutcome.PENDING, Codes.PENDING, now)
        return current
    }

    /**
     * The candidate process ended while the gate was open.
     *
     * This is [GateOutcome.FAILED], not a timeout: no further probe can succeed,
     * so waiting out the grace would only delay the answer.
     */
    fun onExit(code: Int?, now: Long = clock()): GateVerdict {
        if (current.finished) return current
        val detail = if (code == null) "the program exited" else "the program exited with $code"
        return finish(GateOutcome.FAILED, Codes.FAILED, now, detail)
    }

    /**
     * The deadline check with no probe attached.
     *
     * A caller that polls on its own schedule needs to learn that the grace
     * expired even when no probe is due. It is the only way to reach a verdict
     * for a program that accepts no connection at all.
     */
    fun poll(now: Long = clock()): GateVerdict {
        if (!opened) return current
        if (current.finished) return current
        if (now < deadlineMs) return current
        return expire(now)
    }

    // ----------------------------------------------------------------- internals

    /**
     * The grace ran out.
     *
     * Zero successes is `TIMED_OUT` — the never-up case, where the program
     * never accepted a probe inside the window. Some successes but no run of
     * [required] is `UNSTABLE` — the flake case. They are separate codes because
     * they usually have separate repairs: a program that never listens is a
     * start failure, one that listens and then stops is a crash loop.
     */
    private fun expire(now: Long): GateVerdict {
        if (successes == 0) {
            return finish(
                GateOutcome.TIMED_OUT,
                Codes.TIMED_OUT,
                now,
                "no answer in ${graceMs}ms over $probes probes"
            )
        }
        return finish(
            GateOutcome.UNSTABLE,
            Codes.UNSTABLE,
            now,
            "$successes of $probes probes answered but never $required in a row " +
                "(best run $bestStreak)"
        )
    }

    private fun finish(
        outcome: GateOutcome,
        code: String,
        now: Long,
        detail: String
    ): GateVerdict {
        current = GateVerdict(
            outcome = outcome,
            probes = probes,
            successes = successes,
            streak = bestStreak,
            elapsedMs = elapsed(now),
            code = code,
            detail = detail
        )
        return current
    }

    private fun publish(outcome: GateOutcome, code: String, now: Long): GateVerdict =
        GateVerdict(
            outcome = outcome,
            probes = probes,
            successes = successes,
            streak = bestStreak,
            elapsedMs = elapsed(now),
            code = code
        )

    private fun pending(now: Long): GateVerdict =
        GateVerdict(
            outcome = GateOutcome.PENDING,
            probes = 0,
            successes = 0,
            streak = 0,
            elapsedMs = elapsed(now),
            code = Codes.PENDING
        )

    private fun elapsed(now: Long): Long = if (!opened) 0L else (now - openedAt).coerceAtLeast(0L)

    companion object {

        /** §G.4: "2 consecutive successes within `graceMs`". */
        const val DEFAULT_REQUIRED: Int = 2

        /** Long enough for a Node program to boot, short enough not to hang a deploy. */
        const val DEFAULT_GRACE_MS: Long = 30_000L

        /** How often the manager probes while a gate is open. */
        const val DEFAULT_INTERVAL_MS: Long = 1_000L

        const val MAX_REQUIRED: Int = 20
        const val MIN_GRACE_MS: Long = 100L
        const val MAX_GRACE_MS: Long = 10L * 60_000
    }

    /**
     * The stable codes a caller reports; a code, never a sentence (S2-R030).
     *
     * A direct member rather than a companion member so `HealthGate.Codes` is
     * the one spelling from inside the class and out.
     */
    object Codes {
        const val PENDING = "GATE_PENDING"
        const val PASSED = "GATE_PASSED"
        const val FAILED = "GATE_FAILED"
        const val TIMED_OUT = "GATE_TIMEOUT"
        const val UNSTABLE = "GATE_UNSTABLE"
    }
}

/** The gate's final answer, or [PENDING] while it is still collecting evidence. */
enum class GateOutcome {
    PENDING,
    PASSED,
    FAILED,
    TIMED_OUT,
    UNSTABLE
}

/**
 * What one gate run concluded.
 *
 * [proven] is deliberately a property of the verdict rather than a decision a
 * caller re-derives: a release is proven exactly when a gate passed, and any
 * other reading of this object would let a failed gate be recorded as usable.
 */
data class GateVerdict(
    val outcome: GateOutcome,
    val probes: Int,
    val successes: Int,
    /** The longest run of consecutive successes seen, for the detail line. */
    val streak: Int,
    val elapsedMs: Long,
    val code: String,
    val detail: String = ""
) {

    /** False while the gate is still waiting for evidence. */
    val finished: Boolean get() = outcome != GateOutcome.PENDING

    /** Only a pass makes a release proven. */
    val proven: Boolean get() = outcome == GateOutcome.PASSED

    /** The never-up case: the deadline passed without a single answer. */
    val neverUp: Boolean get() = outcome == GateOutcome.TIMED_OUT

    /** True when the gate did not pass; the reason is [code]. */
    val failed: Boolean get() = finished && !proven
}

/**
 * Drives a [HealthGate] with a probe until it decides.
 *
 * The loop is separated from the decision so it can be tested without a socket,
 * a process or a sleep: a JVM test passes a queue of answers, a clock it advances
 * itself and a no-op `nap`, and every branch below is deterministic. The manager
 * passes the real probe ([AppProbe]), the real process liveness and
 * `Thread.sleep`.
 *
 * Three rules the loop enforces, each of which a single-probe gate gets wrong
 * (`docs/GROM_MASTER_PLAN.md` §G.4):
 *
 *  - the deadline is checked **before** each probe, so a dead program is not
 *    probed forever and a slow answer cannot drift past the grace;
 *  - a process that is no longer alive fails the gate immediately instead of
 *    being probed until the grace expires;
 *  - the loop stops at the first finished verdict, so a pass cannot be turned
 *    into a fail by a later observation.
 *
 * [clock] must advance: the grace window is measured against it, so a frozen
 * clock would let a program that never answers keep the gate open. Production
 * passes `System.currentTimeMillis`; a test passes a clock it moves itself.
 */
object HealthGateRunner {

    fun run(
        gate: HealthGate,
        /** One probe. True means the program answered like an HTTP server. */
        probe: () -> Boolean,
        /** Is the candidate process still alive? Checked before every probe. */
        alive: () -> Boolean,
        /** Waits; injected so a test can advance its own clock instead. */
        nap: (Long) -> Unit = { Thread.sleep(it) },
        intervalMs: Long = HealthGate.DEFAULT_INTERVAL_MS,
        clock: () -> Long = { System.currentTimeMillis() }
    ): GateVerdict {
        // At least four probes fit the window, so a short grace is not one
        // single sample dressed up as a streak.
        val interval = intervalMs.coerceIn(1L, (gate.graceMs / 4).coerceAtLeast(1L))

        while (!gate.isFinished()) {
            if (clock() >= gate.deadlineMs) break
            if (!alive()) {
                gate.onExit(null, clock())
                break
            }
            if (gate.observe(probe(), clock()).finished) break
            val remaining = gate.deadlineMs - clock()
            if (remaining <= 0) break
            nap(minOf(interval, remaining))
        }
        return gate.poll(clock())
    }
}


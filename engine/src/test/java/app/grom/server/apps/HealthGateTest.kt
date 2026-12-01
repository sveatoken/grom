// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The deploy health gate as a decision (T-04, master plan §G.4).
 *
 * Every case here is deterministic: the clock is a variable this test moves and
 * no socket is opened. The four outcomes the plan names — pass, fail, timeout,
 * never-up — are each one test, and the flake rule (a pass, a miss, then a pass)
 * is the case a single-probe gate would get wrong.
 */
class HealthGateTest {

    private fun gate(
        required: Int = 2,
        graceMs: Long = 1_000,
        clock: () -> Long = { 0L }
    ): HealthGate = HealthGate(required, graceMs, clock).also { it.open(clock()) }

    @Test
    fun `two consecutive successes pass the gate`() {
        val gate = gate()
        assertEquals(GateOutcome.PENDING, gate.observe(true, 100).outcome)
        val verdict = gate.observe(true, 200)
        assertEquals(GateOutcome.PASSED, verdict.outcome)
        assertEquals(HealthGate.Codes.PASSED, verdict.code)
        assertTrue(verdict.proven)
        assertEquals(2, verdict.probes)
        assertEquals(2, verdict.successes)
        assertEquals(2, verdict.streak)
        assertEquals(200L, verdict.elapsedMs)
    }

    @Test
    fun `one success is not a pass`() {
        val gate = gate()
        val verdict = gate.observe(true, 100)
        assertEquals(GateOutcome.PENDING, verdict.outcome)
        assertFalse(verdict.finished)
        assertFalse(verdict.proven)
    }

    @Test
    fun `a failure resets the run, so the streak must be rebuilt`() {
        val gate = gate()
        gate.observe(true, 100)
        gate.observe(false, 200)
        val third = gate.observe(true, 300)
        // Two successes in total, but never two in a row: still waiting.
        assertEquals(GateOutcome.PENDING, third.outcome)
        assertEquals(2, third.successes)
        assertEquals(1, third.streak)

        val fourth = gate.observe(true, 400)
        assertEquals(GateOutcome.PASSED, fourth.outcome)
    }

    @Test
    fun `the deadline with no answer is a timeout, the never-up case`() {
        val gate = gate()
        var verdict = gate.observe(false, 100)
        assertEquals(GateOutcome.PENDING, verdict.outcome)
        verdict = gate.observe(false, 1_000)
        assertEquals(GateOutcome.TIMED_OUT, verdict.outcome)
        assertEquals(HealthGate.Codes.TIMED_OUT, verdict.code)
        assertTrue(verdict.neverUp)
        assertFalse(verdict.proven)
        assertEquals(0, verdict.successes)
    }

    @Test
    fun `the deadline with successes but no run is unstable, the flake case`() {
        val gate = gate()
        gate.observe(true, 100)
        gate.observe(false, 200)
        val verdict = gate.poll(1_000)
        assertEquals(GateOutcome.UNSTABLE, verdict.outcome)
        assertEquals(HealthGate.Codes.UNSTABLE, verdict.code)
        assertFalse(verdict.neverUp)
        assertEquals(1, verdict.successes)
        assertEquals(1, verdict.streak)
    }

    @Test
    fun `a process that exits fails immediately instead of waiting for the grace`() {
        val gate = gate()
        val verdict = gate.onExit(137, 50)
        assertEquals(GateOutcome.FAILED, verdict.outcome)
        assertEquals(HealthGate.Codes.FAILED, verdict.code)
        assertTrue(verdict.finished)
        assertTrue(verdict.detail.contains("137"))
    }

    @Test
    fun `an exit without a code is still a failure`() {
        val verdict = gate().onExit(null, 50)
        assertEquals(GateOutcome.FAILED, verdict.outcome)
    }

    @Test
    fun `a success after the deadline is not counted`() {
        // The probe answered, but not within the grace: counting it would break
        // the one promise the gate makes.
        val verdict = gate().observe(true, 1_500)
        assertEquals(GateOutcome.TIMED_OUT, verdict.outcome)
        assertEquals(1, verdict.probes)
        assertEquals(0, verdict.successes)
    }

    @Test
    fun `a final verdict never changes`() {
        val gate = gate()
        gate.observe(true, 100)
        gate.observe(true, 200)
        assertEquals(GateOutcome.PASSED, gate.observe(false, 300).outcome)
        assertEquals(GateOutcome.PASSED, gate.onExit(1, 400).outcome)
        assertEquals(GateOutcome.PASSED, gate.poll(9_999).outcome)
    }

    @Test
    fun `opening again asks a fresh question`() {
        val gate = gate()
        gate.observe(true, 100)
        gate.observe(true, 200)
        assertEquals(GateOutcome.PASSED, gate.verdict.outcome)

        gate.open(500)
        assertEquals(GateOutcome.PENDING, gate.verdict.outcome)
        assertEquals(0, gate.verdict.probes)
        assertEquals(1_500L, gate.deadlineMs)
    }

    @Test
    fun `one required success passes at once`() {
        val gate = gate(required = 1)
        assertEquals(GateOutcome.PASSED, gate.observe(true, 10).outcome)
    }

    @Test
    fun `polling expires the gate with no probe at all`() {
        val gate = gate()
        assertEquals(GateOutcome.PENDING, gate.poll(999).outcome)
        assertEquals(GateOutcome.TIMED_OUT, gate.poll(1_000).outcome)
    }

    @Test
    fun `observe before open starts the gate rather than answering about nothing`() {
        val gate = HealthGate(2, 1_000) { 0L }
        assertEquals(GateOutcome.PENDING, gate.observe(true, 5).outcome)
        assertEquals(GateOutcome.PASSED, gate.observe(true, 6).outcome)
    }

    @Test
    fun `an impossible configuration is refused at construction`() {
        assertThrows(IllegalArgumentException::class.java) { HealthGate(required = 0, graceMs = 1_000) }
        assertThrows(IllegalArgumentException::class.java) { HealthGate(required = 2, graceMs = 1) }
        assertNotNull(HealthGate(HealthGate.MAX_REQUIRED, HealthGate.MAX_GRACE_MS))
    }

    @Test
    fun `the codes are stable names, not sentences`() {
        assertEquals("GATE_PENDING", HealthGate.Codes.PENDING)
        assertEquals("GATE_TIMEOUT", HealthGate.Codes.TIMED_OUT)
        assertEquals("GATE_UNSTABLE", HealthGate.Codes.UNSTABLE)
    }
}

/**
 * The loop around the gate (T-04).
 *
 * A fake probe queue and a clock the test advances itself; no socket, no sleep,
 * no process. The manager passes the real probe and `Thread.sleep` to the same
 * object, so what is decided here is what runs on the phone.
 */
class HealthGateRunnerTest {

    private class Rig(
        graceMs: Long = 1_000,
        required: Int = 2,
        private val intervalMs: Long = 200
    ) {
        var now: Long = 0L
        var alive: Boolean = true
        val answers = ArrayDeque<Boolean>()
        val gate = HealthGate(required, graceMs) { now }

        fun run(): GateVerdict {
            gate.open(now)
            return HealthGateRunner.run(
                gate = gate,
                probe = { answers.removeFirst() },
                alive = { alive },
                nap = { now += it },
                intervalMs = intervalMs,
                clock = { now }
            )
        }
    }

    @Test
    fun `a program that answers twice is proven`() {
        val rig = Rig()
        rig.answers.addAll(listOf(true, true))
        val verdict = rig.run()
        assertEquals(GateOutcome.PASSED, verdict.outcome)
        assertEquals(2, verdict.probes)
        assertTrue(verdict.proven)
    }

    @Test
    fun `a program that never answers times out`() {
        val rig = Rig(intervalMs = 250)
        repeat(10) { rig.answers.add(false) }
        val verdict = rig.run()
        assertEquals(GateOutcome.TIMED_OUT, verdict.outcome)
        assertTrue(verdict.neverUp)
        // Four probes fit the 1000 ms window at 250 ms cadence (0, 250, 500, 750).
        assertEquals(4, verdict.probes)
    }

    @Test
    fun `a flaky program is unstable, not proven`() {
        val rig = Rig()
        rig.answers.addAll(listOf(true, false, false, false, false, false))
        val verdict = rig.run()
        assertEquals(GateOutcome.UNSTABLE, verdict.outcome)
        assertFalse(verdict.proven)
        assertEquals(1, verdict.successes)
    }

    @Test
    fun `a program that dies while the gate is open fails without a probe`() {
        val rig = Rig()
        rig.alive = false
        // An empty queue: if the runner probed, this would throw.
        val verdict = rig.run()
        assertEquals(GateOutcome.FAILED, verdict.outcome)
        assertEquals(0, verdict.probes)
    }

    @Test
    fun `the loop stops at the first verdict`() {
        val rig = Rig()
        rig.answers.addAll(listOf(true, true, false))
        val verdict = rig.run()
        assertEquals(GateOutcome.PASSED, verdict.outcome)
        // The third answer was never consumed.
        assertEquals(1, rig.answers.size)
    }

    @Test
    fun `a short grace is not one single sample dressed up as a streak`() {
        // grace 400 ms with a 1 s default interval: the runner pins the cadence
        // to grace/4 so at least four probes fit.
        val rig = Rig(graceMs = 400, intervalMs = 1_000)
        repeat(10) { rig.answers.add(false) }
        val verdict = rig.run()
        assertEquals(GateOutcome.TIMED_OUT, verdict.outcome)
        assertEquals(4, verdict.probes)
    }
}

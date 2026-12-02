// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The deploy transaction's decisions (T-11, master plan §G.4).
 *
 * Every effect is a recorded lambda, so this test says exactly which steps ran
 * and in which order — the two properties the plan calls out ("the pointer is
 * written last, so a crash at any earlier step leaves the old release current"
 * and "a failed gate never deletes the previous release") are assertions on the
 * recorder, not on a phone.
 *
 * What it deliberately cannot prove is that a process starts or a socket
 * answers: that is [AppDeployManagerTest]'s job, with a real child.
 */
class DeployTransactionTest {

    private fun passed(probes: Int = 2) = GateVerdict(
        outcome = GateOutcome.PASSED,
        probes = probes,
        successes = probes,
        streak = probes,
        elapsedMs = 20,
        code = HealthGate.Codes.PASSED,
        detail = "answered"
    )

    private fun timedOut() = GateVerdict(
        outcome = GateOutcome.TIMED_OUT,
        probes = 4,
        successes = 0,
        streak = 0,
        elapsedMs = 300,
        code = HealthGate.Codes.TIMED_OUT,
        detail = "no answer in 300ms over 4 probes"
    )

    /** Records every effect and hands back whatever the case configures. */
    private class Recorder {
        val steps = ArrayList<String>()
        var preflightCode: String? = null
        var candidatePort: Int? = 47_250
        var candidateVerdict: GateVerdict? = null
        var stableVerdict: GateVerdict? = null
        var promoteCode: String? = null
        var installCode: String? = null
        var publishCode: String? = null
        var restoreCode: String? = null
        /** Successive answers of `startProgram`; the last one repeats. */
        val startAnswers = ArrayDeque<String?>()
        val installTargets = ArrayList<String>()

        fun effects(): AppDeploy.Effects = AppDeploy.Effects(
            preflight = {
                steps.add("preflight")
                preflightCode
            },
            startCandidate = {
                steps.add("startCandidate")
                candidatePort
            },
            gateCandidate = { port ->
                steps.add("gateCandidate@$port")
                candidateVerdict ?: error("no candidate verdict configured")
            },
            stopCandidate = { steps.add("stopCandidate") },
            stopProgram = { steps.add("stopProgram") },
            promote = {
                steps.add("promote")
                promoteCode
            },
            install = { version ->
                steps.add("install")
                installTargets.add(version)
                installCode
            },
            startProgram = {
                steps.add("startProgram")
                if (startAnswers.isEmpty()) null else startAnswers.removeFirst()
            },
            gateProgram = {
                steps.add("gateProgram")
                stableVerdict ?: error("no stable verdict configured")
            },
            publish = {
                steps.add("publish")
                publishCode
            },
            restorePrevious = {
                steps.add("restorePrevious")
                restoreCode
            },
            discardCandidate = { steps.add("discardCandidate") },
            finish = { steps.add("finish") }
        )
    }

    private fun run(recorder: Recorder, version: String = "1.1.0", previous: String? = "1.0.0") =
        AppDeploy.run(version, previous, recorder.effects())

    // ----------------------------------------------------------------- preflight

    @Test
    fun `a preflight refusal touches no process, no file and no pointer`() {
        val recorder = Recorder().apply { preflightCode = AppDeploy.Codes.STAGING_MISSING }

        val report = run(recorder)

        assertEquals(listOf("preflight"), recorder.steps)
        assertFalse(report.deployed)
        assertEquals(AppDeploy.Codes.STAGING_MISSING, report.code)
        assertEquals(AppDeploy.Step.PREFLIGHT, report.step)
        assertFalse("nothing was started, so nothing is rolled back", report.rolledBack)
    }

    @Test
    fun `a bad version is refused before anything is stopped`() {
        val recorder = Recorder().apply { preflightCode = ReleaseStore.Codes.BAD_VERSION }

        val report = run(recorder, version = "../1.1.0")

        assertEquals(ReleaseStore.Codes.BAD_VERSION, report.code)
        assertFalse(recorder.steps.contains("stopProgram"))
    }

    // ------------------------------------------------------------ candidate gate

    @Test
    fun `a candidate that never answers drops the staging tree and leaves the program alone`() {
        val recorder = Recorder().apply { candidateVerdict = timedOut() }

        val report = run(recorder)

        assertEquals(
            listOf("preflight", "startCandidate", "gateCandidate@47250", "discardCandidate"),
            recorder.steps
        )
        assertFalse(report.deployed)
        assertEquals(HealthGate.Codes.TIMED_OUT, report.code)
        assertEquals(AppDeploy.Step.CANDIDATE_GATE, report.step)
        assertEquals(47_250, report.candidatePort)
        assertEquals(HealthGate.Codes.TIMED_OUT, report.candidate?.code)
        assertNull("the stable port was never dialled", report.stable)
        assertFalse(report.rolledBack)
    }

    @Test
    fun `no candidate port means no deploy, and the staging tree is kept`() {
        val recorder = Recorder().apply { candidatePort = null }

        val report = run(recorder)

        assertEquals(listOf("preflight", "startCandidate"), recorder.steps)
        assertEquals(AppDeploy.Codes.CANDIDATE_START_FAILED, report.code)
        assertEquals(AppDeploy.Step.CANDIDATE_START, report.step)
    }

    // --------------------------------------------------------------- happy path

    @Test
    fun `a passed candidate is promoted, installed, started and published in that order`() {
        val recorder = Recorder().apply {
            candidateVerdict = passed()
            stableVerdict = passed()
        }

        val report = run(recorder)

        assertEquals(
            listOf(
                "preflight",
                "startCandidate",
                "gateCandidate@47250",
                "stopCandidate",
                "stopProgram",
                "promote",
                "install",
                "startProgram",
                "gateProgram",
                "publish",
                "finish"
            ),
            recorder.steps
        )
        assertEquals(listOf("1.1.0"), recorder.installTargets)
        assertTrue(report.deployed)
        assertEquals(AppDeploy.Codes.OK, report.code)
        assertEquals(AppDeploy.Step.DONE, report.step)
        assertEquals("1.1.0", report.version)
        assertEquals("1.0.0", report.previous)
        assertFalse(report.rolledBack)
    }

    @Test
    fun `the pointer is written after the stable gate, never before it`() {
        val recorder = Recorder().apply {
            candidateVerdict = passed()
            stableVerdict = passed()
        }

        run(recorder)

        assertTrue(
            "publish must follow gateProgram",
            recorder.steps.indexOf("publish") > recorder.steps.indexOf("gateProgram")
        )
        assertTrue(
            "publish must also follow install, or it would publish code that is not live",
            recorder.steps.indexOf("publish") > recorder.steps.indexOf("install")
        )
    }

    @Test
    fun `the candidate gate runs before the current program is stopped`() {
        val recorder = Recorder().apply {
            candidateVerdict = passed()
            stableVerdict = passed()
        }

        run(recorder)

        assertTrue(
            recorder.steps.indexOf("gateCandidate@47250") < recorder.steps.indexOf("stopProgram")
        )
    }

    // ------------------------------------------------------------- rollback paths

    @Test
    fun `a failed stable gate puts the previous code back and says so`() {
        val recorder = Recorder().apply {
            candidateVerdict = passed()
            stableVerdict = timedOut()
        }

        val report = run(recorder)

        assertEquals(AppDeploy.Step.STABLE_GATE, report.step)
        assertEquals(HealthGate.Codes.TIMED_OUT, report.code)
        assertFalse(report.deployed)
        assertTrue("the previous code is live again", report.rolledBack)
        assertEquals(
            listOf("stopProgram", "restorePrevious", "startProgram"),
            recorder.steps.takeLast(3)
        )
        assertFalse("a failed deploy never publishes", recorder.steps.contains("publish"))
    }

    @Test
    fun `a restore that fails is not reported as a rollback`() {
        val recorder = Recorder().apply {
            candidateVerdict = passed()
            stableVerdict = timedOut()
            restoreCode = ReleaseStore.Codes.SWAP_FAILED
        }

        val report = run(recorder)

        assertFalse(report.rolledBack)
        assertEquals(ReleaseStore.Codes.SWAP_FAILED, report.restoreCode)
        assertEquals(HealthGate.Codes.TIMED_OUT, report.code)
        assertFalse("a failed restore is not followed by a start of unknown code",
            recorder.steps.lastIndexOf("startProgram") > recorder.steps.indexOf("restorePrevious"))
    }

    @Test
    fun `a failed stable start restores the code that the install replaced`() {
        val recorder = Recorder().apply {
            candidateVerdict = passed()
            stableVerdict = passed()
            startAnswers.addLast(AppCodes.PORTS_BUSY)
            startAnswers.addLast(null)
        }

        val report = run(recorder)

        assertEquals(AppDeploy.Step.STABLE_START, report.step)
        assertEquals(AppCodes.PORTS_BUSY, report.code)
        assertTrue(report.rolledBack)
        assertFalse("the stable gate never ran", recorder.steps.contains("gateProgram"))
    }

    @Test
    fun `a failed publish rolls the installed code back`() {
        val recorder = Recorder().apply {
            candidateVerdict = passed()
            stableVerdict = passed()
            publishCode = ReleaseStore.Codes.POINTER_FAILED
        }

        val report = run(recorder)

        assertEquals(AppDeploy.Step.PUBLISH, report.step)
        assertEquals(ReleaseStore.Codes.POINTER_FAILED, report.code)
        assertTrue(report.rolledBack)
        assertFalse(recorder.steps.contains("finish"))
    }

    @Test
    fun `a failed promote restarts the code that was never replaced`() {
        val recorder = Recorder().apply {
            candidateVerdict = passed()
            stableVerdict = passed()
            promoteCode = ReleaseStore.Codes.RENAME_FAILED
        }

        val report = run(recorder)

        assertEquals(AppDeploy.Step.PROMOTE, report.step)
        assertEquals(ReleaseStore.Codes.RENAME_FAILED, report.code)
        assertTrue(report.rolledBack)
        assertFalse("app/ was never touched, so nothing had to be restored",
            recorder.steps.contains("restorePrevious"))
        assertFalse(recorder.steps.contains("install"))
    }

    @Test
    fun `a failed install restarts the program from the code install kept`() {
        val recorder = Recorder().apply {
            candidateVerdict = passed()
            stableVerdict = passed()
            installCode = ReleaseStore.Codes.SWAP_FAILED
        }

        val report = run(recorder)

        assertEquals(AppDeploy.Step.INSTALL, report.step)
        assertEquals(ReleaseStore.Codes.SWAP_FAILED, report.code)
        assertEquals(1, recorder.steps.count { it == "startProgram" })
        assertFalse(recorder.steps.contains("publish"))
    }

    @Test
    fun `the first deploy has no previous release and still rolls back`() {
        val recorder = Recorder().apply {
            candidateVerdict = passed()
            stableVerdict = timedOut()
        }

        val report = run(recorder, version = "0.1.0", previous = null)

        assertNull(report.previous)
        assertTrue(report.rolledBack)
        assertTrue(recorder.steps.contains("restorePrevious"))
    }
}

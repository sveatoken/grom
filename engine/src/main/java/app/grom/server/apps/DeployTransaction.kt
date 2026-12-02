// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

/**
 * The deploy transaction for one hosted program (T-11, master plan §G.4).
 *
 * A deploy installs **new code**, so it cannot be one file copy: the program has
 * one stable port, one `app/` directory and one data directory, and the code it
 * runs from `app/` is also the code a restart would run. The plan therefore
 * stages the deploy — start the candidate somewhere else, prove it there, and
 * only then touch what the program actually runs.
 *
 * This class is the transaction's **decision**: which steps run in which order,
 * what a refusal at each step means, and what is undone when the second gate
 * fails. It opens no socket, starts no process and touches no file; the manager
 * supplies every effect ([Effects]), so each branch below is asserted on the JVM
 * against a recorder (`DeployTransactionTest`) instead of on a phone (D30).
 *
 * The steps, and the reason for the order:
 *
 * | step | effect | why here |
 * |---|---|---|
 * | `PREFLIGHT` | refuse a version, a missing staging tree or a missing entry | before anything is stopped or started |
 * | `CANDIDATE_START` | start the staged code on a **temporary** port | `app/` is still untouched |
 * | `CANDIDATE_GATE` | two consecutive answers within the grace (T-04) | a candidate that never came up is dropped before the current program is disturbed |
 * | `STOP_CURRENT` | stop the program that is live | a rename under a running process is not wanted, and the stable port has to be free |
 * | `PROMOTE` | `staging/` → `releases/<version>/` | the atomic rename; no pointer moves |
 * | `INSTALL` | materialise the release into `app/` | the launcher runs `app/`; the old code is parked for the undo |
 * | `STABLE_START` | start on the **stable** port | §G.7: the port does not change across deploys |
 * | `STABLE_GATE` | the same gate, on the port the caller will dial | proves the thing that is now live, not the candidate |
 * | `PUBLISH` | `proven`, then `previous`, then `current` **last** | a crash before this leaves the old release current |
 * | `DONE` | drop the parked previous code | nothing left to undo |
 *
 * **What a failure undoes.** A candidate that fails its gate leaves `app/`, the
 * pointers and the running program exactly as they were: only the staging tree is
 * deleted. A failure *after* `INSTALL` (the stable start, the stable gate, or the
 * pointer write) puts the parked previous code back and starts it again, so a
 * failed deploy ends with the program running what it ran before. The promoted
 * release stays on disk **unproven** — retention never prunes it (T-03) and
 * `releases` shows `proven = false`, which is the evidence that this version was
 * tried and did not pass.
 *
 * **What it deliberately does not do:** it does not produce a candidate. The
 * staging directory is the input, and the sources that fill it are T-12 (local
 * directory/ZIP) and T-13 (HTTPS archive); without one, [Effects.preflight]
 * refuses with `DEPLOY_STAGING_MISSING` before anything happens. It also does not
 * decide a port: the manager allocates the temporary one and keeps the stable one.
 */
object AppDeploy {

    /** The steps in the order they run; a report names the one that failed. */
    enum class Step {
        PREFLIGHT,
        CANDIDATE_START,
        CANDIDATE_GATE,
        STOP_CURRENT,
        PROMOTE,
        INSTALL,
        STABLE_START,
        STABLE_GATE,
        PUBLISH,
        DONE
    }

    /**
     * The codes this object can answer by itself.
     *
     * Everything that a **store** operation refuses is reported with the store's
     * own code (`RELEASE_RENAME_FAILED`, `RELEASE_SWAP_FAILED`,
     * `RELEASE_POINTER_FAILED`, `RELEASE_METADATA_FAILED`, …) rather than with a
     * generic "deploy failed": the step already says where it stopped, so a
     * second, vaguer word for the same refusal would only hide which operation
     * gave up. A gate failure is likewise the **gate's own** code
     * (`GATE_TIMEOUT`, `GATE_UNSTABLE`, `GATE_FAILED`).
     */
    object Codes {
        const val OK = "DEPLOY_OK"
        const val CANDIDATE_START_FAILED = "DEPLOY_CANDIDATE_START_FAILED"
        const val STABLE_START_FAILED = "DEPLOY_START_FAILED"
        const val STAGING_MISSING = "DEPLOY_STAGING_MISSING"
    }

    /** One run of the transaction. */
    data class Report(
        val deployed: Boolean,
        val code: String,
        val step: Step,
        val version: String,
        /** The release that was current before this deploy, if any. */
        val previous: String? = null,
        /** The temporary port the candidate answered on, once it started. */
        val candidatePort: Int? = null,
        /** What the gate said about the candidate, once it ran. */
        val candidate: GateVerdict? = null,
        /** What the gate said about the live program, once it ran. */
        val stable: GateVerdict? = null,
        /** True when the code that was live before the deploy is live again. */
        val rolledBack: Boolean = false,
        /** A restart that failed while rolling back, reported beside the answer. */
        val restoreCode: String? = null,
        val detail: String = ""
    )

    /**
     * Every effect the transaction needs, one lambda each.
     *
     * A lambda that answers a stable code means "it did not happen"; `null`
     * means it did. The transaction never inspects a process, a socket or a
     * file, so the manager is the only place those live.
     */
    class Effects(
        /** Refuse before anything else: null when the staging tree is usable. */
        val preflight: () -> String?,
        /** Start the candidate on a temporary port; null when no port could be had. */
        val startCandidate: () -> Int?,
        /** Run the deploy gate (T-04) against the candidate's port. */
        val gateCandidate: (Int) -> GateVerdict,
        /** Stop the candidate process. */
        val stopCandidate: () -> Unit,
        /** Stop the program that is live, if it is running. */
        val stopProgram: () -> Unit,
        /** `staging/` → `releases/<version>/`; null when it landed. */
        val promote: () -> String?,
        /** Materialise a release into `app/`, parking the code it replaces. */
        val install: (String) -> String?,
        /** Start the program on its stable port; null when it started. */
        val startProgram: () -> String?,
        /** Run the same gate against the live program on the stable port. */
        val gateProgram: () -> GateVerdict,
        /** Write `proven`, then `previous`, then `current` last. */
        val publish: () -> String?,
        /** Put the parked previous code back into `app/`. */
        val restorePrevious: () -> String?,
        /** Delete the staging tree of a candidate that was refused. */
        val discardCandidate: () -> Unit,
        /** Delete the parked previous code once the deploy published. */
        val finish: () -> Unit = {}
    )

    /**
     * Runs the transaction.
     *
     * The report is the single answer: [Report.deployed] says whether the new
     * release is live, [Report.step] says where it stopped, and [Report.code] is
     * a stable word. There is no `ok` that hides a rollback: a rolled-back deploy
     * is `deployed = false`, `rolledBack = true`, and the code of whatever
     * refused it.
     */
    fun run(version: String, previous: String?, effects: Effects): Report {
        val refused = effects.preflight()
        if (refused != null) {
            return Report(false, refused, Step.PREFLIGHT, version, previous, detail = "preflight refused")
        }

        val port = effects.startCandidate()
        if (port == null) {
            // Nothing started, so nothing is deleted: the staging tree is the
            // operator's input, and a deploy that could not get a port may be
            // retried. Only a candidate that *ran* and failed its gate is dropped.
            return Report(
                deployed = false,
                code = Codes.CANDIDATE_START_FAILED,
                step = Step.CANDIDATE_START,
                version = version,
                previous = previous,
                detail = "no free port for the candidate"
            )
        }

        val candidate = effects.gateCandidate(port)
        if (!candidate.proven) {
            // The current program was never stopped and `app/` was never
            // touched: dropping the staging tree is the whole undo (§G.4 step 3).
            effects.discardCandidate()
            return Report(
                deployed = false,
                code = candidate.code,
                step = Step.CANDIDATE_GATE,
                version = version,
                previous = previous,
                candidatePort = port,
                candidate = candidate,
                detail = candidate.detail
            )
        }

        // The candidate answered on a temporary port whose number the program
        // was told through its environment; it cannot serve the stable port, and
        // the release directory must not be renamed under a live process.
        effects.stopCandidate()
        effects.stopProgram()

        val promote = effects.promote()
        if (promote != null) {
            // Nothing of `app/` was replaced yet; the program just has to run
            // again from the code that is still there.
            val restart = effects.startProgram()
            return Report(
                deployed = false,
                code = promote,
                step = Step.PROMOTE,
                version = version,
                previous = previous,
                candidatePort = port,
                candidate = candidate,
                rolledBack = restart == null,
                restoreCode = restart,
                detail = "the release could not be promoted"
            )
        }

        val install = effects.install(version)
        if (install != null) {
            // `install` itself puts `app/` back when its swap fails; restarting
            // is still needed because the program was stopped.
            val restart = effects.startProgram()
            return Report(
                deployed = false,
                code = install,
                step = Step.INSTALL,
                version = version,
                previous = previous,
                candidatePort = port,
                candidate = candidate,
                rolledBack = restart == null,
                restoreCode = restart,
                detail = "the release could not be installed into app/"
            )
        }

        val started = effects.startProgram()
        if (started != null) {
            // The stable gate never ran: the program did not start at all.
            return rollBack(
                version, previous, port, candidate, stable = null,
                step = Step.STABLE_START, code = started, effects = effects
            )
        }

        val stable = effects.gateProgram()
        if (!stable.proven) {
            return rollBack(version, previous, port, candidate, stable, Step.STABLE_GATE, stable.code, effects)
        }

        val publish = effects.publish()
        if (publish != null) {
            return rollBack(version, previous, port, candidate, stable, Step.PUBLISH, publish, effects)
        }

        effects.finish()
        return Report(
            deployed = true,
            code = Codes.OK,
            step = Step.DONE,
            version = version,
            previous = previous,
            candidatePort = port,
            candidate = candidate,
            stable = stable,
            detail = "the release is live and proven"
        )
    }

    /**
     * Stops the new code, puts the previous code back and starts it again.
     *
     * [code] is what the caller answers: the refusal that caused the rollback —
     * a store code, or the stable gate's own code. A restore that fails is
     * reported in [Report.restoreCode]; the answer then says `rolledBack = false`,
     * because "we tried to put it back" is not "it is back".
     */
    private fun rollBack(
        version: String,
        previous: String?,
        port: Int,
        candidate: GateVerdict,
        stable: GateVerdict?,
        step: Step,
        code: String,
        effects: Effects
    ): Report {
        effects.stopProgram()
        val restored = effects.restorePrevious()
        val restarted = if (restored == null) effects.startProgram() else null
        return Report(
            deployed = false,
            code = code,
            step = step,
            version = version,
            previous = previous,
            candidatePort = port,
            candidate = candidate,
            stable = stable,
            rolledBack = restored == null && restarted == null,
            restoreCode = restored ?: restarted,
            detail = if (restored == null && restarted == null) {
                "the previous code is live again"
            } else {
                "the previous code could not be put back"
            }
        )
    }
}

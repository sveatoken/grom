// SPDX-License-Identifier: Apache-2.0
package app.grom.server.store

/**
 * What the last process left on disk for one store (D121).
 *
 * The classification is deliberately tiny: a store this layer cares about is a
 * file that is either absent, fully written, damaged, or debris from a killed
 * write (`.tmp`). Nothing here inspects the content; that is each store's own
 * parser, and its "is this valid" answer is what [StoreRecovery] receives.
 */
enum class StoreFileState {
    /** Legitimately absent (first run, or an optional store never used). */
    MISSING,

    /** Present and parsed. */
    VALID,

    /** Present and unreadable. */
    CORRUPT,

    /** A `.tmp` left by a write that never renamed. */
    TEMP
}

/** One file, as the caller found it. */
data class StoreFile(
    val name: String,
    val state: StoreFileState,
    /**
     * True for a store whose loss means losing an identity (the node key, the
     * pairing store). A corrupt required store is never silently replaced:
     * recreating it empty would mint a new identity and orphan every peer.
     */
    val required: Boolean = false
)

enum class RecoveryVerdict {
    /** Everything that matters parsed; serve it. */
    HEALTHY,

    /** Debris or an optional store that could not be read; serve the rest. */
    QUARANTINE,

    /** A required store is damaged. Refuse to start rather than lose an identity. */
    REFUSE_START,

    /** Nothing exists yet; create the stores fresh. */
    FRESH_START
}

enum class RecoveryActionKind {
    KEEP,
    QUARANTINE,
    DROP,
    CREATE_EMPTY,
    REFUSE
}

data class RecoveryAction(val kind: RecoveryActionKind, val name: String)

data class RecoveryPlan(
    val verdict: RecoveryVerdict,
    val actions: List<RecoveryAction>
) {
    val mayStart: Boolean get() = verdict != RecoveryVerdict.REFUSE_START
}

/**
 * The recovery decision after an unclean stop (D121).
 *
 * This is the "graceful restart" half that is *not* Android's job. The platform
 * already restarts the service (`START_STICKY`), and every store already writes
 * temp-then-rename, so the common case is that the files are intact. The case
 * this decision exists for is the uncommon one: a file that *is* damaged, or a
 * `.tmp` that was never renamed. The rules, in order:
 *
 *  1. A corrupt **required** store means **refuse to start**. Recreating it
 *     empty would mint a new node identity and silently unpair every peer —
 *     a much worse outcome than a red screen with a reason.
 *  2. Otherwise, debris and damaged **optional** stores are dropped, and the
 *     rest is served. A relay that refuses to run because a cache file is bad
 *     is less available than one that serves the intact stores.
 *  3. Nothing present at all is a genuine first run: create empty stores.
 *
 * "Never silently empty" is the invariant: the only path to `FRESH_START` is
 * that there was nothing to serve.
 */
object StoreRecovery {

    fun decide(files: List<StoreFile>): RecoveryPlan {
        val actions = ArrayList<RecoveryAction>(files.size)

        val corruptRequired = files.filter {
            it.state == StoreFileState.CORRUPT && it.required
        }
        if (corruptRequired.isNotEmpty()) {
            for (file in files) {
                actions.add(
                    RecoveryAction(
                        if (file.state == StoreFileState.CORRUPT && file.required) {
                            RecoveryActionKind.REFUSE
                        } else {
                            RecoveryActionKind.KEEP
                        },
                        file.name
                    )
                )
            }
            return RecoveryPlan(RecoveryVerdict.REFUSE_START, actions)
        }

        if (files.isEmpty() || files.all { it.state == StoreFileState.MISSING }) {
            for (file in files) {
                actions.add(RecoveryAction(RecoveryActionKind.CREATE_EMPTY, file.name))
            }
            return RecoveryPlan(RecoveryVerdict.FRESH_START, actions)
        }

        var degraded = false
        for (file in files) {
            when (file.state) {
                StoreFileState.VALID -> actions.add(RecoveryAction(RecoveryActionKind.KEEP, file.name))
                StoreFileState.TEMP -> {
                    degraded = true
                    actions.add(RecoveryAction(RecoveryActionKind.QUARANTINE, file.name))
                }
                StoreFileState.CORRUPT -> {
                    degraded = true
                    actions.add(RecoveryAction(RecoveryActionKind.DROP, file.name))
                }
                StoreFileState.MISSING -> {
                    actions.add(RecoveryAction(RecoveryActionKind.CREATE_EMPTY, file.name))
                }
            }
        }
        return RecoveryPlan(
            if (degraded) RecoveryVerdict.QUARANTINE else RecoveryVerdict.HEALTHY,
            actions
        )
    }
}

// SPDX-License-Identifier: Apache-2.0
package app.grom.server.ui

import app.grom.server.http.Json

/**
 * How the release list and the two release actions read the server's own
 * documents (D147, API 15).
 *
 * The screen decides nothing here: `appsReleasesJson` publishes the pointers
 * (`current`, `previous`) and the stored releases, and `appsGateJson` publishes
 * a measured verdict. This object turns those documents into the small shape the
 * dialogs draw, and builds the one-field bodies the two actions send, so the
 * field names cannot drift between the screen and the service.
 *
 * It is pure Kotlin with no `android.*`, so every rule is asserted on the JVM
 * (`ReleaseModelTest`, D30). Three of those rules matter:
 *
 *  - **A rollback is offered only when there is a previous release.** The
 *    server would refuse it anyway (`NO_PREVIOUS_RELEASE`), but a button that
 *    is always present teaches the operator to press a refusal.
 *  - **A staged candidate is not a release.** It is not in this document at all;
 *    it becomes one when a deploy promotes it. Drawing it here would suggest it
 *    can be rolled back to.
 *  - **A gate outcome is never inferred.** `proven` is read, the outcome word is
 *    read, and anything unrecognised stays `unknown` instead of being rounded
 *    up to "passed".
 */
object ReleaseModel {

    /** One stored release as the list shows it. */
    data class Row(
        val version: String,
        val files: Int,
        val bytes: Long,
        val proven: Boolean,
        val current: Boolean,
        val previous: Boolean
    )

    /** The whole release document, or null when it is missing or refused. */
    data class View(
        val current: String?,
        val previous: String?,
        val broken: Boolean,
        val retain: Int?,
        val rows: List<Row>
    ) {
        /** The one rule a rollback button depends on. */
        val canRollback: Boolean get() = previous != null
    }

    fun view(block: Map<*, *>?): View? {
        if (block == null) return null
        if (block["ok"] == false) return null
        val current = block["current"] as? String
        val previous = block["previous"] as? String
        val releases = (block["releases"] as? List<*>)
            ?.mapNotNull { it as? Map<*, *> }
            ?: emptyList()
        val rows = releases.mapNotNull { raw ->
            val version = raw["version"] as? String ?: return@mapNotNull null
            Row(
                version = version,
                files = (raw["files"] as? Number)?.toInt() ?: 0,
                bytes = (raw["bytes"] as? Number)?.toLong() ?: 0L,
                proven = raw["proven"] == true,
                current = current == version,
                previous = previous == version
            )
        }
        return View(
            current = current,
            previous = previous,
            broken = block["broken"] == true,
            retain = (block["retain"] as? Number)?.toInt(),
            rows = rows
        )
    }

    /** `{id}` — the body `appsReleasesJson` expects. */
    fun releasesBody(id: String): String = Json.encode(mapOf("id" to id))

    /** `{id}` — the body `appsRollbackJson` expects. */
    fun rollbackBody(id: String): String = Json.encode(mapOf("id" to id))

    /** `{id}` — the body `appsGateJson` expects. */
    fun gateBody(id: String): String = Json.encode(mapOf("id" to id))

    /**
     * A measured gate answer.
     *
     * [outcome] is one of the four the plan defines (`PASSED`, `FAILED`,
     * `TIMED_OUT`, `UNSTABLE`) or whatever a newer server sends; the screen
     * shows an unknown word as unknown rather than as a success.
     */
    data class Gate(
        val proven: Boolean,
        val outcome: String,
        val code: String?,
        val probes: Int?,
        val successes: Int?,
        val elapsedMs: Long?
    )

    fun gate(answer: Map<*, *>?): Gate? {
        if (answer == null) return null
        val outcome = answer["outcome"] as? String ?: return null
        return Gate(
            proven = answer["proven"] == true,
            outcome = outcome,
            code = answer["code"] as? String,
            probes = (answer["probes"] as? Number)?.toInt(),
            successes = (answer["successes"] as? Number)?.toInt(),
            elapsedMs = (answer["elapsedMs"] as? Number)?.toLong()
        )
    }

    /**
     * The stable key the screen localises: `passed`, `failed`, `timed_out`,
     * `unstable` or `unknown`.
     */
    fun outcomeKey(outcome: String?): String = when (outcome) {
        "PASSED" -> "passed"
        "FAILED" -> "failed"
        "TIMED_OUT" -> "timed_out"
        "UNSTABLE" -> "unstable"
        else -> "unknown"
    }
}

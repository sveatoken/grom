// SPDX-License-Identifier: Apache-2.0
package app.grom.server.ui

/**
 * How the "Hosted apps" section reads one status block (D126).
 *
 * The server publishes states and ports; the screen decides nothing on its own.
 * Every lamp here is a measurement of the published document — a program the
 * server reports as `RUNNING` with a failed health probe is not allowed to look
 * green, and a program whose state is unknown is grey rather than guessed.
 *
 * Pure Kotlin so [AppsModelTest] can assert the mapping without a device (D30).
 */
object AppsModel {

    data class Row(
        val id: String,
        val title: String,
        /** `RUNNING · 47200 · health up` — already assembled, never localized here. */
        val detail: String,
        val lamp: Lamp,
        val state: String,
        val port: Int?,
        val quarantined: Boolean,
        val secretUnreadable: List<String>
    )

    data class View(
        val summary: String,
        val rows: List<Row>,
        val runtimeMissing: Boolean,
        val loadError: String?,
        val wakeLock: Boolean
    )

    fun view(block: Map<*, *>?, stateLabel: (String) -> String): View {
        if (block == null) {
            return View("", emptyList(), runtimeMissing = false, loadError = null, wakeLock = false)
        }
        val apps = (block["apps"] as? List<*>)
            ?.mapNotNull { it as? Map<*, *> }
            ?: emptyList()
        val rows = apps.map { row(it, stateLabel) }
        val count = (block["count"] as? Number)?.toInt() ?: rows.size
        return View(
            summary = summary(count, block["maxApps"], block["portRange"]),
            rows = rows,
            runtimeMissing = block["runtimePresent"] == false,
            loadError = block["loadError"] as? String,
            wakeLock = block["wakeLock"] == true
        )
    }

    private fun row(raw: Map<*, *>, stateLabel: (String) -> String): Row {
        val state = (raw["state"] as? String) ?: "STOPPED"
        val health = (raw["health"] as? String) ?: "UNKNOWN"
        val port = (raw["port"] as? Number)?.toInt()
        val parts = ArrayList<String>(3)
        parts.add(stateLabel(state))
        if (port != null) parts.add(port.toString())
        parts.add("health ${health.lowercase()}")
        val secrets = (raw["secretUnreadable"] as? List<*>)
            ?.mapNotNull { it as? String }
            ?: emptyList()
        if (secrets.isNotEmpty()) parts.add("secret unreadable")
        return Row(
            id = (raw["id"] as? String).orEmpty(),
            title = (raw["title"] as? String) ?: (raw["id"] as? String).orEmpty(),
            detail = parts.joinToString(" \u00b7 "),
            lamp = lamp(state, health),
            state = state,
            port = port,
            quarantined = state == "QUARANTINED",
            secretUnreadable = secrets
        )
    }

    /**
     * Only a running program with a healthy probe is green.
     *
     * `STARTING` is grey because nothing has been measured yet, and a running
     * program whose probe failed is red — "the port is open" is not "it works".
     */
    fun lamp(state: String, health: String): Lamp = when {
        state == "RUNNING" && health == "UP" -> Lamp.ON
        state == "RUNNING" && health == "DOWN" -> Lamp.OFF
        state == "RUNNING" -> Lamp.UNKNOWN
        state == "STARTING" -> Lamp.UNKNOWN
        state == "BACKOFF" || state == "QUARANTINED" -> Lamp.OFF
        else -> Lamp.OFF
    }

    private fun summary(count: Int, max: Any?, range: Any?): String {
        val cap = (max as? Number)?.toInt()
        val ports = range as? String
        val head = if (cap != null) "$count/$cap" else count.toString()
        return if (ports != null) "$head \u00b7 ports $ports" else head
    }
}

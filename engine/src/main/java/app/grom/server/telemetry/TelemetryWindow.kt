// SPDX-License-Identifier: Apache-2.0
package app.grom.server.telemetry

/**
 * One thing a real phone did while the server was running (D120).
 *
 * These are the events a device test needs and a unit test cannot invent:
 * a Wi-Fi→mobile switch, the screen going off, memory pressure, battery drain.
 * A sample carries a **kind** and one numeric value, never an address, a name
 * or a message, so the window is safe to print from a bug report.
 */
enum class SampleKind(val wireName: String) {
    /** The default network changed. [TelemetrySample.value] is null. */
    NETWORK_CHANGE("network_change"),

    SCREEN_OFF("screen_off"),
    SCREEN_ON("screen_on"),

    /** [TelemetrySample.value] is the process RSS in bytes. */
    MEMORY("memory"),

    /** [TelemetrySample.value] is the battery percentage, 0..100. */
    BATTERY("battery"),

    /** The service was brought back after the system stopped it. */
    PROCESS_RESTART("process_restart"),

    /** A relay/forward was re-established. */
    RELAY_RECONNECT("relay_reconnect");

    companion object {
        fun fromWire(raw: String?): SampleKind? =
            entries.firstOrNull { it.wireName == raw?.trim() }
    }
}

data class TelemetrySample(
    val kind: SampleKind,
    val atMs: Long,
    val value: Long? = null
) {
    fun toJson(): Map<String, Any?> = linkedMapOf(
        "kind" to kind.wireName,
        "atMs" to atMs,
        "value" to value
    )
}

/**
 * A bounded, in-memory window of device samples (D120).
 *
 * It exists so "did the server survive the screen going off, and what did it
 * cost?" has an answer taken from the device instead of from hope. It is not a
 * logger and it does not persist: an unbounded telemetry file is its own
 * battery and privacy problem, and a bug report needs the last few hours, not
 * the last few weeks.
 *
 * The window is bounded in three ways — count, age and value range — so a hostile
 * or buggy caller cannot grow it without bound or record nonsense.
 */
class TelemetryWindow(
    private val maxSamples: Int = MAX_SAMPLES,
    private val retainMs: Long = RETAIN_MS
) {

    private val samples = ArrayDeque<TelemetrySample>()

    /** Records one sample. Returns false when the input is refused. */
    @Synchronized
    fun record(kind: SampleKind, value: Long? = null, atMs: Long = System.currentTimeMillis()): Boolean {
        if (atMs < 0) return false
        val normalised = when (kind) {
            SampleKind.MEMORY -> value?.takeIf { it in 0..MAX_MEMORY_BYTES }
            SampleKind.BATTERY -> value?.takeIf { it in 0..100 }
            else -> null
        }
        // MEMORY and BATTERY need a value; the others must not pretend to have one.
        if ((kind == SampleKind.MEMORY || kind == SampleKind.BATTERY) && normalised == null) {
            return false
        }
        prune(atMs)
        samples.addLast(TelemetrySample(kind, atMs, normalised))
        while (samples.size > maxSamples) samples.removeFirst()
        return true
    }

    /** Drops samples older than the window. Returns how many were removed. */
    @Synchronized
    fun prune(nowMs: Long = System.currentTimeMillis()): Int {
        val before = samples.size
        while (samples.isNotEmpty() && nowMs - samples.first().atMs > retainMs) {
            samples.removeFirst()
        }
        return before - samples.size
    }

    @Synchronized
    fun size(): Int = samples.size

    @Synchronized
    fun recent(limit: Int = 64): List<TelemetrySample> =
        if (limit <= 0) emptyList() else samples.toList().takeLast(limit)

    /**
     * An aggregate for the status line: counts, memory range, battery delta and
     * the last network change. No addresses, no secrets.
     */
    @Synchronized
    fun snapshot(nowMs: Long = System.currentTimeMillis()): Map<String, Any?> {
        prune(nowMs)
        val all = samples.toList()
        val memory = all.filter { it.kind == SampleKind.MEMORY }.mapNotNull { it.value }
        val battery = all.filter { it.kind == SampleKind.BATTERY }.mapNotNull { it.value }
        val lastNetwork = all.lastOrNull { it.kind == SampleKind.NETWORK_CHANGE }
        return linkedMapOf(
            "samples" to all.size,
            "networkChanges" to all.count { it.kind == SampleKind.NETWORK_CHANGE },
            "screenOff" to all.count { it.kind == SampleKind.SCREEN_OFF },
            "processRestarts" to all.count { it.kind == SampleKind.PROCESS_RESTART },
            "relayReconnects" to all.count { it.kind == SampleKind.RELAY_RECONNECT },
            "memoryMinBytes" to memory.minOrNull(),
            "memoryMaxBytes" to memory.maxOrNull(),
            "batteryStart" to battery.firstOrNull(),
            "batteryEnd" to battery.lastOrNull(),
            // A drop of 20 points over a window is a real drain; the app decides
            // what to say. null when fewer than two samples exist.
            "batteryDelta" to if (battery.size >= 2) battery.last() - battery.first() else null,
            "lastNetworkChangeMs" to lastNetwork?.atMs
        )
    }

    companion object {
        /** About a day at one sample every few minutes. */
        const val MAX_SAMPLES: Int = 256
        const val RETAIN_MS: Long = 24 * 60 * 60 * 1000L

        /** 4 GiB; anything above is a units mistake, not this process. */
        const val MAX_MEMORY_BYTES: Long = 4L * 1024 * 1024 * 1024
    }
}

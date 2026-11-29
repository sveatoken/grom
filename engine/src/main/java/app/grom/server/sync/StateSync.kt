// SPDX-License-Identifier: Apache-2.0
package app.grom.server.sync

/**
 * One versioned fact in the shared state (D119).
 *
 * The state is a map of opaque, **non-secret** values — settings, labels,
 * counters, a contact's display name. It is not a vault: sealed content belongs
 * in the mailbox (D118), and a caller that put a secret here would find it in
 * every export. [StateSync.valid] refuses the shapes that are usually secrets
 * (a private-key header, a bearer token) so the mistake is caught at merge time
 * instead of leaking later.
 *
 * [version] is the ordering authority; [updatedAtMs] and [deviceId] only break
 * ties. A tombstone ([deleted]) carries no value and wins by the same rules, so
 * a delete on one device is not resurrected by an older copy on another.
 */
data class SyncEntry(
    val key: String,
    val value: String,
    val version: Long,
    val updatedAtMs: Long,
    val deviceId: String,
    val deleted: Boolean = false
) {

    fun toJson(): Map<String, Any?> = linkedMapOf(
        "key" to key,
        "value" to value,
        "version" to version,
        "updatedAtMs" to updatedAtMs,
        "deviceId" to deviceId,
        "deleted" to deleted
    )
}

/** What a merge changed. */
data class MergeResult(
    val entries: List<SyncEntry>,
    /** Keys the remote introduced. */
    val added: Int,
    /** Keys whose winning entry changed. */
    val updated: Int,
    /** Entries refused as malformed, secret-shaped or over the bound. */
    val rejected: Int
)

/**
 * Merges two versions of a small shared state (D119).
 *
 * This is the part of multi-device sync that is easy to get wrong and cheap to
 * test, so it is pure Kotlin with a total order:
 *
 *  1. Higher [SyncEntry.version] wins.
 *  2. On a tie, the later [SyncEntry.updatedAtMs] wins.
 *  3. On a tie, the greater [SyncEntry.deviceId] wins — an arbitrary but
 *     *deterministic* choice, so two devices merging the same pair always end up
 *     with the same map. Without this rule a merge is not commutative, and two
 *     phones would disagree forever.
 *
 * The merge is idempotent and commutative, which is what a retrying sync needs:
 * applying the same batch twice changes nothing, and order of arrival does not
 * matter.
 */
object StateSync {

    const val MAX_ENTRIES: Int = 1024
    const val MAX_KEY_CHARS: Int = 64
    const val MAX_VALUE_CHARS: Int = 4096
    const val MAX_DEVICE_CHARS: Int = 64

    private val KEY = Regex("^[a-z0-9]([a-z0-9._-]{0,62}[a-z0-9])?$")

    /** Shapes that must never be synchronised, because they are secrets. */
    private val SECRET_MARKERS = listOf(
        "-----begin",
        "nsec1",
        "bearer ",
        "authorization:",
        "password=",
        "api_key=",
        "apikey=",
        "secret=",
        "token="
    )

    fun merge(local: List<SyncEntry>, remote: List<SyncEntry>): MergeResult {
        val winners = LinkedHashMap<String, SyncEntry>()
        var rejected = 0

        fun offer(entry: SyncEntry) {
            if (!valid(entry)) {
                rejected++
                return
            }
            val current = winners[entry.key]
            if (current == null || beats(entry, current)) winners[entry.key] = entry
        }

        local.forEach(::offer)
        remote.forEach(::offer)

        val localByKey = local.filter { valid(it) }.associateBy { it.key }
        var added = 0
        var updated = 0
        for ((key, winner) in winners) {
            val before = localByKey[key]
            when {
                before == null -> added++
                !same(before, winner) -> updated++
            }
        }

        // A hard bound, applied deterministically by key so every device keeps
        // the same subset. Dropping is counted rather than silent.
        val ordered = winners.entries.sortedBy { it.key }
        val kept = if (ordered.size <= MAX_ENTRIES) {
            ordered
        } else {
            rejected += ordered.size - MAX_ENTRIES
            ordered.take(MAX_ENTRIES)
        }
        return MergeResult(
            entries = kept.map { it.value },
            added = added,
            updated = updated,
            rejected = rejected
        )
    }

    /** True when [left] should replace [right] under the total order. */
    fun beats(left: SyncEntry, right: SyncEntry): Boolean = when {
        left.version != right.version -> left.version > right.version
        left.updatedAtMs != right.updatedAtMs -> left.updatedAtMs > right.updatedAtMs
        else -> left.deviceId > right.deviceId
    }

    /** Structural equality of the fields that matter; `value` for a tombstone is empty. */
    fun same(left: SyncEntry, right: SyncEntry): Boolean =
        left.key == right.key &&
            left.value == right.value &&
            left.version == right.version &&
            left.updatedAtMs == right.updatedAtMs &&
            left.deviceId == right.deviceId &&
            left.deleted == right.deleted

    /** A well-formed, non-secret entry. */
    fun valid(entry: SyncEntry): Boolean {
        if (!KEY.matches(entry.key)) return false
        if (entry.version < 0 || entry.updatedAtMs < 0) return false
        if (entry.deviceId.isEmpty() || entry.deviceId.length > MAX_DEVICE_CHARS) return false
        if (entry.deviceId.any { it.isISOControl() }) return false
        if (entry.deleted) {
            // A tombstone that carries text is not a delete; it is a payload
            // hidden in the delete channel.
            if (entry.value.isNotEmpty()) return false
        } else {
            if (entry.value.length > MAX_VALUE_CHARS) return false
            val lower = entry.value.lowercase()
            if (SECRET_MARKERS.any { lower.contains(it) }) return false
        }
        return true
    }
}

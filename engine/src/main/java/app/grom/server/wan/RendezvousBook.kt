// SPDX-License-Identifier: Apache-2.0
package app.grom.server.wan

/**
 * The bounded set of signed rendezvous claims this node currently believes
 * (D117).
 *
 * This is the receive side of the rendezvous layer: a relay node, or a peer
 * that fetched a handful of records, hands them here. The book applies one rule
 * — **the highest sequence wins, and only while it is fresh** — so a replayed
 * old record cannot move a peer back to an address it abandoned, and an expired
 * one cannot keep winning.
 *
 * The book stores no content and no secret: every entry is public data that its
 * owner signed, and [MAX_ENTRIES] bounds what a hostile relay can make this
 * node remember.
 */
class RendezvousBook(
    private val maxEntries: Int = MAX_ENTRIES
) {

    /** What [offer] decided. Only the two `ACCEPTED_*` values change the book. */
    enum class Offer {
        /** A record for an identity the book did not hold. */
        ACCEPTED_NEW,

        /** A strictly newer record replaced an older one. */
        ACCEPTED_NEWER,

        /** The record was malformed, expired or its signature did not verify. */
        REJECTED_INVALID,

        /** An older (or conflicting) record was refused; the book is unchanged. */
        REJECTED_STALE,

        /** The same record arrived twice; idempotent, no change. */
        REJECTED_DUPLICATE,

        /** The book is full of fresh entries; nothing was evicted to make room. */
        REJECTED_FULL
    }

    private val entries = LinkedHashMap<String, RendezvousRecord>()
    private var rejectedInvalid: Long = 0
    private var rejectedStale: Long = 0

    /** Offers one record at [nowMs]. Never throws for hostile input. */
    @Synchronized
    fun offer(record: RendezvousRecord, nowMs: Long = System.currentTimeMillis()): Offer {
        prune(nowMs)
        if (!record.verify(nowMs)) {
            rejectedInvalid++
            return Offer.REJECTED_INVALID
        }
        val existing = entries[record.nodeId]
        if (existing != null && existing.isFresh(nowMs)) {
            when {
                record.sequence < existing.sequence -> {
                    rejectedStale++
                    return Offer.REJECTED_STALE
                }
                // Same sequence is either the same document (idempotent) or a
                // disagreement. Two different documents claiming one sequence
                // is not something the book may resolve: picking either would
                // let a relay choose which address a peer is presumed at.
                record.sequence == existing.sequence ->
                    return if (record.signature == existing.signature) {
                        Offer.REJECTED_DUPLICATE
                    } else {
                        rejectedStale++
                        Offer.REJECTED_STALE
                    }
                else -> Unit
            }
        }
        val isNew = existing == null || !existing.isFresh(nowMs)
        if (isNew && entries.size >= maxEntries) return Offer.REJECTED_FULL
        entries[record.nodeId] = record
        return if (isNew) Offer.ACCEPTED_NEW else Offer.ACCEPTED_NEWER
    }

    /** The freshest record for [nodeId], or null when none is current. */
    @Synchronized
    fun lookup(nodeId: String, nowMs: Long = System.currentTimeMillis()): RendezvousRecord? {
        val record = entries[nodeId] ?: return null
        if (!record.isFresh(nowMs)) {
            entries.remove(nodeId)
            return null
        }
        return record
    }

    /** The endpoints to try for [nodeId]; empty when the identity is not known. */
    @Synchronized
    fun endpointsFor(nodeId: String, nowMs: Long = System.currentTimeMillis()): List<WanEndpoint> =
        lookup(nodeId, nowMs)?.endpoints.orEmpty()

    /** Drops expired entries. Returns how many were removed. */
    @Synchronized
    fun prune(nowMs: Long = System.currentTimeMillis()): Int {
        val before = entries.size
        entries.entries.removeAll { !it.value.isFresh(nowMs) }
        return before - entries.size
    }

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun nodeIds(nowMs: Long = System.currentTimeMillis()): List<String> {
        prune(nowMs)
        return entries.keys.toList()
    }

    /** Counts for a status line. No address ever leaves this object here. */
    @Synchronized
    fun counters(): Map<String, Any?> = linkedMapOf(
        "entries" to entries.size,
        "rejectedInvalid" to rejectedInvalid,
        "rejectedStale" to rejectedStale
    )

    companion object {
        /** A relay may hold many peers, but this device only needs a few. */
        const val MAX_ENTRIES: Int = 128
    }
}

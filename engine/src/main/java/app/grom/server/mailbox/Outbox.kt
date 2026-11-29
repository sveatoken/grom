// SPDX-License-Identifier: Apache-2.0
package app.grom.server.mailbox

/**
 * Where one outbound message stands (D118).
 */
enum class DeliveryState {
    /** Waiting for its next attempt. */
    PENDING,

    /** Handed to the transport; an ACK or a NACK is expected. */
    IN_FLIGHT,

    /** The recipient acknowledged it. Terminal. */
    DELIVERED,

    /** Its TTL ran out or the retry budget was spent. Terminal. */
    EXPIRED
}

/** One message in the retry queue, with its retry bookkeeping. */
data class OutboxEntry(
    val envelope: MailboxEnvelope,
    val state: DeliveryState,
    val attempts: Int,
    val nextAttemptAtMs: Long,
    /** Insertion order; smaller is older and must be delivered first. */
    val sequence: Long
) {
    fun isTerminal(): Boolean = state == DeliveryState.DELIVERED || state == DeliveryState.EXPIRED
}

/** What [Outbox.enqueue] decided. */
enum class EnqueueResult {
    ACCEPTED,
    DUPLICATE,
    FULL,
    INVALID,
    EXPIRED
}

/**
 * The sender's retry queue (D118).
 *
 * It is the half of store-and-forward that lives with the sender, and it exists
 * because a message can fail for reasons that fix themselves: the peer was
 * asleep, the relay was unreachable for a minute, mobile data was switching.
 * The queue retries those, and only those — it never retries a message whose
 * TTL has run out, because a stale ciphertext is worthless to the recipient.
 *
 * Three guarantees, each one tested:
 *
 *  1. **Deduplication by message id.** Re-enqueuing a message the queue has
 *     already seen is a no-op, so a reconnect that replays a batch cannot send
 *     it twice.
 *  2. **Per-recipient order.** A message is not handed out while an older
 *     message to the same recipient is still waiting. That keeps one peer's
 *     stream in the order it was written, without letting a slow peer block a
 *     different one.
 *  3. **ACK before removal.** A message leaves the queue only when the
 *     recipient acknowledged it (or its life ran out). An `IN_FLIGHT` message
 *     that is never acknowledged returns to `PENDING` on the next attempt, so a
 *     lost ACK costs one duplicate attempt, never a lost message.
 *
 * The queue is in-memory on purpose: it is rebuilt from the durable mailbox on
 * restart (see [MailboxStore]), and keeping a second on-disk copy would create
 * two sources of truth for "was this delivered".
 */
class Outbox(
    private val maxEntries: Int = MailboxLimits.MAX_MESSAGES_PER_RECIPIENT,
    /**
     * When supplied, terminal entries are also removed from the durable
     * mailbox — the relay's delivery loop wants exactly that, and a sender that
     * only queues locally can pass null.
     */
    private val store: MailboxStore? = null
) {

    private val entries = LinkedHashMap<String, OutboxEntry>()
    private var nextSequence: Long = 1L

    /** Adds a message. Duplicate ids are reported, never inserted twice. */
    @Synchronized
    fun enqueue(envelope: MailboxEnvelope, nowMs: Long = System.currentTimeMillis()): EnqueueResult {
        if (!envelope.validate()) return EnqueueResult.INVALID
        if (envelope.isExpired(nowMs)) return EnqueueResult.EXPIRED
        if (entries.containsKey(envelope.id)) return EnqueueResult.DUPLICATE
        if (entries.size >= maxEntries) return EnqueueResult.FULL
        if (store != null) {
            when (store.put(envelope, nowMs)) {
                PutResult.FULL -> return EnqueueResult.FULL
                PutResult.INVALID -> return EnqueueResult.INVALID
                PutResult.EXPIRED -> return EnqueueResult.EXPIRED
                PutResult.ACCEPTED, PutResult.DUPLICATE -> Unit
            }
        }
        entries[envelope.id] = OutboxEntry(
            envelope = envelope,
            state = DeliveryState.PENDING,
            attempts = 0,
            nextAttemptAtMs = nowMs,
            sequence = nextSequence++
        )
        return EnqueueResult.ACCEPTED
    }

    /**
     * The messages to hand out now, oldest first, honouring per-recipient order.
     *
     * An entry blocked behind an earlier message to the same recipient is
     * skipped — and its own `nextAttemptAtMs` is left alone, so it becomes due
     * as soon as the head is delivered.
     */
    @Synchronized
    fun due(nowMs: Long = System.currentTimeMillis(), limit: Int = DEFAULT_BATCH): List<OutboxEntry> {
        if (limit <= 0) return emptyList()
        expireStale(nowMs)
        // The earliest still-open sequence per recipient is the head of line.
        val heads = HashMap<String, Long>()
        for (entry in entries.values) {
            if (entry.isTerminal()) continue
            val current = heads[entry.envelope.recipientNodeId]
            if (current == null || entry.sequence < current) {
                heads[entry.envelope.recipientNodeId] = entry.sequence
            }
        }
        val out = ArrayList<OutboxEntry>(limit)
        for (entry in entries.values.sortedBy { it.sequence }) {
            if (out.size >= limit) break
            if (entry.state != DeliveryState.PENDING) continue
            if (entry.nextAttemptAtMs > nowMs) continue
            if (heads[entry.envelope.recipientNodeId] != entry.sequence) continue
            out.add(entry)
        }
        return out
    }

    /** Marks an entry as handed to the transport. Unknown ids are ignored. */
    @Synchronized
    fun markInFlight(id: String): Boolean {
        val entry = entries[id] ?: return false
        if (entry.state != DeliveryState.PENDING) return false
        entries[id] = entry.copy(state = DeliveryState.IN_FLIGHT)
        return true
    }

    /**
     * The recipient acknowledged the message. Removes it from the durable
     * mailbox too, when one is attached. A duplicate ACK is harmless.
     */
    @Synchronized
    fun ack(id: String): Boolean {
        val entry = entries[id] ?: return false
        if (entry.isTerminal()) return false
        entries[id] = entry.copy(state = DeliveryState.DELIVERED)
        store?.remove(entry.envelope.recipientNodeId, id)
        return true
    }

    /**
     * The attempt failed. Returns the entry's state after the decision, so the
     * caller can tell "retry later" from "give up".
     */
    @Synchronized
    fun nack(id: String, nowMs: Long = System.currentTimeMillis()): DeliveryState? {
        val entry = entries[id] ?: return null
        if (entry.isTerminal()) return entry.state
        val attempts = entry.attempts + 1
        if (attempts >= MailboxLimits.MAX_ATTEMPTS || entry.envelope.isExpired(nowMs)) {
            entries[id] = entry.copy(state = DeliveryState.EXPIRED, attempts = attempts)
            store?.remove(entry.envelope.recipientNodeId, id)
            return DeliveryState.EXPIRED
        }
        val backoff = backoffFor(attempts)
        entries[id] = entry.copy(
            state = DeliveryState.PENDING,
            attempts = attempts,
            nextAttemptAtMs = nowMs + backoff
        )
        return DeliveryState.PENDING
    }

    /** The current entry for [id], or null. */
    @Synchronized
    fun get(id: String): OutboxEntry? = entries[id]

    @Synchronized
    fun pending(): Int = entries.values.count { !it.isTerminal() }

    @Synchronized
    fun size(): Int = entries.size

    /** Counters for a status line. No ids and no addresses. */
    @Synchronized
    fun counters(): Map<String, Any?> = linkedMapOf(
        "queued" to entries.values.count { it.state == DeliveryState.PENDING },
        "inFlight" to entries.values.count { it.state == DeliveryState.IN_FLIGHT },
        "delivered" to entries.values.count { it.state == DeliveryState.DELIVERED },
        "expired" to entries.values.count { it.state == DeliveryState.EXPIRED }
    )

    /** Drops terminal entries, bounding memory once they are no longer useful. */
    @Synchronized
    fun compact(): Int {
        val before = entries.size
        entries.entries.removeAll { it.value.isTerminal() }
        return before - entries.size
    }

    private fun expireStale(nowMs: Long) {
        for ((id, entry) in entries.toList()) {
            if (!entry.isTerminal() && entry.envelope.isExpired(nowMs)) {
                entries[id] = entry.copy(state = DeliveryState.EXPIRED)
                store?.remove(entry.envelope.recipientNodeId, id)
            }
        }
    }

    companion object {

        /** How many messages one sweep hands to the transport. */
        const val DEFAULT_BATCH: Int = 16

        /**
         * Exponential backoff: 15 s, 30 s, 1 min, 2 min … capped at 30 min.
         * Shift is bounded so a large attempt count cannot overflow.
         */
        fun backoffFor(attempts: Int): Long {
            if (attempts <= 0) return 0L
            val shift = (attempts - 1).coerceIn(0, 20)
            val base = MailboxLimits.BASE_BACKOFF_MS shl shift
            return base.coerceAtMost(MailboxLimits.MAX_BACKOFF_MS)
        }
    }
}

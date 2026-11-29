// SPDX-License-Identifier: Apache-2.0
package app.grom.server.mailbox

import app.grom.server.http.Json
import app.grom.server.http.JsonParser
import java.io.File

/**
 * What [MailboxStore.put] decided. Only [ACCEPTED] changes the store.
 */
enum class PutResult {
    ACCEPTED,
    DUPLICATE,
    EXPIRED,
    FULL,
    INVALID
}

/**
 * Where an offline mailbox actually lives (D118).
 *
 * The interface exists so the pure outbox and the tests do not depend on a
 * directory. The only production implementation is [FileMailboxStore].
 */
interface MailboxStore {

    fun put(envelope: MailboxEnvelope, nowMs: Long = System.currentTimeMillis()): PutResult

    /** Current, non-expired envelopes for [recipientNodeId], oldest first. */
    fun list(recipientNodeId: String, nowMs: Long = System.currentTimeMillis()): List<MailboxEnvelope>

    /** Deletes one envelope after delivery. Returns false when it was absent. */
    fun remove(recipientNodeId: String, id: String): Boolean

    fun removeAll(recipientNodeId: String): Int

    fun pruneExpired(nowMs: Long = System.currentTimeMillis()): Int

    /** What this mailbox holds, measured at [nowMs] (injectable for tests). */
    fun counters(nowMs: Long = System.currentTimeMillis()): Map<String, Any?>
}

/**
 * A mailbox on the filesystem.
 *
 * One directory per recipient, one file per message, written with the same
 * temp-then-rename discipline every other store in this project uses (D40): a
 * process killed mid-write leaves a `.tmp` file, never a half-readable message.
 *
 * The store enforces the limits from [MailboxLimits] and returns [PutResult]
 * instead of throwing, because "the mailbox is full" is a normal answer to a
 * sender, not a server fault. A corrupt file is skipped, counted, and otherwise
 * ignored — a relay that refuses to start because one file is damaged is worse
 * than one that serves the rest.
 */
class FileMailboxStore(private val root: File) : MailboxStore {

    init {
        root.mkdirs()
    }

    override fun put(envelope: MailboxEnvelope, nowMs: Long): PutResult {
        if (!envelope.validate()) return PutResult.INVALID
        if (envelope.isExpired(nowMs)) return PutResult.EXPIRED

        val directory = recipientDir(envelope.recipientNodeId) ?: return PutResult.INVALID
        val target = File(directory, "${envelope.id}.json")
        if (target.exists()) return PutResult.DUPLICATE

        pruneExpired(nowMs)
        val current = read(directory, envelope.recipientNodeId, nowMs)
        if (current.size >= MailboxLimits.MAX_MESSAGES_PER_RECIPIENT) return PutResult.FULL
        val bytes = current.sumOf { it.sizeBytes() }
        if (bytes + envelope.sizeBytes() > MailboxLimits.MAX_BYTES_PER_RECIPIENT) return PutResult.FULL

        directory.mkdirs()
        val temp = File(directory, "${envelope.id}.tmp")
        return try {
            temp.writeText(Json.encode(envelope.toJson()))
            if (!temp.renameTo(target)) {
                temp.delete()
                PutResult.INVALID
            } else {
                PutResult.ACCEPTED
            }
        } catch (error: Exception) {
            temp.delete()
            PutResult.INVALID
        }
    }

    override fun list(recipientNodeId: String, nowMs: Long): List<MailboxEnvelope> {
        val directory = recipientDir(recipientNodeId) ?: return emptyList()
        return read(directory, recipientNodeId, nowMs)
    }

    override fun remove(recipientNodeId: String, id: String): Boolean {
        val directory = recipientDir(recipientNodeId) ?: return false
        if (!MailboxEnvelope.ID.matches(id)) return false
        val file = File(directory, "$id.json")
        val removed = file.delete()
        // An empty directory is noise; removing it keeps `counters` honest.
        runCatching { directory.delete() }
        return removed
    }

    override fun removeAll(recipientNodeId: String): Int {
        val directory = recipientDir(recipientNodeId) ?: return 0
        val files = directory.listFiles() ?: return 0
        var removed = 0
        for (file in files) {
            if (file.isFile && file.delete()) removed++
        }
        runCatching { directory.delete() }
        return removed
    }

    override fun pruneExpired(nowMs: Long): Int {
        var removed = 0
        val directories = root.listFiles()?.filter { it.isDirectory }.orEmpty()
        for (directory in directories) {
            val recipient = directory.name
            if (!app.grom.server.wan.RendezvousRecord.NODE_ID.matches(recipient)) continue
            val files = directory.listFiles()?.filter { it.isFile && it.name.endsWith(".tmp") }
                .orEmpty()
            // A `.tmp` older than the TTL can only be debris from a killed write.
            for (temp in files) {
                if (nowMs - temp.lastModified() > MailboxLimits.MAX_TTL_MS) {
                    if (temp.delete()) removed++
                }
            }
            for (envelope in read(directory, recipient, nowMs, keepExpired = true)) {
                if (envelope.isExpired(nowMs)) {
                    if (File(directory, "${envelope.id}.json").delete()) removed++
                }
            }
            runCatching { directory.delete() }
        }
        return removed
    }

    override fun counters(nowMs: Long): Map<String, Any?> {
        var messages = 0
        var bytes = 0
        var recipients = 0
        for (directory in root.listFiles()?.filter { it.isDirectory }.orEmpty()) {
            val recipient = directory.name
            if (!app.grom.server.wan.RendezvousRecord.NODE_ID.matches(recipient)) continue
            val current = read(directory, recipient, nowMs)
            if (current.isEmpty()) continue
            recipients++
            messages += current.size
            bytes += current.sumOf { it.sizeBytes() }
        }
        return linkedMapOf(
            "recipients" to recipients,
            "messages" to messages,
            "bytes" to bytes
        )
    }

    // ---------------------------------------------------------------- helpers

    private fun read(
        directory: File,
        recipientNodeId: String,
        nowMs: Long,
        keepExpired: Boolean = false
    ): List<MailboxEnvelope> {
        val files = directory.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }
            .orEmpty()
        val envelopes = ArrayList<MailboxEnvelope>(files.size)
        for (file in files) {
            val document = runCatching { JsonParser.parseObjectOrNull(file.readText()) }.getOrNull()
                ?: continue
            val envelope = MailboxEnvelope.fromJson(document) ?: continue
            // The directory is the authority for the recipient, so a document
            // cannot be filed under the wrong peer by rewriting its body.
            if (envelope.recipientNodeId != recipientNodeId) continue
            if (!keepExpired && envelope.isExpired(nowMs)) continue
            envelopes.add(envelope)
        }
        // Oldest first, then by id — a total order so two callers agree.
        envelopes.sortWith(compareBy({ it.createdAtMs }, { it.id }))
        return envelopes
    }

    private fun recipientDir(recipientNodeId: String): File? {
        if (!app.grom.server.wan.RendezvousRecord.NODE_ID.matches(recipientNodeId)) return null
        return File(root, recipientNodeId)
    }
}

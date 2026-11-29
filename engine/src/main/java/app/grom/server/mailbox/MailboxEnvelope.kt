// SPDX-License-Identifier: Apache-2.0
package app.grom.server.mailbox

import app.grom.server.wan.RendezvousRecord
import java.util.Base64

/**
 * One message held for a peer that is offline (D118).
 *
 * The envelope is **ciphertext only by construction**: it has no field in which
 * application data could be stored, and [fromJson] rejects a document that
 * carries one of the obvious plaintext keys. Grom cannot verify that the bytes
 * are encrypted — it does not hold the key, and it never should — but it can
 * guarantee that nothing it *writes* is readable, and it can refuse to accept a
 * document shaped like plaintext.
 *
 * That distinction is the honest boundary of a relay: the endpoint is a courier,
 * not a reader. A malicious operator can refuse to deliver, delay or drop a
 * message; it cannot read one without the peer's key, and it cannot forge one
 * without the sender's key (the sender's identity is checked when the envelope
 * is accepted against the signed transport, and `senderNodeId` is what the
 * recipient compares).
 */
data class MailboxEnvelope(
    /** 32–64 lowercase hex; unique per message and used for dedupe and ACK. */
    val id: String,
    val senderNodeId: String,
    val recipientNodeId: String,
    /** Base64 (standard or URL alphabet) of the sealed payload. */
    val ciphertext: String,
    /** Base64 of the 12–24 byte AEAD nonce. */
    val nonce: String,
    val createdAtMs: Long,
    val expiresAtMs: Long
) {

    /** Approximate stored size, used to bound a mailbox. */
    fun sizeBytes(): Int = ciphertext.length + nonce.length + 96

    fun isExpired(nowMs: Long): Boolean = nowMs >= expiresAtMs

    /**
     * True when every field is well-formed.
     *
     * [ciphertextBytes] is the decoded length, so the bound is on what is
     * stored, not on the length of its base64 spelling.
     */
    fun validate(): Boolean {
        if (!ID.matches(id)) return false
        if (!RendezvousRecord.NODE_ID.matches(senderNodeId)) return false
        if (!RendezvousRecord.NODE_ID.matches(recipientNodeId)) return false
        if (senderNodeId == recipientNodeId) return false
        if (createdAtMs < 0 || expiresAtMs <= createdAtMs) return false
        if (expiresAtMs - createdAtMs > MailboxLimits.MAX_TTL_MS) return false
        val payload = decode(ciphertext) ?: return false
        if (payload.isEmpty() || payload.size > MailboxLimits.MAX_CIPHERTEXT_BYTES) return false
        val iv = decode(nonce) ?: return false
        if (iv.size !in MailboxLimits.MIN_NONCE_BYTES..MailboxLimits.MAX_NONCE_BYTES) return false
        return true
    }

    /** The public projection: there is nothing here to redact. */
    fun toJson(): Map<String, Any?> = linkedMapOf(
        "id" to id,
        "senderNodeId" to senderNodeId,
        "recipientNodeId" to recipientNodeId,
        "ciphertext" to ciphertext,
        "nonce" to nonce,
        "createdAtMs" to createdAtMs,
        "expiresAtMs" to expiresAtMs
    )

    companion object {

        val ID = Regex("^[0-9a-f]{32,64}$")

        /**
         * Keys that mean a caller tried to hand the relay plaintext. The list is
         * short on purpose: it names the fields a naive API would use, and the
         * *shape* of the type is the real guarantee.
         */
        private val PLAINTEXT_KEYS = setOf(
            "text", "body", "content", "message", "plaintext", "payload", "data", "secret"
        )

        fun fromJson(body: Map<String, Any?>): MailboxEnvelope? {
            if (body.keys.any { it.lowercase() in PLAINTEXT_KEYS }) return null
            val id = body["id"] as? String ?: return null
            val sender = body["senderNodeId"] as? String ?: return null
            val recipient = body["recipientNodeId"] as? String ?: return null
            val ciphertext = body["ciphertext"] as? String ?: return null
            val nonce = body["nonce"] as? String ?: return null
            val createdAt = (body["createdAtMs"] as? Number)?.toLong() ?: return null
            val expiresAt = (body["expiresAtMs"] as? Number)?.toLong() ?: return null
            return MailboxEnvelope(
                id = id,
                senderNodeId = sender,
                recipientNodeId = recipient,
                ciphertext = ciphertext,
                nonce = nonce,
                createdAtMs = createdAt,
                expiresAtMs = expiresAt
            ).takeIf { it.validate() }
        }

        /** Builds a validated envelope, refusing anything malformed. */
        fun create(
            id: String,
            senderNodeId: String,
            recipientNodeId: String,
            ciphertext: ByteArray,
            nonce: ByteArray,
            createdAtMs: Long,
            ttlMs: Long = MailboxLimits.DEFAULT_TTL_MS
        ): MailboxEnvelope? {
            val envelope = MailboxEnvelope(
                id = id,
                senderNodeId = senderNodeId,
                recipientNodeId = recipientNodeId,
                ciphertext = Base64.getUrlEncoder().withoutPadding().encodeToString(ciphertext),
                nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(nonce),
                createdAtMs = createdAtMs,
                expiresAtMs = createdAtMs + ttlMs.coerceAtMost(MailboxLimits.MAX_TTL_MS)
            )
            return envelope.takeIf { it.validate() }
        }

        private fun decode(value: String): ByteArray? {
            for (decoder in listOf(Base64.getDecoder(), Base64.getUrlDecoder())) {
                runCatching { decoder.decode(value) }.getOrNull()?.let { return it }
            }
            return null
        }
    }
}

/** Limits shared by the store, the outbox and the tests. */
object MailboxLimits {

    /** Per sealed payload. A vault record is small; a blob is not a message. */
    const val MAX_CIPHERTEXT_BYTES: Int = 256 * 1024

    const val MIN_NONCE_BYTES: Int = 12
    const val MAX_NONCE_BYTES: Int = 24

    /** A message that could not be delivered in a day is not delivered by more waiting. */
    const val MAX_TTL_MS: Long = 24 * 60 * 60 * 1000L
    const val DEFAULT_TTL_MS: Long = 6 * 60 * 60 * 1000L

    /** Per recipient, so one correspondent cannot fill the disk. */
    const val MAX_MESSAGES_PER_RECIPIENT: Int = 512
    const val MAX_BYTES_PER_RECIPIENT: Int = 16 * 1024 * 1024

    /** The outbox retries with exponential backoff up to this many attempts. */
    const val MAX_ATTEMPTS: Int = 8
    const val BASE_BACKOFF_MS: Long = 15_000L
    const val MAX_BACKOFF_MS: Long = 30 * 60 * 1000L
}

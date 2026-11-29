// SPDX-License-Identifier: Apache-2.0
package app.grom.server.mailbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The ciphertext-only envelope (D118).
 *
 * The type has no field for plaintext, and [MailboxEnvelope.fromJson] refuses a
 * document shaped like one. That is the whole guarantee a relay can make about
 * data it cannot read.
 */
class MailboxEnvelopeTest {

    private val id = "ab".repeat(16)
    private val sender = "0123456789abcdef"
    private val recipient = "fedcba9876543210"
    private val now = 1_700_000_000_000L

    private fun envelope(
        ciphertext: ByteArray = ByteArray(64) { it.toByte() },
        nonce: ByteArray = ByteArray(12) { it.toByte() },
        ttlMs: Long = MailboxLimits.DEFAULT_TTL_MS
    ): MailboxEnvelope? = MailboxEnvelope.create(
        id = id,
        senderNodeId = sender,
        recipientNodeId = recipient,
        ciphertext = ciphertext,
        nonce = nonce,
        createdAtMs = now,
        ttlMs = ttlMs
    )

    @Test
    fun `a well formed envelope validates`() {
        val envelope = envelope()
        assertNotNull(envelope)
        assertTrue(envelope!!.validate())
        assertFalse(envelope.isExpired(now))
        assertTrue(envelope.sizeBytes() > 64)
    }

    @Test
    fun `a plaintext shaped document is refused`() {
        val base = envelope()!!.toJson().toMutableMap()
        for (key in listOf("text", "body", "content", "plaintext", "payload")) {
            base[key] = "hello"
            assertNull("accepted a '$key' field", MailboxEnvelope.fromJson(base))
            base.remove(key)
        }
        assertNotNull(MailboxEnvelope.fromJson(base))
    }

    @Test
    fun `an oversized ciphertext is refused`() {
        assertNull(envelope(ciphertext = ByteArray(MailboxLimits.MAX_CIPHERTEXT_BYTES + 1)))
    }

    @Test
    fun `a nonce outside the AEAD range is refused`() {
        assertNull(envelope(nonce = ByteArray(MailboxLimits.MIN_NONCE_BYTES - 1)))
        assertNull(envelope(nonce = ByteArray(MailboxLimits.MAX_NONCE_BYTES + 1)))
    }

    @Test
    fun `a ttl beyond the maximum is clamped`() {
        val envelope = envelope(ttlMs = MailboxLimits.MAX_TTL_MS * 4)!!
        assertEquals(now + MailboxLimits.MAX_TTL_MS, envelope.expiresAtMs)
    }

    @Test
    fun `a message addressed to its own sender is refused`() {
        assertNull(
            MailboxEnvelope.create(
                id = id,
                senderNodeId = sender,
                recipientNodeId = sender,
                ciphertext = ByteArray(8),
                nonce = ByteArray(12),
                createdAtMs = now
            )
        )
    }

    @Test
    fun `an envelope survives a json round trip`() {
        val original = envelope()!!
        assertEquals(original, MailboxEnvelope.fromJson(original.toJson()))
    }

    @Test
    fun `the projection carries no field a secret could hide in`() {
        val json = envelope()!!.toJson()
        assertEquals(
            setOf("id", "senderNodeId", "recipientNodeId", "ciphertext", "nonce", "createdAtMs", "expiresAtMs"),
            json.keys
        )
    }
}

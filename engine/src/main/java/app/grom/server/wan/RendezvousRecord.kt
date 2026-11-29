// SPDX-License-Identifier: Apache-2.0
package app.grom.server.wan

import app.grom.server.superserver.auth.Ed25519
import java.util.Base64

/**
 * A peer's claim: "this identity is currently reachable at these endpoints"
 * (D117).
 *
 * The record is **signed by the identity it names**, so a rendezvous node can
 * hold and hand out the record without being trusted: it cannot invent an
 * address for someone else's node id without that node's key. That is the whole
 * design — the rendezvous store is a *directory of signed claims*, never a
 * source of trust and never a holder of user content.
 *
 * What a record proves and what it does not:
 *
 *  * It proves the sender holds the private key for [publicKey], because
 *    [signature] verifies over the canonical bytes below.
 *  * It does **not** prove the endpoint actually forwards to that node. A
 *    hostile rendezvous node can withhold a record; it can also replay an old
 *    one, which is why [sequence] is monotone and [expiresAtMs] is short.
 *  * Passing this check is therefore a *hint*, exactly like a mesh LAN beacon
 *    (D103). The peer still has to answer the existing pairing handshake.
 */
data class RendezvousRecord(
    val nodeId: String,
    /** 64 lowercase hex characters: the 32-byte Ed25519 public key. */
    val publicKey: String,
    val endpoints: List<WanEndpoint>,
    val issuedAtMs: Long,
    val expiresAtMs: Long,
    /** Strictly increasing per identity; the book keeps the highest. */
    val sequence: Long,
    /** Base64 (standard or URL alphabet) of the 64-byte signature. */
    val signature: String
) {

    /** True when the record is still inside its window at [nowMs]. */
    fun isFresh(nowMs: Long): Boolean = nowMs in issuedAtMs..expiresAtMs

    /** True when every field is well-formed and the signature verifies. */
    fun verify(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!NODE_ID.matches(nodeId)) return false
        if (!PUBLIC_KEY_HEX.matches(publicKey)) return false
        if (issuedAtMs < 0 || expiresAtMs <= issuedAtMs) return false
        if (expiresAtMs - issuedAtMs > MAX_TTL_MS) return false
        if (sequence < 1) return false
        if (endpoints.isEmpty() || endpoints.size > MAX_ENDPOINTS) return false
        // Two entries for the same authority would make a signed document
        // ambiguous about what was actually signed.
        if (endpoints.map { it.authority() }.toSet().size != endpoints.size) return false
        if (!isFresh(nowMs)) return false

        val key = decodeHex(publicKey) ?: return false
        if (Ed25519.keyId(key) != nodeId) return false
        val sig = decodeBase64(signature) ?: return false
        return Ed25519.verify(key, canonicalBytes(), sig)
    }

    /**
     * The exact bytes the signature covers.
     *
     * Every field is length-delimited or fixed-width (hex ids, decimal
     * integers), so two different records cannot produce the same bytes — the
     * separator alone would allow `a\nb` vs `a` + `\nb` confusion.
     */
    fun canonicalBytes(): ByteArray {
        val text = buildString {
            append("grom-rendezvous/1\n")
            append(nodeId).append('\n')
            append(publicKey).append('\n')
            append(issuedAtMs).append('\n')
            append(expiresAtMs).append('\n')
            append(sequence).append('\n')
            append(endpoints.joinToString(",") { it.authority() }).append('\n')
        }
        return text.toByteArray(Charsets.UTF_8)
    }

    /** The public projection: safe to log, serve and export (no secrets exist). */
    fun toJson(): Map<String, Any?> = linkedMapOf(
        "nodeId" to nodeId,
        "publicKey" to publicKey,
        "endpoints" to endpoints.map { it.toJson() },
        "issuedAtMs" to issuedAtMs,
        "expiresAtMs" to expiresAtMs,
        "sequence" to sequence,
        "signature" to signature
    )

    /** Produces the signed record for [seed]; used by this node and by tests. */
    fun signed(seed: ByteArray, nowMs: Long = System.currentTimeMillis()): RendezvousRecord =
        signOver(
            seed = seed,
            nodeId = Ed25519.keyId(Ed25519.derivePublicKey(seed)),
            publicKeyHex = hex(Ed25519.derivePublicKey(seed)),
            endpoints = endpoints,
            issuedAtMs = nowMs,
            expiresAtMs = nowMs + DEFAULT_TTL_MS,
            sequence = sequence
        )

    companion object {

        val NODE_ID = Regex("^[0-9a-f]{16}$")
        private val PUBLIC_KEY_HEX = Regex("^[0-9a-f]{64}$")

        /** A record is valid for at most six hours; mobile addresses change. */
        const val MAX_TTL_MS: Long = 6 * 60 * 60 * 1000L

        /** The default window: short enough that a stale address stops winning. */
        const val DEFAULT_TTL_MS: Long = 10 * 60 * 1000L

        /** A signed document with more than a handful of endpoints is noise. */
        const val MAX_ENDPOINTS: Int = 4

        /** Builds and signs a record from parts. */
        fun signOver(
            seed: ByteArray,
            nodeId: String,
            publicKeyHex: String,
            endpoints: List<WanEndpoint>,
            issuedAtMs: Long,
            expiresAtMs: Long,
            sequence: Long
        ): RendezvousRecord {
            val unsigned = RendezvousRecord(
                nodeId = nodeId,
                publicKey = publicKeyHex,
                endpoints = endpoints,
                issuedAtMs = issuedAtMs,
                expiresAtMs = expiresAtMs,
                sequence = sequence,
                signature = ""
            )
            val signature = Ed25519.sign(seed, unsigned.canonicalBytes())
            return unsigned.copy(signature = Base64.getEncoder().encodeToString(signature))
        }

        fun fromJson(body: Map<String, Any?>): RendezvousRecord? {
            val nodeId = body["nodeId"] as? String ?: return null
            val publicKey = body["publicKey"] as? String ?: return null
            val issuedAt = (body["issuedAtMs"] as? Number)?.toLong() ?: return null
            val expiresAt = (body["expiresAtMs"] as? Number)?.toLong() ?: return null
            val sequence = (body["sequence"] as? Number)?.toLong() ?: return null
            val signature = body["signature"] as? String ?: return null
            val rawEndpoints = body["endpoints"] as? List<*> ?: return null
            val endpoints = rawEndpoints.mapNotNull { WanEndpoint.fromJson(it) }
            if (endpoints.size != rawEndpoints.size) return null
            return RendezvousRecord(
                nodeId = nodeId,
                publicKey = publicKey,
                endpoints = endpoints,
                issuedAtMs = issuedAt,
                expiresAtMs = expiresAt,
                sequence = sequence,
                signature = signature
            )
        }

        fun hex(bytes: ByteArray): String {
            val out = StringBuilder(bytes.size * 2)
            for (byte in bytes) {
                val value = byte.toInt() and 0xff
                out.append(HEX[value ushr 4]).append(HEX[value and 0x0f])
            }
            return out.toString()
        }

        fun decodeHex(text: String): ByteArray? {
            if (text.length % 2 != 0) return null
            val out = ByteArray(text.length / 2)
            for (index in out.indices) {
                val hi = Character.digit(text[index * 2], 16)
                val lo = Character.digit(text[index * 2 + 1], 16)
                if (hi < 0 || lo < 0) return null
                out[index] = ((hi shl 4) or lo).toByte()
            }
            return out
        }

        private fun decodeBase64(value: String): ByteArray? {
            for (decoder in listOf(Base64.getDecoder(), Base64.getUrlDecoder())) {
                runCatching { decoder.decode(value) }.getOrNull()?.let { return it }
            }
            return null
        }

        private const val HEX = "0123456789abcdef"
    }
}

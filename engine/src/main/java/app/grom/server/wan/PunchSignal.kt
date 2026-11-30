// SPDX-License-Identifier: Apache-2.0
package app.grom.server.wan

import app.grom.server.superserver.auth.Ed25519
import java.util.Base64

/**
 * One hole-punching signal, as exchanged through a rendezvous node (D117).
 *
 * A punch is a three-message exchange (`OFFER → ANSWER → CONFIRM`) that both
 * peers sign, so the rendezvous node cannot fabricate a participant even though
 * it forwards every message. Nothing in the exchange carries application data:
 * it exists only to get two peers to send one UDP datagram at each other's
 * observed address at the same time. Every byte of the actual vault traffic
 * continues to be the existing signed HTTP/JSON, on whatever path the punch
 * opened.
 *
 * [observed] is where a peer says it saw the sender arrive from. It is **not**
 * covered by the signature and is explicitly untrusted. It is carried in the
 * request body and forwarded by the rendezvous node (`GromRelay.Punch.parse`)
 * rather than derived from the socket, so it is a claim by the sender and not a
 * measurement; a hostile relay can rewrite it, and so can the sender. It is
 * carried so the other side can decide whether a direct path is plausible; it is
 * never the identity of the sender, which is [nodeId] plus the verified key.
 */
data class PunchSignal(
    val nodeId: String,
    val publicKey: String,
    /** 32–128 lowercase hex characters; chosen by the initiator, echoed back. */
    val sessionId: String,
    val kind: Kind,
    /** Where this side believes it can be reached; null when it does not know. */
    val endpoint: WanEndpoint?,
    /** Where the sender claims it was seen from. Unsigned and untrusted. */
    val observed: WanEndpoint? = null,
    val createdAtMs: Long,
    val signature: String
) {

    enum class Kind {
        /** The initiator asks the other side to punch back. */
        OFFER,

        /** The responder agrees and reports its own view. */
        ANSWER,

        /** The initiator closes the exchange after a datagram arrived. */
        CONFIRM;

        companion object {
            fun fromWire(raw: String?): Kind? =
                entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) }
        }
    }

    /** True inside the ±[WINDOW_MS] replay window around [nowMs]. */
    fun isFresh(nowMs: Long): Boolean = kotlin.math.abs(nowMs - createdAtMs) <= WINDOW_MS

    fun verify(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!RendezvousRecord.NODE_ID.matches(nodeId)) return false
        if (!PUBLIC_KEY_HEX.matches(publicKey)) return false
        if (!SESSION_ID.matches(sessionId)) return false
        if (createdAtMs < 0) return false
        if (!isFresh(nowMs)) return false
        val key = RendezvousRecord.decodeHex(publicKey) ?: return false
        if (Ed25519.keyId(key) != nodeId) return false
        val sig = decodeBase64(signature) ?: return false
        return Ed25519.verify(key, canonicalBytes(), sig)
    }

    fun canonicalBytes(): ByteArray {
        val text = buildString {
            append("grom-punch/1\n")
            append(nodeId).append('\n')
            append(publicKey).append('\n')
            append(sessionId).append('\n')
            append(kind.name.lowercase()).append('\n')
            append(endpoint?.authority() ?: "none").append('\n')
            append(createdAtMs).append('\n')
        }
        return text.toByteArray(Charsets.UTF_8)
    }

    /** The public projection: both endpoints are already known to the peer. */
    fun toJson(): Map<String, Any?> = linkedMapOf(
        "nodeId" to nodeId,
        "publicKey" to publicKey,
        "sessionId" to sessionId,
        "kind" to kind.name.lowercase(),
        "endpoint" to endpoint?.toJson(),
        "observed" to observed?.toJson(),
        "createdAtMs" to createdAtMs,
        "signature" to signature
    )

    /** Signs this signal; [observed] is deliberately not part of the signature. */
    fun sign(seed: ByteArray): PunchSignal {
        val publicKey = RendezvousRecord.hex(Ed25519.derivePublicKey(seed))
        val unsigned = copy(
            nodeId = Ed25519.keyId(Ed25519.derivePublicKey(seed)),
            publicKey = publicKey,
            signature = ""
        )
        val signature = Ed25519.sign(seed, unsigned.canonicalBytes())
        return unsigned.copy(signature = Base64.getEncoder().encodeToString(signature))
    }

    companion object {

        const val WINDOW_MS: Long = 120_000L

        private val PUBLIC_KEY_HEX = Regex("^[0-9a-f]{64}$")
        private val SESSION_ID = Regex("^[0-9a-f]{32,128}$")

        /**
         * The ordered exchange. `OFFER` opens, `ANSWER` only follows an `OFFER`
         * for the same session, `CONFIRM` only closes an `ANSWER`. Anything else
         * is a protocol violation the caller must drop.
         */
        fun acceptsAfter(previous: Kind?): Set<Kind> = when (previous) {
            null -> setOf(Kind.OFFER)
            Kind.OFFER -> setOf(Kind.ANSWER)
            Kind.ANSWER -> setOf(Kind.CONFIRM)
            Kind.CONFIRM -> emptySet()
        }

        fun fromJson(body: Map<String, Any?>): PunchSignal? {
            val nodeId = body["nodeId"] as? String ?: return null
            val publicKey = body["publicKey"] as? String ?: return null
            val sessionId = body["sessionId"] as? String ?: return null
            val kind = Kind.fromWire(body["kind"] as? String) ?: return null
            val endpoint = WanEndpoint.fromJson(body["endpoint"])
            val observed = WanEndpoint.fromJson(body["observed"])
            val createdAt = (body["createdAtMs"] as? Number)?.toLong() ?: return null
            val signature = body["signature"] as? String ?: return null
            return PunchSignal(
                nodeId = nodeId,
                publicKey = publicKey,
                sessionId = sessionId,
                kind = kind,
                endpoint = endpoint,
                observed = observed,
                createdAtMs = createdAt,
                signature = signature
            )
        }

        private fun decodeBase64(value: String): ByteArray? {
            for (decoder in listOf(Base64.getDecoder(), Base64.getUrlDecoder())) {
                runCatching { decoder.decode(value) }.getOrNull()?.let { return it }
            }
            return null
        }
    }
}

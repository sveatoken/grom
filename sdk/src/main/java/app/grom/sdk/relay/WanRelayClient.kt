// SPDX-License-Identifier: Apache-2.0
package app.grom.sdk.relay

import app.grom.sdk.connect.GromConnectClient
import app.grom.sdk.connect.GromConnectException
import app.grom.sdk.connect.GromHttpRequest
import app.grom.sdk.connect.GromHttpResponse
import app.grom.sdk.connect.GromJson
import app.grom.sdk.connect.GromSigner
import app.grom.sdk.connect.GromTransport
import app.grom.sdk.connect.UrlConnectionTransport
import java.security.MessageDigest
import java.util.Base64

/**
 * A client for the WAN relay — the rendezvous and mailbox node (D124, D125).
 *
 * The relay is the operator's own program (`tools/grom-relay`), not part of the
 * phone. This class is the *phone side* of that protocol: it publishes a signed
 * rendezvous claim, reads a peer's claim, forwards one punch signal, and drains
 * or acknowledges a mailbox. It stores nothing and decides nothing about what a
 * caller may do — the relay does that, and its refusals arrive as
 * [GromConnectException] with the relay's stable code.
 *
 * Three properties are deliberate:
 *
 *  * **No key material.** The client holds a [GromSigner] and the *public* half
 *    of the identity. A signing key never enters this class; it only asks the
 *    host to sign one canonical string (D72, D93).
 *  * **The relay URL is configuration.** The same class talks to a relay on
 *    loopback, on a VPS, or behind a Cloudflare Tunnel; only [baseUrl] changes
 *    (D122).
 *  * **A caller can only touch its own mailbox.** The path is built from the
 *    key id derived from the public key, and the constructor refuses a signer
 *    whose key id does not match it. There is no method that takes another
 *    node id for an inbox, so "read someone else's mailbox" is not expressible.
 *
 * The signed headers are exactly the data plane's scheme (D42, S5-R017),
 * plus `x-grom-public-key`, which is what makes the relay self-certifying: the
 * key id is a hash of that key, so no directory and no registration is needed.
 */
class WanRelayClient(
    baseUrl: String,
    /** 64 lowercase hex characters: the raw 32-byte Ed25519 public key. */
    publicKeyHex: String,
    private val signer: GromSigner,
    private val transport: GromTransport = UrlConnectionTransport(),
    /** Unix seconds, used for the signed `x-grom-timestamp` header. */
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
    /** 8–128 chars of `[A-Za-z0-9_-]`; one per signed request (S5-R018). */
    private val nonceFactory: () -> String = { GromConnectClient.randomNonce() }
) {

    /** `scheme://host:port`, with no path, query or credentials. */
    val baseUrl: String = GromConnectClient.normalizeBaseUrl(baseUrl)

    /** 64 lowercase hex characters, exactly as the relay stores it. */
    val publicKey: String = publicKeyHex.trim().lowercase()

    /** 16 lowercase hex characters, derived from [publicKey]. */
    val nodeId: String = keyIdFor(publicKey) ?: ""

    init {
        require(NODE_ID.matches(nodeId)) { "the public key is not a 32-byte Ed25519 key" }
        require(nodeId == signer.keyId) {
            "the signer's key id does not match the public key"
        }
    }

    // ------------------------------------------------------------------ publish

    /**
     * `POST /wan/v1/rendezvous`: announces where this node can be reached now.
     *
     * [record] is the signed claim (`RendezvousRecord.toJson()` on the engine
     * side). It carries its own signature, so the call adds none — the relay
     * verifies the record and cannot forge one.
     */
    fun publish(record: Map<String, Any?>): WanRelayReply =
        call("POST", RENDEZVOUS_PATH, GromJson.encode(record), signed = false)

    /** `GET /wan/v1/rendezvous/{nodeId}`: a peer's freshest claim, or null. */
    fun lookup(nodeId: String): Map<String, Any?>? {
        require(NODE_ID.matches(nodeId)) { "node ids are 16 lowercase hex characters" }
        val response = execute("GET", "$RENDEZVOUS_PATH/$nodeId", "", signed = false)
        // A missing claim is an answer, not a fault: the caller falls back to
        // the relay or to another path, and says so.
        if (response.status == 404) return null
        val document = objectOrThrow(requireOk(response), "the rendezvous answer")
        return asStringMap(document["record"])
            ?: throw GromConnectException(response.status, "BAD_RESPONSE", "no record in the answer")
    }

    // ------------------------------------------------------------------- signal

    /** `POST /wan/v1/signal`: stores one signed punch signal for a peer. */
    fun signal(signal: Map<String, Any?>): WanRelayReply =
        call("POST", SIGNAL_PATH, GromJson.encode(signal), signed = false)

    /** `GET /wan/v1/signal/{sessionId}?after=N`: the signals this caller has not seen. */
    fun signals(sessionId: String, after: Long = 0L): WanRelaySignals {
        require(SESSION_ID.matches(sessionId)) { "session ids are 32–128 lowercase hex characters" }
        require(after >= 0) { "`after` must not be negative" }
        val response = requireOk(execute("GET", "$SIGNAL_PATH/$sessionId?after=$after", "", signed = false))
        val document = objectOrThrow(response, "the signal answer")
        val list = asStringMaps(document["signals"])
        val last = (document["last"] as? Number)?.toLong() ?: 0L
        return WanRelaySignals(list, last)
    }

    // ------------------------------------------------------------------ mailbox

    /**
     * `POST /wan/v1/mailbox`: stores one ciphertext envelope addressed to a peer.
     *
     * The envelope must name this node as the sender; a mismatch is refused
     * before a request is made, so a caller cannot post as someone else.
     */
    fun putEnvelope(envelope: Map<String, Any?>): WanRelayReply {
        val sender = envelope["senderNodeId"] as? String
        require(sender == nodeId) { "the envelope's senderNodeId is not this node" }
        return call("POST", MAILBOX_PATH, GromJson.encode(envelope), signed = true)
    }

    /** `GET /wan/v1/mailbox/{nodeId}`: this node's inbox, oldest first. */
    fun pull(): List<Map<String, Any?>> {
        val response = requireOk(execute("GET", "$MAILBOX_PATH/$nodeId", "", signed = true))
        val document = objectOrThrow(response, "the mailbox answer")
        return asStringMaps(document["envelopes"])
    }

    /** `DELETE /wan/v1/mailbox/{nodeId}/{id}`: acknowledges and deletes one message. */
    fun ack(id: String): Boolean {
        require(ENVELOPE_ID.matches(id)) { "envelope ids are 32–64 lowercase hex characters" }
        val response = requireOk(execute("DELETE", "$MAILBOX_PATH/$nodeId/$id", "", signed = true))
        val document = objectOrThrow(response, "the acknowledgement answer")
        return document["deleted"] as? Boolean ?: false
    }

    // ---------------------------------------------------------------- transport

    private fun call(
        method: String,
        path: String,
        body: String,
        signed: Boolean
    ): WanRelayReply {
        val response = requireOk(execute(method, path, body, signed))
        val document = objectOrThrow(response, "the relay answer")
        return WanRelayReply(response.status, document)
    }

    private fun execute(method: String, path: String, body: String, signed: Boolean): GromHttpResponse {
        val headers = LinkedHashMap<String, String>()
        headers["Accept"] = "application/json"
        if (body.isNotEmpty()) headers["Content-Type"] = "application/json; charset=utf-8"
        if (signed) headers.putAll(signedHeaders(method, path, body))
        val request = GromHttpRequest(method, baseUrl + path, headers, body)
        return try {
            transport.execute(request)
        } catch (failure: GromConnectException) {
            throw failure
        } catch (failure: Exception) {
            throw GromConnectException(0, "TRANSPORT_FAILED", "the relay could not be reached")
        }
    }

    private fun requireOk(response: GromHttpResponse): GromHttpResponse {
        if (response.status !in 200..299) throw failure(response)
        return response
    }

    /**
     * The five headers a mailbox call carries: the data plane's four plus the
     * public key that makes the key id self-certifying.
     */
    private fun signedHeaders(method: String, path: String, body: String): Map<String, String> {
        val timestamp = clock().toString()
        val nonce = nonceFactory()
        require(NONCE.matches(nonce)) { "the nonce is not in the accepted alphabet" }
        val canonical = GromConnectClient.canonicalString(method, path, body, timestamp, nonce)
        val signature = signer.sign(canonical.toByteArray(Charsets.UTF_8))
        require(signature.size == SIGNATURE_BYTES) { "Ed25519 signatures are 64 bytes" }
        return linkedMapOf(
            HEADER_KEY to nodeId,
            HEADER_PUBLIC_KEY to publicKey,
            HEADER_TIMESTAMP to timestamp,
            HEADER_NONCE to nonce,
            HEADER_SIGNATURE to Base64.getEncoder().encodeToString(signature)
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun asStringMap(value: Any?): Map<String, Any?>? = value as? Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun asStringMaps(value: Any?): List<Map<String, Any?>> =
        (value as? List<*>)?.mapNotNull { it as? Map<String, Any?> }.orEmpty()

    private fun objectOrThrow(response: GromHttpResponse, what: String): Map<String, Any?> {
        val document = try {
            GromJson.parseObject(response.body)
        } catch (_: IllegalArgumentException) {
            null
        } ?: throw GromConnectException(response.status, "BAD_RESPONSE", "$what was not a JSON object")
        return document
    }

    private fun failure(response: GromHttpResponse): GromConnectException {
        val parsed = try {
            GromJson.parseObject(response.body)
        } catch (_: IllegalArgumentException) {
            null
        }
        val error = parsed?.get("error") as? Map<*, *>
        val code = (error?.get("code") as? String).orEmpty()
        val message = (error?.get("message") as? String).orEmpty()
        return GromConnectException(
            response.status,
            code.ifEmpty { "BAD_RESPONSE" },
            message.ifEmpty { "the relay answered HTTP ${response.status}" }
        )
    }

    companion object {

        const val API: Int = 1
        const val RENDEZVOUS_PATH: String = "/wan/v1/rendezvous"
        const val SIGNAL_PATH: String = "/wan/v1/signal"
        const val MAILBOX_PATH: String = "/wan/v1/mailbox"
        const val HEALTH_PATH: String = "/wan/v1/health"

        const val HEADER_KEY: String = "x-grom-key"
        const val HEADER_PUBLIC_KEY: String = "x-grom-public-key"
        const val HEADER_TIMESTAMP: String = "x-grom-timestamp"
        const val HEADER_NONCE: String = "x-grom-nonce"
        const val HEADER_SIGNATURE: String = "x-grom-signature"

        private const val SIGNATURE_BYTES: Int = 64
        private val NODE_ID = Regex("^[0-9a-f]{16}$")
        private val PUBLIC_KEY = Regex("^[0-9a-f]{64}$")
        private val ENVELOPE_ID = Regex("^[0-9a-f]{32,64}$")
        private val SESSION_ID = Regex("^[0-9a-f]{32,128}$")
        private val NONCE = Regex("[A-Za-z0-9_-]{8,128}")

        /**
         * The key id the engine uses: the first 8 bytes of SHA-256 over the raw
         * public key, lowercase hex. Returns null for a malformed key.
         */
        fun keyIdFor(publicKeyHex: String): String? {
            val text = publicKeyHex.trim().lowercase()
            if (!PUBLIC_KEY.matches(text)) return null
            val raw = ByteArray(32) { index ->
                val hi = Character.digit(text[index * 2], 16)
                val lo = Character.digit(text[index * 2 + 1], 16)
                ((hi shl 4) or lo).toByte()
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(raw)
            val out = StringBuilder(16)
            for (index in 0 until 8) {
                val value = digest[index].toInt() and 0xff
                out.append(HEX[value ushr 4]).append(HEX[value and 0x0f])
            }
            return out.toString()
        }

        private const val HEX = "0123456789abcdef"
    }
}

/**
 * One relay answer.
 *
 * [document] is the whole parsed body, so a caller can read protocol-specific
 * fields (`offer`, `sequence`, `stored`, `duplicate`, `deleted`) without this
 * class enumerating them. `ok` is the relay's own flag; a refusal never reaches
 * here because it is thrown as a [GromConnectException].
 */
data class WanRelayReply(
    val status: Int,
    val document: Map<String, Any?>
) {
    val ok: Boolean get() = document["ok"] == true

    /** The relay's stable code for a successful answer, when it has one. */
    fun field(name: String): Any? = document[name]
}

/** The signals a caller has not seen, and the highest sequence it has now. */
data class WanRelaySignals(
    val signals: List<Map<String, Any?>>,
    val last: Long
)

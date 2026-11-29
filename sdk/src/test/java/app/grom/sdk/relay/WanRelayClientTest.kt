// SPDX-License-Identifier: Apache-2.0
package app.grom.sdk.relay

import app.grom.sdk.connect.GromConnectClient
import app.grom.sdk.connect.GromConnectException
import app.grom.sdk.connect.GromHttpRequest
import app.grom.sdk.connect.GromHttpResponse
import app.grom.sdk.connect.GromSigner
import app.grom.sdk.connect.GromTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

/**
 * The phone side of the WAN relay protocol (D124, D125).
 *
 * The relay itself is tested by `tools/test-relay` over a real socket. These
 * tests pin the other half: the exact paths, the exact headers, and the exact
 * canonical string the signature covers — because a client that signs a
 * different string than the relay verifies is a defect that only shows up
 * against a running node.
 */
class WanRelayClientTest {

    private val base = "http://127.0.0.1:47010"

    // ------------------------------------------------------------ the identity

    @Test
    fun `a key id is a hash of the public key`() {
        val key = "a".repeat(64)
        val id = WanRelayClient.keyIdFor(key)
        assertNotNull(id)
        assertTrue(id!!.matches(Regex("^[0-9a-f]{16}$")))
        // The same key always yields the same id.
        assertEquals(id, WanRelayClient.keyIdFor(key.uppercase()))
        // A malformed key has no id, rather than a made-up one.
        assertNull(WanRelayClient.keyIdFor("abc"))
        assertNull(WanRelayClient.keyIdFor("z".repeat(64)))
    }

    @Test
    fun `a signer that does not own the public key is refused`() {
        val publicKey = "a".repeat(64)
        val other = "b".repeat(64)
        val signer = RecordingSigner(WanRelayClient.keyIdFor(other)!!)
        try {
            WanRelayClient(base, publicKey, signer)
            fail("a mismatched signer must be refused")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("does not match"))
        }
    }

    // --------------------------------------------------------------- publishing

    @Test
    fun `a published record is self-signed, so the call adds no headers`() {
        val (key, signer) = identity()
        val transport = FakeTransport(okAnswer("""{"ok":true,"offer":"accepted_new"}"""))
        val client = WanRelayClient(base, key, signer, transport)

        val reply = client.publish(mapOf("nodeId" to client.nodeId, "sequence" to 7))

        val request = transport.requests.single()
        assertEquals("POST", request.method)
        assertEquals("$base/wan/v1/rendezvous", request.url)
        assertTrue(request.body.contains("\"sequence\":7"))
        assertFalse(request.headers.containsKey("x-grom-signature"))
        assertEquals("accepted_new", reply.field("offer"))
        assertTrue(reply.ok)
    }

    @Test
    fun `a missing record answers null instead of an exception`() {
        val (key, signer) = identity()
        val transport = FakeTransport(GromHttpResponse(404, """{"ok":false}"""))
        val client = WanRelayClient(base, key, signer, transport)

        assertNull(client.lookup("0123456789abcdef"))
        assertEquals("$base/wan/v1/rendezvous/0123456789abcdef", transport.requests.single().url)
    }

    @Test
    fun `a lookup returns the record the relay holds`() {
        val (key, signer) = identity()
        val transport = FakeTransport(
            GromHttpResponse(200, """{"ok":true,"record":{"nodeId":"0123456789abcdef"}}""")
        )
        val client = WanRelayClient(base, key, signer, transport)

        assertEquals("0123456789abcdef", client.lookup("0123456789abcdef")!!["nodeId"])
    }

    // ------------------------------------------------------------------- signal

    @Test
    fun `signals are read after a sequence and carry no address`() {
        val (key, signer) = identity()
        val transport = FakeTransport(
            GromHttpResponse(200, """{"ok":true,"signals":[{"kind":"answer"}],"last":2}""")
        )
        val client = WanRelayClient(base, key, signer, transport)

        val answer = client.signals("c".repeat(64), after = 1)
        assertEquals(2L, answer.last)
        assertEquals(1, answer.signals.size)
        assertEquals(
            "$base/wan/v1/signal/${"c".repeat(64)}?after=1",
            transport.requests.single().url
        )
    }

    // ------------------------------------------------------------------ mailbox

    @Test
    fun `a mailbox call signs the exact canonical string the relay verifies`() {
        val (key, signer) = realIdentity()
        val transport = FakeTransport(okAnswer("""{"ok":true,"stored":true}"""))
        val client = WanRelayClient(base, key, signer, transport)

        client.putEnvelope(envelopeFor(client.nodeId))
        val request = transport.requests.single()
        val timestamp = request.headers.getValue("x-grom-timestamp")
        val nonce = request.headers.getValue("x-grom-nonce")
        val canonical = GromConnectClient.canonicalString("POST", "/wan/v1/mailbox", request.body, timestamp, nonce)
        val signature = Base64.getDecoder().decode(request.headers.getValue("x-grom-signature"))

        // Verify with the JDK's Ed25519 against the public key the client sent.
        val verifier = Signature.getInstance("Ed25519")
        verifier.initVerify(rawPublicKey(key))
        verifier.update(canonical.toByteArray(StandardCharsets.UTF_8))
        assertTrue("the client must sign what the relay verifies", verifier.verify(signature))
    }

    @Test
    fun `the five signed headers name the node and its key`() {
        val (key, signer) = identity()
        val transport = FakeTransport(okAnswer("""{"ok":true,"stored":true}"""))
        val client = WanRelayClient(base, key, signer, transport)

        client.putEnvelope(envelopeFor(client.nodeId))

        val headers = transport.requests.single().headers
        assertEquals(client.nodeId, headers["x-grom-key"])
        assertEquals(key, headers["x-grom-public-key"])
        assertTrue(headers.containsKey("x-grom-timestamp"))
        assertTrue(headers.containsKey("x-grom-nonce"))
        assertTrue(headers.containsKey("x-grom-signature"))
    }

    @Test
    fun `an envelope for another sender is refused before a request is made`() {
        val (key, signer) = identity()
        val transport = FakeTransport(okAnswer("""{"ok":true,"stored":true}"""))
        val client = WanRelayClient(base, key, signer, transport)

        try {
            client.putEnvelope(envelopeFor("0123456789abcdef"))
            fail("posting as another node must be refused")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("senderNodeId"))
        }
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun `a caller reads only its own mailbox`() {
        val (key, signer) = identity()
        val transport = FakeTransport(okAnswer("""{"ok":true,"envelopes":[]}"""))
        val client = WanRelayClient(base, key, signer, transport)

        assertEquals(0, client.pull().size)
        assertEquals("$base/wan/v1/mailbox/${client.nodeId}", transport.requests.single().url)
        assertTrue(transport.requests.single().headers.containsKey("x-grom-signature"))
    }

    @Test
    fun `acknowledging deletes one message by id`() {
        val (key, signer) = identity()
        val transport = FakeTransport(okAnswer("""{"ok":true,"deleted":true}"""))
        val client = WanRelayClient(base, key, signer, transport)

        assertTrue(client.ack("d".repeat(48)))
        val request = transport.requests.single()
        assertEquals("DELETE", request.method)
        assertEquals("$base/wan/v1/mailbox/${client.nodeId}/${"d".repeat(48)}", request.url)
    }

    // ------------------------------------------------------------------- errors

    @Test
    fun `a refusal carries the relay's stable code`() {
        val (key, signer) = identity()
        val transport = FakeTransport(
            GromHttpResponse(403, """{"ok":false,"error":{"code":"NODE_MISMATCH","message":"no"}}""")
        )
        val client = WanRelayClient(base, key, signer, transport)

        try {
            client.pull()
            fail("a refusal must throw")
        } catch (expected: GromConnectException) {
            assertEquals(403, expected.status)
            assertEquals("NODE_MISMATCH", expected.code)
        }
    }

    @Test
    fun `a transport failure never surfaces an address`() {
        val (key, signer) = identity()
        val transport = object : GromTransport {
            override fun execute(request: GromHttpRequest): GromHttpResponse =
                throw IllegalStateException("connect to 10.0.0.5:47010 refused")
        }
        val client = WanRelayClient(base, key, signer, transport)

        try {
            client.pull()
            fail("a transport failure must throw")
        } catch (expected: GromConnectException) {
            assertEquals("TRANSPORT_FAILED", expected.code)
            assertFalse(expected.message!!.contains("10.0.0.5"))
        }
    }

    // ------------------------------------------------------------------ helpers

    private class RecordingSigner(override val keyId: String) : GromSigner {
        val messages = mutableListOf<ByteArray>()
        override fun sign(message: ByteArray): ByteArray {
            messages += message
            return ByteArray(64) { (it * 31).toByte() }
        }
    }

    /** A deterministic 64-hex identity whose key id is its own hash. */
    private fun identity(): Pair<String, RecordingSigner> {
        val key = "ab".repeat(32)
        return key to RecordingSigner(WanRelayClient.keyIdFor(key)!!)
    }

    /** A real Ed25519 identity, so a signature can be verified independently. */
    private fun realIdentity(): Pair<String, GromSigner> {
        val pair: KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val raw = pair.public.encoded.takeLast(32).toByteArray()
        val key = raw.joinToString("") { "%02x".format(it) }
        val keyId = WanRelayClient.keyIdFor(key)!!
        val signer = object : GromSigner {
            override val keyId: String = keyId
            override fun sign(message: ByteArray): ByteArray {
                val signer = Signature.getInstance("Ed25519")
                signer.initSign(pair.private)
                signer.update(message)
                return signer.sign()
            }
        }
        return key to signer
    }

    private fun rawPublicKey(publicKeyHex: String): java.security.PublicKey {
        val raw = ByteArray(32) { index ->
            val hi = Character.digit(publicKeyHex[index * 2], 16)
            val lo = Character.digit(publicKeyHex[index * 2 + 1], 16)
            ((hi shl 4) or lo).toByte()
        }
        // 302a300506032b6570032100 is the fixed Ed25519 SPKI prefix.
        val prefix = byteArrayOf(
            0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x70, 0x03, 0x21, 0x00
        )
        val encoded = prefix + raw
        return java.security.KeyFactory.getInstance("Ed25519")
            .generatePublic(java.security.spec.X509EncodedKeySpec(encoded))
    }

    private fun envelopeFor(sender: String): Map<String, Any?> = linkedMapOf(
        "id" to "f".repeat(48),
        "senderNodeId" to sender,
        "recipientNodeId" to "0123456789abcdef",
        "ciphertext" to Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 1 }),
        "nonce" to Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(12) { 2 }),
        "createdAtMs" to 1_700_000_000_000L,
        "expiresAtMs" to 1_700_003_600_000L
    )

    private fun okAnswer(body: String): GromHttpResponse = GromHttpResponse(200, body)

    private class FakeTransport(private val response: GromHttpResponse) : GromTransport {
        val requests = mutableListOf<GromHttpRequest>()
        override fun execute(request: GromHttpRequest): GromHttpResponse {
            requests += request
            return response
        }
    }
}

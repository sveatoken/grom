// SPDX-License-Identifier: Apache-2.0
package app.grom.server.superserver

import app.grom.server.http.HttpRequest
import app.grom.server.http.JsonParser
import app.grom.server.superserver.net.LoopbackTransport
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * The data-plane gateway, against a real loopback HTTP program (T-16, D133).
 *
 * Nothing here is mocked except the choice of port: the gateway opens a real
 * socket to a real [ServerSocket], sends a real HTTP/1.1 request and reads a
 * real response. That is the only way to prove the four properties the bridge
 * exists for — the credential does not cross it, an upgrade does not cross it, a
 * Grom port is never dialled, and a path is never an authority.
 */
class GatewayTest {

    /** One request as the program saw it. */
    private class Seen(val head: String, val body: String) {
        fun header(name: String): String? {
            val prefix = "${name.lowercase()}:"
            return head.split("\r\n")
                .firstOrNull { it.lowercase().startsWith(prefix) }
                ?.substringAfter(':')?.trim()
        }

        fun requestLine(): String = head.substringBefore("\r\n")
    }

    /**
     * A one-shot HTTP program. It accepts, records exactly what arrived and
     * answers with [response], then closes — which is what the gateway expects,
     * because every proxied connection is `Connection: close`.
     */
    private class Fixture(private val response: String) : AutoCloseable {
        private val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        private val thread: Thread
        val seen = CopyOnWriteArrayList<Seen>()
        val accepted = AtomicInteger(0)

        val port: Int get() = server.localPort

        init {
            thread = Thread({
                while (!server.isClosed) {
                    val socket = try {
                        server.accept()
                    } catch (_: Exception) {
                        return@Thread
                    }
                    accepted.incrementAndGet()
                    socket.use { client ->
                        val seenOne = readOne(client)
                        if (seenOne != null) seen.add(seenOne)
                        val out = client.getOutputStream()
                        out.write(response.toByteArray(Charsets.ISO_8859_1))
                        out.flush()
                    }
                }
            }, "gateway-fixture").apply { isDaemon = true; start() }
        }

        private fun indexOfCrlfCrlf(bytes: ByteArray): Int {
            for (i in 0..bytes.size - 4) {
                if (bytes[i] == 13.toByte() && bytes[i + 1] == 10.toByte() &&
                    bytes[i + 2] == 13.toByte() && bytes[i + 3] == 10.toByte()
                ) {
                    return i
                }
            }
            return -1
        }

        private fun readOne(client: Socket): Seen? {
            val raw = ByteArrayOutputStream()
            val buffer = ByteArray(1024)
            var headEnd = -1
            while (headEnd < 0) {
                val read = client.getInputStream().read(buffer)
                if (read < 0) return null
                raw.write(buffer, 0, read)
                headEnd = indexOfCrlfCrlf(raw.toByteArray())
            }
            val all = raw.toByteArray()
            val head = String(all, 0, headEnd, Charsets.ISO_8859_1)
            val length = Regex("(?i)^content-length:[ \\t]*(\\d+)[ \\t]*$", RegexOption.MULTILINE)
                .find(head)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val already = all.size - (headEnd + 4)
            val body = StringBuilder()
            if (already > 0) body.append(String(all, headEnd + 4, already, Charsets.UTF_8))
            var left = length - already
            while (left > 0) {
                val read = client.getInputStream().read(buffer, 0, minOf(buffer.size, left))
                if (read < 0) break
                body.append(String(buffer, 0, read, Charsets.UTF_8))
                left -= read
            }
            return Seen(head, body.toString())
        }

        override fun close() {
            runCatching { server.close() }
            runCatching { thread.join(1_000) }
        }
    }

    private val open = CopyOnWriteArrayList<Fixture>()

    @After
    fun tearDown() {
        open.forEach { it.close() }
        open.clear()
    }

    private fun fixture(response: String = okResponse("hello")): Fixture =
        Fixture(response).also { open.add(it) }

    private fun okResponse(body: String, type: String = "text/plain"): String =
        "HTTP/1.1 200 OK\r\n" +
            "Content-Type: $type\r\n" +
            "Content-Length: ${body.toByteArray().size}\r\n" +
            "\r\n" + body

    private fun portTo(port: Int): AppGatewayPort = object : AppGatewayPort {
        override fun target(id: String): AppTarget = AppTarget.Running(port)
    }

    private fun refusal(code: String, status: Int = 503): AppGatewayPort = object : AppGatewayPort {
        override fun target(id: String): AppTarget = AppTarget.Refused(status, code)
    }

    private fun gateway(
        apps: AppGatewayPort,
        maxBodyBytes: Int = 64 * 1024,
        forbidden: Set<Int> = emptySet()
    ): AppGateway = AppGateway(
        apps = apps,
        maxBodyBytes = maxBodyBytes,
        forbiddenPorts = forbidden,
        transport = LoopbackTransport(connectTimeoutMs = 1_000, readTimeoutMs = 2_000)
    )

    private fun request(
        method: String = "GET",
        path: String = "/v1/apps/demo/proxy/x",
        query: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
        body: String = ""
    ): HttpRequest = HttpRequest(method, path, query, headers, "HTTP/1.1", body)

    private fun raw(response: SuperResponse): SuperResponse.Raw =
        response as SuperResponse.Raw

    private fun code(response: SuperResponse): String {
        val json = response as SuperResponse.Json
        val parsed = JsonParser.parseObjectOrNull(json.body) ?: return ""
        val error = parsed["error"] as? Map<*, *> ?: return ""
        return error["code"] as? String ?: ""
    }

    private fun status(response: SuperResponse): Int = when (response) {
        is SuperResponse.Raw -> response.status
        is SuperResponse.Json -> response.status
        is SuperResponse.Stream -> 0
    }

    // ---------------------------------------------------------------- the happy path

    @Test
    fun `a proxied GET reaches the program and keeps its body and type`() {
        val program = fixture(okResponse("""{"hello":"world"}""", "application/json"))
        val response = gateway(portTo(program.port))
            .proxy("demo", "/x", request())

        assertEquals(200, raw(response).status)
        assertEquals("application/json", raw(response).contentType)
        assertEquals("""{"hello":"world"}""", String(raw(response).body))
        assertEquals("GET /x HTTP/1.1", program.seen.single().requestLine())
    }

    @Test
    fun `the request method, path and query are forwarded unchanged`() {
        val program = fixture()
        gateway(portTo(program.port)).proxy(
            "demo",
            "/deep/path",
            request(method = "POST", query = mapOf("a" to "1", "b" to "two words"), body = "{}")
        )

        val seen = program.seen.single()
        assertEquals("POST /deep/path?a=1&b=two%20words HTTP/1.1", seen.requestLine())
        assertEquals("{}", seen.body)
    }

    @Test
    fun `a chunked upstream body is decoded`() {
        val response = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/plain\r\n" +
            "Transfer-Encoding: chunked\r\n\r\n" +
            "5\r\nhello\r\n" +
            "6\r\n world\r\n" +
            "0\r\n\r\n"
        val program = fixture(response)
        val answer = raw(gateway(portTo(program.port)).proxy("demo", "/x", request()))
        assertEquals("hello world", String(answer.body))
    }

    // ------------------------------------------------------------- what must not cross

    @Test
    fun `the credential and every x-grom header are stripped`() {
        val program = fixture()
        gateway(portTo(program.port)).proxy(
            "demo",
            "/x",
            request(
                headers = mapOf(
                    "authorization" to "Bearer super-secret",
                    "cookie" to "session=abc",
                    "x-grom-token" to "grom-token",
                    "x-grom-key" to "abc",
                    "x-grom-signature" to "sig",
                    "accept" to "text/plain",
                    "upgrade-insecure-requests" to "1"
                )
            )
        )

        val seen = program.seen.single()
        assertNull(seen.header("authorization"))
        assertNull(seen.header("cookie"))
        assertNull(seen.header("x-grom-token"))
        assertNull(seen.header("x-grom-key"))
        assertNull(seen.header("x-grom-signature"))
        // An ordinary end-to-end header still arrives.
        assertEquals("text/plain", seen.header("accept"))
        // "upgrade-insecure-requests" is not an Upgrade request; it is a header.
        assertEquals("1", seen.header("upgrade-insecure-requests"))
        assertFalse(seen.head.contains("super-secret"))
        assertFalse(seen.head.contains("grom-token"))
    }

    @Test
    fun `an upgrade is refused before any socket is opened`() {
        val program = fixture()
        val response = gateway(portTo(program.port))
            .proxy("demo", "/ws", request(headers = mapOf("upgrade" to "websocket")))

        assertEquals(501, status(response))
        assertEquals("NOT_SUPPORTED", code(response))
        assertEquals(0, program.accepted.get())
    }

    @Test
    fun `a program pinned to a grom port is never dialled`() {
        val program = fixture()
        // The fixture's own port stands in for 47001: the rule is "a port in the
        // forbidden set is refused", and the set is what the host passes in.
        val response = gateway(portTo(program.port), forbidden = setOf(program.port))
            .proxy("demo", "/x", request())

        assertEquals(502, status(response))
        assertEquals("PROXY_TARGET_REFUSED", code(response))
        assertEquals(0, program.accepted.get())
    }

    @Test
    fun `x-grom headers from the program are stripped`() {
        val response = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/plain\r\n" +
            "X-Grom-Token: leaked\r\n" +
            "Connection: keep-alive\r\n" +
            "Content-Length: 2\r\n\r\nhi"
        val program = fixture(response)
        val answer = raw(gateway(portTo(program.port)).proxy("demo", "/x", request()))

        assertEquals(200, answer.status)
        assertTrue(answer.headers.keys.none { it.lowercase().startsWith("x-grom-") })
        assertTrue(answer.headers.keys.none { it.equals("connection", ignoreCase = true) })
    }

    // ------------------------------------------------------------------- refusals

    @Test
    fun `an unknown program is 404 and no socket is opened`() {
        val program = fixture()
        val response = gateway(refusal("APP_NOT_FOUND", 404)).proxy("demo", "/x", request())
        assertEquals(404, status(response))
        assertEquals("APP_NOT_FOUND", code(response))
        assertEquals(0, program.accepted.get())
    }

    @Test
    fun `a stopped program is 503 APP_NOT_RUNNING`() {
        val response = gateway(refusal("APP_NOT_RUNNING")).proxy("demo", "/x", request())
        assertEquals(503, status(response))
        assertEquals("APP_NOT_RUNNING", code(response))
    }

    @Test
    fun `a traversal path is refused and never becomes a request line`() {
        val program = fixture()
        for (bad in listOf("/../control", "//evil.example/x", "/a\\b", "/x\r\nX-Grom-Key: 1")) {
            val response = gateway(portTo(program.port)).proxy("demo", bad, request())
            assertEquals("path $bad", 400, status(response))
            assertEquals("BAD_PROXY_PATH", code(response))
        }
        assertEquals(0, program.accepted.get())
    }

    @Test
    fun `a body over maxBodyBytes is refused before connecting`() {
        val program = fixture()
        val response = gateway(portTo(program.port), maxBodyBytes = 16)
            .proxy("demo", "/x", request(method = "POST", body = "x".repeat(64)))

        assertEquals(413, status(response))
        assertEquals("PAYLOAD_TOO_LARGE", code(response))
        assertEquals(0, program.accepted.get())
    }

    @Test
    fun `a program that is not listening is a named 502`() {
        // Bind and immediately release, so the port is almost certainly free.
        val freed = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val response = gateway(portTo(freed)).proxy("demo", "/x", request())
        assertEquals(502, status(response))
        assertEquals("APP_UNREACHABLE", code(response))
    }

    @Test
    fun `a malformed program id never becomes a path`() {
        val program = fixture()
        val response = gateway(portTo(program.port)).proxy("../escape", "/x", request())
        assertEquals(404, status(response))
        assertEquals("APP_NOT_FOUND", code(response))
        assertEquals(0, program.accepted.get())
    }

    @Test
    fun `a program that answers non-HTTP is a named 502`() {
        val program = fixture("not http at all\r\n\r\n")
        val response = gateway(portTo(program.port)).proxy("demo", "/x", request())
        assertEquals(502, status(response))
        assertEquals("APP_BAD_RESPONSE", code(response))
    }

    @Test
    fun `the default forbidden set contains the control, data and beacon ports`() {
        assertEquals(setOf(47_001, 47_002, 47_110), AppGateway.DEFAULT_GROM_PORTS)
    }
}

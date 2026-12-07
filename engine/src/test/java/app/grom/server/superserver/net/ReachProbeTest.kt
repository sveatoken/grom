// SPDX-License-Identifier: Apache-2.0
package app.grom.server.superserver.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The measured reachability probe (D148).
 *
 * The point of the probe is that a printed address is backed by an answer, so
 * these tests hold the two ways it could lie: claiming "up" when nothing
 * answered, and claiming "down" when nothing was actually measured.
 */
class ReachProbeTest {

    private fun answer(line: String?, failure: String? = null) =
        Exchange { _, _, _, _ -> ExchangeAnswer(line, failure) }

    @Test
    fun `a 200 status line is up, with the round trip measured`() {
        val probe = ReachProbe.probe(
            "http://127.0.0.1:47002",
            atMs = 42L,
            exchange = answer("HTTP/1.1 200 OK")
        )
        assertEquals(ProbeState.UP, probe.state)
        assertEquals("http://127.0.0.1:47002", probe.url)
        assertNull(probe.code)
        assertEquals(42L, probe.atMs)
        assertTrue(probe.latencyMs >= 0)
    }

    @Test
    fun `the request asks the unauthenticated health route and carries no credential`() {
        val seen = AtomicReference<String>()
        val probe = ReachProbe.probe(
            "http://127.0.0.1:47002",
            exchange = Exchange { _, _, request, _ ->
                seen.set(request)
                ExchangeAnswer("HTTP/1.1 200 OK", null)
            }
        )
        assertEquals(ProbeState.UP, probe.state)
        val request = seen.get()
        assertTrue(request.startsWith("GET /v1/health HTTP/1.1\r\n"))
        assertTrue(request.contains("Host: 127.0.0.1:47002\r\n"))
        assertTrue(request.contains("Connection: close\r\n"))
        assertFalse(request.contains("Authorization", ignoreCase = true))
        assertFalse(request.contains("token", ignoreCase = true))
    }

    @Test
    fun `a non-200 answer is down, not up`() {
        for (line in listOf(
            "HTTP/1.1 401 Unauthorized",
            "HTTP/1.1 404 Not Found",
            "HTTP/1.1 500 Internal Server Error",
            "HTTP/1.0 302 Found",
            "220 smtp.example.net ESMTP",
            "garbage",
            ""
        )) {
            val probe = ReachProbe.probe("http://127.0.0.1:47002", exchange = answer(line))
            assertEquals("line=$line", ProbeState.DOWN, probe.state)
            assertEquals("line=$line", ReachProbe.BAD_STATUS, probe.code)
        }
    }

    @Test
    fun `each transport failure keeps its own code`() {
        val failures = mapOf(
            ReachProbe.REFUSED to "connection refused",
            ReachProbe.TIMEOUT to "timed out",
            ReachProbe.UNREACHABLE to "no route",
            ReachProbe.UNREADABLE to "reset"
        )
        for ((code, _) in failures) {
            val probe = ReachProbe.probe(
                "http://127.0.0.1:47002",
                exchange = answer(null, code)
            )
            assertEquals(ProbeState.DOWN, probe.state)
            assertEquals(code, probe.code)
        }
    }

    @Test
    fun `an exchange that throws is down, never up`() {
        val probe = ReachProbe.probe(
            "http://127.0.0.1:47002",
            exchange = Exchange { _, _, _, _ -> throw java.io.IOException("boom") }
        )
        assertEquals(ProbeState.DOWN, probe.state)
    }

    @Test
    fun `an https address is unknown, never down`() {
        // A phone probing its own public URL goes out through the carrier and
        // comes back; a failure there says nothing about the server.
        val probe = ReachProbe.probe(
            "https://grom-123.free.pinggy.net",
            exchange = Exchange { _, _, _, _ -> ExchangeAnswer("HTTP/1.1 200 OK", null) }
        )
        assertEquals(ProbeState.UNKNOWN, probe.state)
        assertNull(probe.code)
        assertEquals(0L, probe.atMs)
    }

    @Test
    fun `what is not a base URL is unknown, not a failed server`() {
        for (raw in listOf(
            null,
            "",
            "   ",
            "127.0.0.1:47002",
            "ftp://127.0.0.1:47002",
            "http://",
            "http://user@127.0.0.1:47002",
            "http://127.0.0.1:47002/v1/health",
            "http://127.0.0.1:47002/?q=1",
            "http://127.0.0.1:0",
            "http://127.0.0.1:70000",
            "http://127.0.0.1:abc",
            "http://127.0.0.1:47002\nX"
        )) {
            val probe = ReachProbe.probe(
                raw,
                exchange = Exchange { _, _, _, _ -> ExchangeAnswer("HTTP/1.1 200 OK", null) }
            )
            assertEquals("raw=$raw", ProbeState.UNKNOWN, probe.state)
        }
    }

    @Test
    fun `a default port is 80 and a trailing slash is not part of the base`() {
        val seen = AtomicReference<Pair<String, Int>>()
        val probe = ReachProbe.probe(
            "http://example.test/",
            exchange = Exchange { host, port, _, _ ->
                seen.set(host to port)
                ExchangeAnswer("HTTP/1.1 200 OK", null)
            }
        )
        assertEquals(ProbeState.UP, probe.state)
        assertEquals("example.test" to 80, seen.get())
        assertEquals("http://example.test", probe.url)
    }

    @Test
    fun `a real loopback server is measured up`() {
        val server = ServerSocket()
        server.bind(InetSocketAddress("127.0.0.1", 0))
        val port = server.localPort
        val worker = thread(isDaemon = true) {
            runCatching {
                server.accept().use { client ->
                    val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                    // Consume the request head.
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    client.getOutputStream().write(
                        "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}"
                            .toByteArray()
                    )
                    client.getOutputStream().flush()
                }
            }
            runCatching { server.close() }
        }
        try {
            val probe = ReachProbe.probe("http://127.0.0.1:$port")
            assertEquals(ProbeState.UP, probe.state)
            assertEquals("http://127.0.0.1:$port", probe.url)
        } finally {
            runCatching { server.close() }
            worker.join(2_000)
        }
    }

    @Test
    fun `a closed port is measured refused`() {
        // Bind then close: the port is free, so the connect is refused rather
        // than routed nowhere.
        val port = ServerSocket().use { socket ->
            socket.bind(InetSocketAddress("127.0.0.1", 0))
            socket.localPort
        }
        val probe = ReachProbe.probe("http://127.0.0.1:$port", timeoutMs = 500)
        assertEquals(ProbeState.DOWN, probe.state)
        assertEquals(ReachProbe.REFUSED, probe.code)
    }

    @Test
    fun `a loopback bind is probed locally and a LAN bind on its own address`() {
        assertEquals(
            mapOf("local" to "http://127.0.0.1:47002"),
            ReachProbe.targets("LOOPBACK", "127.0.0.1:47002", "192.168.1.5", running = true)
        )
        assertEquals(
            mapOf("lan" to "http://192.168.1.5:47002"),
            ReachProbe.targets("LAN", "192.168.1.5:47002", "10.0.0.9", running = true)
        )
    }

    @Test
    fun `a wildcard bind is probed on loopback and on the measured LAN address`() {
        assertEquals(
            linkedMapOf(
                "local" to "http://127.0.0.1:47002",
                "lan" to "http://192.168.1.5:47002"
            ),
            ReachProbe.targets("PUBLIC", "0.0.0.0:47002", "192.168.1.5", running = true)
        )
        // No measured LAN address: loopback is still a real road, and no LAN
        // address is invented in its place.
        assertEquals(
            mapOf("local" to "http://127.0.0.1:47002"),
            ReachProbe.targets("PUBLIC", "0.0.0.0:47002", null, running = true)
        )
        // The wildcard literal is never a host to dial.
        assertTrue(
            ReachProbe.targets("PUBLIC", "0.0.0.0:47002", "0.0.0.0", running = true)
                .values.none { it.contains("0.0.0.0") }
        )
        // A loopback bind is never probed on the LAN address, and vice versa.
        assertTrue(
            ReachProbe.targets("LOOPBACK", "127.0.0.1:47002", null, running = true)
                .keys == setOf("local")
        )
        assertTrue(
            ReachProbe.targets("LAN", "192.168.1.5:47002", "192.168.1.5", running = true)
                .keys == setOf("lan")
        )
    }

    @Test
    fun `a stopped plane has no URL to probe`() {
        assertTrue(ReachProbe.targets("LAN", "192.168.1.5:47002", "192.168.1.5", running = false).isEmpty())
        assertTrue(ReachProbe.targets(null, null, null, running = true).isEmpty())
        assertTrue(ReachProbe.targets("LAN", "not bound", null, running = true).isEmpty())
    }

    @Test
    fun `an unprobed result carries no fetch time and no state`() {
        val probe = Probe.unknown()
        assertEquals(ProbeState.UNKNOWN, probe.state)
        assertNull(probe.url)
        assertNull(probe.code)
        assertEquals(0L, probe.atMs)
        val json = probe.toJson()
        assertEquals("unknown", json["state"])
        assertNull(json["url"])
    }

    @Test
    fun `a real server that answers slowly still answers inside the timeout`() {
        val server = ServerSocket()
        server.bind(InetSocketAddress("127.0.0.1", 0))
        val port = server.localPort
        val worker = thread(isDaemon = true) {
            runCatching {
                server.accept().use { client: Socket ->
                    val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    Thread.sleep(50)
                    client.getOutputStream().write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
                    client.getOutputStream().flush()
                }
            }
            runCatching { server.close() }
        }
        try {
            val probe = ReachProbe.probe("http://127.0.0.1:$port", timeoutMs = 2_000)
            assertEquals(ProbeState.UP, probe.state)
            assertTrue(probe.latencyMs >= 40)
        } finally {
            runCatching { server.close() }
            worker.join(2_000)
        }
    }
}

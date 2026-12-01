// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference

/**
 * The probe as a socket conversation (T-04).
 *
 * A real loopback [ServerSocket] in the test JVM plays the hosted program, so
 * this is an integration test of the wire half: the one request Grom sends, the
 * status line it reads, and the two answers that mean up. No external process
 * is involved and no device is needed.
 */
class AppProbeTest {

    /** Serves one connection and records the request line it was sent. */
    private fun serve(status: String): Pair<ServerSocket, AtomicReference<String>> {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val requestLine = AtomicReference("")
        Thread {
            try {
                server.accept().use { socket ->
                    val reader = BufferedReader(
                        InputStreamReader(socket.getInputStream(), Charsets.US_ASCII)
                    )
                    requestLine.set(reader.readLine().orEmpty())
                    // Drain the headers so the client is not stalled on a full pipe.
                    var line = reader.readLine()
                    while (line != null && line.isNotEmpty()) line = reader.readLine()
                    val body = "{}"
                    val answer = "HTTP/1.1 $status\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Content-Length: ${body.toByteArray().size}\r\n" +
                        "Connection: close\r\n\r\n" + body
                    socket.getOutputStream().write(answer.toByteArray(Charsets.US_ASCII))
                    socket.getOutputStream().flush()
                }
            } catch (_: Exception) {
                // The client closed first; the assertion is on the probe's answer.
            }
        }.apply { isDaemon = true }.start()
        return server to requestLine
    }

    @Test
    fun `an OK answer is up, and the request is the one expected`() {
        val (server, requestLine) = serve("200 OK")
        server.use {
            assertTrue(AppProbe.get(server.localPort, "/healthz", 2_000))
        }
        assertEquals("GET /healthz HTTP/1.1", requestLine.get())
    }

    @Test
    fun `a client error is still an answer, so the program is up`() {
        val (server, _) = serve("404 Not Found")
        server.use {
            assertTrue(AppProbe.get(server.localPort, "/missing", 2_000))
        }
    }

    @Test
    fun `a server error is down`() {
        val (server, _) = serve("503 Service Unavailable")
        server.use {
            assertFalse(AppProbe.get(server.localPort, "/healthz", 2_000))
        }
    }

    @Test
    fun `something that is not HTTP is down`() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        Thread {
            try {
                server.accept().use { socket ->
                    socket.getOutputStream().write("not http at all\r\n".toByteArray())
                    socket.getOutputStream().flush()
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true }.start()
        server.use {
            assertFalse(AppProbe.get(server.localPort, "/", 2_000))
        }
    }

    @Test
    fun `nothing listening is down, not an exception`() {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        assertFalse(AppProbe.get(port, "/healthz", 500))
    }

    @Test
    fun `a server that accepts and says nothing times out as down`() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        Thread {
            try {
                server.accept().use { Thread.sleep(1_000) }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true }.start()
        server.use {
            assertFalse(AppProbe.get(it.localPort, "/healthz", 100))
        }
    }
}

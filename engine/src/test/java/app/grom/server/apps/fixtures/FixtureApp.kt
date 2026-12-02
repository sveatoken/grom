// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps.fixtures

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * The program a deploy test deploys (T-20's shape, in the test source set).
 *
 * A real HTTP server in its own JVM, because the only honest way to test a
 * deploy is to have a program that answers on the port it was given and a gate
 * that dials it. It is launched by a shell script that the manager treats as its
 * Node runtime, so the manager's own `ProcessBuilder` path — argv, working
 * directory, a cleared environment, `GROM_APP_PORT` — is what is exercised.
 *
 * What it answers is decided by the **port**: `FIXTURE_REFUSE_PORT`, when set,
 * makes it answer `500` there and `200` everywhere else. That is how a test makes
 * the candidate pass on a temporary port and the live release fail on the stable
 * one, without a sleep race.
 */
object FixtureApp {

    @JvmStatic
    fun main(args: Array<String>) {
        val port = System.getenv("GROM_APP_PORT")?.toIntOrNull() ?: return
        val healthPath = System.getenv("FIXTURE_HEALTH") ?: "/healthz"
        val refusePort = System.getenv("FIXTURE_REFUSE_PORT")?.toIntOrNull()
        val status = if (port == refusePort) "500 Internal Server Error" else "200 OK"

        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
        println("fixture listening on 127.0.0.1:$port ($status)")
        System.out.flush()

        while (!server.isClosed) {
            try {
                server.accept().use { socket ->
                    val reader = BufferedReader(
                        InputStreamReader(socket.getInputStream(), Charsets.US_ASCII)
                    )
                    val requestLine = reader.readLine().orEmpty()
                    var line = reader.readLine()
                    while (line != null && line.isNotEmpty()) line = reader.readLine()
                    val target = requestLine.split(' ').getOrNull(1).orEmpty()
                    val answer = if (target == healthPath) status else "404 Not Found"
                    val body = "{}"
                    socket.getOutputStream().write(
                        (
                            "HTTP/1.1 $answer\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${body.toByteArray().size}\r\n" +
                                "Connection: close\r\n\r\n$body"
                            ).toByteArray(Charsets.US_ASCII)
                    )
                    socket.getOutputStream().flush()
                }
            } catch (_: Exception) {
                return
            }
        }
    }
}

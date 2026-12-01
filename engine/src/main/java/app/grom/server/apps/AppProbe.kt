// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket

/**
 * The one HTTP GET Grom uses to ask a hosted program whether it is serving (T-04).
 *
 * Deliberately tiny: no redirects, no cookies, no body, no TLS client, no
 * `java.net.URL`. It opens one loopback socket, writes one request, reads the
 * status line and closes. That is enough to tell "answers HTTP" from "does not",
 * and it is the same probe supervision and the deploy gate use, so a program
 * cannot pass the gate with one kind of request and fail the watchdog with
 * another.
 *
 * Any 2xx–4xx answer counts as **up**: a program that answers `404` on its
 * health path is misconfigured, but it is alive and speaking HTTP, and the gate
 * asks about readiness rather than about the shape of one response. A `5xx` is
 * down. The path comes from a validated [AppSpec], which refuses whitespace and
 * control characters, so it cannot inject a second request line.
 */
object AppProbe {

    fun get(port: Int, path: String, timeoutMs: Long): Boolean = try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMs.toInt())
            socket.soTimeout = timeoutMs.toInt()
            val request = "GET $path HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
            socket.getOutputStream().flush()
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.US_ASCII))
            val status = reader.readLine() ?: return false
            val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: return false
            code in 200..499
        }
    } catch (_: Exception) {
        false
    }
}

// SPDX-License-Identifier: Apache-2.0
package app.grom.server.superserver.net

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale

/**
 * The wire half of the hosted-program gateway (T-16, D133).
 *
 * Everything here is transport: open one loopback socket, send one HTTP/1.1
 * request, read one response, close. The decisions — which port may be dialled,
 * which headers may cross, whether an upgrade is refused — live in
 * [app.grom.server.superserver.AppGateway], so this file has no policy in it and
 * `tools/test-policy` §27 keeps every outbound client socket in a named
 * package.
 *
 * There is no pooling and no keep-alive by construction: [exchange] owns the
 * socket for the length of one call and closes it in `finally`.
 */
class LoopbackTransport(
    private val connectTimeoutMs: Int = 2_000,
    private val readTimeoutMs: Int = 15_000,
    private val maxResponseBytes: Int = 4 * 1024 * 1024
) {

    /** One request, as the caller has already decided it should look. */
    class Request(
        val method: String,
        /** Origin-form target: `/path` or `/path?query`, never an authority. */
        val target: String,
        val headers: List<Pair<String, String>>,
        val body: ByteArray
    )

    sealed interface Outcome {

        class Reply(
            val status: Int,
            val contentType: String,
            val headers: Map<String, String>,
            val body: ByteArray
        ) : Outcome

        /** A stable code; the caller turns it into a response. */
        class Failure(val code: String) : Outcome
    }

    fun exchange(port: Int, request: Request): Outcome {
        val socket = Socket()
        try {
            socket.connect(
                InetSocketAddress(InetAddress.getLoopbackAddress(), port),
                connectTimeoutMs
            )
            socket.soTimeout = readTimeoutMs
            socket.tcpNoDelay = true

            val head = StringBuilder(256)
            head.append(request.method).append(' ').append(request.target).append(" HTTP/1.1\r\n")
            head.append("Host: 127.0.0.1:").append(port).append("\r\n")
            for ((name, value) in request.headers) {
                head.append(name).append(": ").append(value).append("\r\n")
            }
            head.append("Content-Length: ").append(request.body.size).append("\r\n")
            head.append("Connection: close\r\n\r\n")

            val output: OutputStream = socket.getOutputStream()
            output.write(head.toString().toByteArray(Charsets.ISO_8859_1))
            if (request.body.isNotEmpty()) output.write(request.body)
            output.flush()

            return readReply(socket.getInputStream())
        } catch (_: SocketTimeoutException) {
            return Outcome.Failure("APP_TIMEOUT")
        } catch (_: ConnectException) {
            return Outcome.Failure("APP_UNREACHABLE")
        } catch (_: IOException) {
            return Outcome.Failure("APP_UNREACHABLE")
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun readReply(input: InputStream): Outcome {
        val head = readHead(input) ?: return Outcome.Failure("APP_BAD_RESPONSE")
        val lines = head.split("\r\n")
        val statusLine = lines.firstOrNull().orEmpty()
        val parts = statusLine.split(' ', limit = 3)
        if (parts.size < 2 || !parts[0].startsWith("HTTP/")) {
            return Outcome.Failure("APP_BAD_RESPONSE")
        }
        val status = parts[1].toIntOrNull() ?: return Outcome.Failure("APP_BAD_RESPONSE")
        if (status !in 100..599) return Outcome.Failure("APP_BAD_RESPONSE")

        var contentType: String? = null
        var contentLength = -1L
        var chunked = false
        val forwarded = LinkedHashMap<String, String>()
        for (line in lines.drop(1)) {
            if (line.isEmpty()) continue
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim()
            val value = line.substring(colon + 1).trim()
            if (name.isEmpty() || value.isEmpty()) continue
            val lower = name.lowercase(Locale.ROOT)
            when {
                lower == "content-type" -> contentType = value
                lower == "content-length" -> contentLength = value.toLongOrNull() ?: -1L
                lower == "transfer-encoding" ->
                    chunked = value.lowercase(Locale.ROOT).contains("chunked")
                // Hop-by-hop and Grom's own headers never travel back, and a
                // Set-Cookie from a loopback program is scoped to that program's
                // own origin, so it is not relayed either.
                lower in HOP_BY_HOP || lower.startsWith("x-grom-") || lower == "set-cookie" -> Unit
                else -> forwarded[name] = value
            }
        }

        if (contentLength > maxResponseBytes) {
            return Outcome.Failure("APP_RESPONSE_TOO_LARGE")
        }

        val body = when {
            chunked -> readChunked(input) ?: return Outcome.Failure("APP_BAD_RESPONSE")
            contentLength >= 0 -> readExactly(input, contentLength.toInt())
                ?: return Outcome.Failure("APP_BAD_RESPONSE")
            else -> readToEnd(input)
        } ?: return Outcome.Failure("APP_RESPONSE_TOO_LARGE")

        return Outcome.Reply(
            status = status,
            contentType = contentType ?: "application/octet-stream",
            headers = forwarded,
            body = body
        )
    }

    private fun readHead(input: InputStream): String? {
        val buffer = ByteArrayOutputStream(256)
        var matched = 0
        while (buffer.size() < MAX_HEAD_BYTES) {
            val next = input.read()
            if (next < 0) return null
            buffer.write(next)
            matched = when {
                matched == 0 && next == 13 -> 1
                matched == 1 && next == 10 -> 2
                matched == 2 && next == 13 -> 3
                matched == 3 && next == 10 -> return buffer.toString("ISO-8859-1")
                next == 13 -> 1
                else -> 0
            }
        }
        return null
    }

    private fun readExactly(input: InputStream, length: Int): ByteArray? {
        if (length < 0 || length > maxResponseBytes) return null
        val out = ByteArrayOutputStream(length.coerceAtLeast(16))
        val buffer = ByteArray(2048)
        var left = length
        while (left > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size, left))
            if (read < 0) return null
            out.write(buffer, 0, read)
            left -= read
        }
        return out.toByteArray()
    }

    private fun readToEnd(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream(1024)
        val buffer = ByteArray(2048)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return out.toByteArray()
            out.write(buffer, 0, read)
            if (out.size() > maxResponseBytes) return null
        }
    }

    private fun readChunked(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream(1024)
        while (true) {
            val line = readLine(input) ?: return null
            val size = line.substringBefore(';').trim().toIntOrNull(16) ?: return null
            if (size < 0) return null
            if (size == 0) {
                while (true) {
                    val trailer = readLine(input) ?: return out.toByteArray()
                    if (trailer.isEmpty()) return out.toByteArray()
                }
            }
            val chunk = readExactly(input, size) ?: return null
            out.write(chunk)
            if (out.size() > maxResponseBytes) return null
            readLine(input) ?: return null
        }
    }

    private fun readLine(input: InputStream): String? {
        val buffer = ByteArrayOutputStream(64)
        while (buffer.size() < MAX_HEAD_BYTES) {
            val next = input.read()
            if (next < 0) return if (buffer.size() == 0) null else buffer.toString("ISO-8859-1")
            if (next == 10) return buffer.toString("ISO-8859-1").trimEnd('\r')
            buffer.write(next)
        }
        return null
    }

    companion object {
        const val MAX_HEAD_BYTES: Int = 8 * 1024

        private val HOP_BY_HOP: Set<String> = setOf(
            "connection",
            "transfer-encoding",
            "upgrade",
            "keep-alive",
            "proxy-connection",
            "proxy-authenticate",
            "proxy-authorization",
            "te",
            "trailer"
        )
    }
}

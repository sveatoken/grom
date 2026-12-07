// SPDX-License-Identifier: Apache-2.0
package app.grom.server.superserver.net

import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale

/**
 * Whether the data plane *answers* at an address, measured rather than assumed
 * (D148).
 *
 * The status document already says a listener is `running`, which address it
 * bound and whether that address is still assigned (`SuperBindPolicy`). None of
 * those is the same question as "does a request to this URL get a reply": a
 * socket can be bound to an address the network refuses to route, a firewall
 * can drop the packet, and the port can be held by a process that is not this
 * server after a crash. This probe answers the narrower, useful question over a
 * real HTTP exchange, and every screen that prints an address can say whether
 * the address was *proven* to answer.
 *
 * The rules, so that a probe never itself becomes a lie:
 *
 *  * **Only the unauthenticated health route is asked.** The probe carries no
 *    credential, so it cannot be used to test a key and cannot leak one.
 *  * **Only a plain-`http` base URL is probed.** The data plane speaks HTTP
 *    (D47); an `https` address belongs to a tunnel, and a phone probing its own
 *    public URL travels out through the carrier and back, so a failure there
 *    says nothing about the server (NAT hairpin). That answer is
 *    [ProbeState.UNKNOWN], never `DOWN`.
 *  * **A reply is not enough.** `200` on the status line is required: a captive
 *    portal, a proxy error page or another service on the port must not read as
 *    "Grom answers".
 *  * **Bounded in every direction.** A connect timeout, a read timeout and a
 *    one-line cap; the socket is closed on every path.
 *
 * The exchange is injectable so all of the above is a JVM test without a
 * network; [SocketExchange] is the only part that touches a socket.
 */
enum class ProbeState(val wireName: String) {
    /** The health route answered `200`. */
    UP("up"),

    /** The exchange completed and the answer was not a healthy `200`. */
    DOWN("down"),

    /** Nothing was measured: no URL, or a scheme this probe does not dial. */
    UNKNOWN("unknown")
}

/** One measured answer for one URL. Never carries a secret. */
data class Probe(
    /** The URL this answers for, exactly as probed; null when nothing was probed. */
    val url: String?,
    val state: ProbeState,
    /** A stable code when [state] is not `UP`; null on success and on [ProbeState.UNKNOWN]. */
    val code: String?,
    /** Round-trip time of the measured exchange; 0 when nothing was measured. */
    val latencyMs: Long,
    /** When the answer was measured; 0 when it never was. */
    val atMs: Long
) {
    fun toJson(): Map<String, Any?> = linkedMapOf(
        "url" to url,
        "state" to state.wireName,
        "code" to code,
        "latencyMs" to latencyMs,
        "atMs" to atMs
    )

    companion object {
        /** The honest value for "not probed". */
        fun unknown(url: String? = null): Probe =
            Probe(url = url, state = ProbeState.UNKNOWN, code = null, latencyMs = 0, atMs = 0)
    }
}

/** The bytes one exchange produced: a status line, or a failure with its own code. */
data class ExchangeAnswer(val firstLine: String?, val failure: String?)

/** The one part of the probe that talks to the network. */
fun interface Exchange {
    fun request(host: String, port: Int, request: String, timeoutMs: Int): ExchangeAnswer
}

object ReachProbe {

    /** One second is long enough for loopback and a LAN hop, and short enough for a screen. */
    const val DEFAULT_TIMEOUT_MS: Int = 1000

    /** The unauthenticated route; it cannot leak a credential because it takes none. */
    const val HEALTH_PATH: String = "/v1/health"

    /** A status line longer than this is not a status line. */
    const val MAX_STATUS_LINE: Int = 160

    const val REFUSED: String = "PROBE_REFUSED"
    const val TIMEOUT: String = "PROBE_TIMEOUT"
    const val UNREACHABLE: String = "PROBE_UNREACHABLE"
    const val BAD_STATUS: String = "PROBE_BAD_STATUS"
    const val UNREADABLE: String = "PROBE_UNREADABLE"

    private const val HTTP: String = "http://"
    private const val HTTPS: String = "https://"

    /** The address every listener — including a wildcard one — answers on. */
    private const val LOOPBACK_HOST: String = "127.0.0.1"

    /**
     * Probes one base URL. Anything that is not a plain-`http` base with a
     * host and an optional port
     * answers [ProbeState.UNKNOWN] rather than a hoped-for result; a base with
     * a path, a query or userinfo is refused for the same reason a client
     * refuses it (S6-R002): it names more than an origin.
     */
    fun probe(
        baseUrl: String?,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        atMs: Long = System.currentTimeMillis(),
        exchange: Exchange = SocketExchange
    ): Probe {
        val text = baseUrl?.trim().orEmpty()
        val target = parse(text) ?: return Probe.unknown(text.ifEmpty { null })
        // `https` is a tunnel address; a phone cannot honestly probe its own
        // public URL (NAT hairpin), so the answer is "not measured", never DOWN.
        if (target.secure) return Probe.unknown(target.url)
        val started = System.nanoTime()
        val answer = try {
            exchange.request(target.host, target.port, requestFor(target), timeoutMs)
        } catch (_: Exception) {
            ExchangeAnswer(null, UNREADABLE)
        }
        val latency = (System.nanoTime() - started) / 1_000_000L
        val failure = answer.failure
        if (failure != null) {
            return Probe(target.url, ProbeState.DOWN, failure, latency, atMs)
        }
        val line = answer.firstLine?.trim().orEmpty()
        val healthy = healthy(line)
        return Probe(
            url = target.url,
            state = if (healthy) ProbeState.UP else ProbeState.DOWN,
            code = if (healthy) null else BAD_STATUS,
            latencyMs = latency,
            atMs = atMs
        )
    }

    /**
     * The exact URLs a probe should dial for the plane's current state, keyed by
     * the endpoint the screen names: `local` and `lan`.
     *
     * A listener bound to one specific address answers **only** on that address,
     * so a loopback bind has no LAN URL and a LAN bind has no loopback URL. A
     * wildcard bind answers on both, and the LAN side is the address the device
     * has now — measured by the caller, never guessed here.
     */
    fun targets(
        bind: String?,
        address: String?,
        lanAddress: String?,
        running: Boolean
    ): Map<String, String> {
        if (!running) return emptyMap()
        // `address` is the listener's `host:port` label, not a URL, so it is
        // read here rather than through [parse].
        val bound = address?.trim().orEmpty()
        val colon = bound.lastIndexOf(':')
        if (colon <= 0) return emptyMap()
        val host = bound.substring(0, colon)
        val port = bound.substring(colon + 1).toIntOrNull() ?: return emptyMap()
        if (port !in 1..65535) return emptyMap()
        if (host.isEmpty() || host.any { it.isWhitespace() || it == '/' || it == '@' }) return emptyMap()
        val base = "$HTTP$host:$port"
        return when (bind?.trim()?.uppercase(Locale.ROOT)) {
            "LOOPBACK" -> linkedMapOf("local" to base)
            "LAN" -> linkedMapOf("lan" to base)
            "PUBLIC" -> {
                // A wildcard listener answers on loopback as well as on the
                // device's own address, so both roads are measured; the
                // wildcard literal itself is never dialled. Loopback is not
                // conditional on the LAN address: a phone with no LAN address
                // still answers on its own loopback, and a card that offered
                // that road would otherwise never see it measured (D148).
                val roads = linkedMapOf("local" to "$HTTP$LOOPBACK_HOST:$port")
                val lan = lanAddress?.trim().orEmpty()
                // `host` is the bound label, so for a wildcard bind it *is* the
                // wildcard: comparing the LAN address with it keeps the "every
                // interface" literal out of the dial list without naming it here
                // (D39 keeps that literal inside the bind policy, D148).
                if (lan.isNotEmpty() && !lan.contains('/') && !lan.contains(' ') && lan != host) {
                    roads["lan"] = "$HTTP$lan:$port"
                }
                roads
            }
            else -> emptyMap()
        }
    }

    private data class Target(val url: String, val host: String, val port: Int, val secure: Boolean)

    private fun parse(text: String): Target? {
        if (text.isEmpty() || text.length > 512) return null
        if (text.any { it.isWhitespace() || it.isISOControl() }) return null
        if (text.contains('@') || text.contains('?') || text.contains('#')) return null
        val lower = text.lowercase(Locale.ROOT)
        val secure = when {
            lower.startsWith(HTTPS) -> true
            lower.startsWith(HTTP) -> false
            else -> return null
        }
        val schemeLength = if (secure) HTTPS.length else HTTP.length
        val authority = text.substring(schemeLength).trimEnd('/')
        if (authority.isEmpty() || authority.contains('/') || authority.startsWith(":")) return null
        val host = authority.substringBefore(':')
        if (host.isEmpty() || host.contains(' ')) return null
        val port = if (authority.contains(':')) {
            val raw = authority.substringAfter(':')
            if (raw.isEmpty() || raw.any { !it.isDigit() }) return null
            raw.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        } else {
            80
        }
        return Target((if (secure) HTTPS else HTTP) + authority, host, port, secure)
    }

    private fun requestFor(target: Target): String = buildString {
        append("GET ").append(HEALTH_PATH).append(" HTTP/1.1\r\n")
        append("Host: ").append(target.host).append(':').append(target.port).append("\r\n")
        append("Accept: application/json\r\n")
        append("User-Agent: grom-reach-probe\r\n")
        append("Connection: close\r\n\r\n")
    }

    /** `HTTP/1.1 200 OK` and nothing else counts. */
    private fun healthy(line: String): Boolean {
        if (line.length > MAX_STATUS_LINE) return false
        val parts = line.split(' ')
        if (parts.size < 2) return false
        if (parts[0] != "HTTP/1.1" && parts[0] != "HTTP/1.0") return false
        return parts[1] == "200"
    }

    /**
     * The platform exchange: one short connection, one line read, close.
     *
     * A refusal, a timeout and an unreadable answer keep distinct codes so the
     * screen can say something true about why an address did not answer,
     * instead of the single "failed" that D141 removed from the SSH check.
     */
    object SocketExchange : Exchange {
        override fun request(host: String, port: Int, request: String, timeoutMs: Int): ExchangeAnswer {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                socket.soTimeout = timeoutMs
                val out: OutputStream = socket.getOutputStream()
                out.write(request.toByteArray(Charsets.US_ASCII))
                out.flush()
                val line = readStatusLine(socket.getInputStream())
                return ExchangeAnswer(line, null)
            } catch (failure: java.net.SocketTimeoutException) {
                return ExchangeAnswer(null, TIMEOUT)
            } catch (failure: java.net.ConnectException) {
                return ExchangeAnswer(null, REFUSED)
            } catch (failure: java.net.NoRouteToHostException) {
                return ExchangeAnswer(null, UNREACHABLE)
            } catch (failure: java.net.UnknownHostException) {
                return ExchangeAnswer(null, UNREACHABLE)
            } catch (failure: java.io.IOException) {
                return ExchangeAnswer(null, UNREADABLE)
            } catch (failure: SecurityException) {
                // A platform that refuses to open the socket is not evidence
                // that the server is down.
                return ExchangeAnswer(null, UNREACHABLE)
            } finally {
                runCatching { socket.close() }
            }
        }

        private fun readStatusLine(input: InputStream): String? {
            val line = StringBuilder()
            while (line.length <= MAX_STATUS_LINE) {
                val c = input.read()
                if (c < 0) return if (line.isEmpty()) null else line.toString()
                if (c == '\n'.code) return line.toString().trimEnd('\r')
                line.append(c.toChar())
            }
            return null
        }
    }
}

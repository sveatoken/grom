// SPDX-License-Identifier: Apache-2.0
package app.grom.server.ssh

import org.apache.sshd.client.channel.ChannelShell
import org.apache.sshd.client.session.ClientSession
import java.io.OutputStream
import java.util.concurrent.TimeUnit

/**
 * The one channel that reads a public-URL edge's banner (D137).
 *
 * ## Why a session channel exists at all
 *
 * A reverse-forward-only session never learns the address it was given: the
 * edge assigns a port and then *prints* the public URL. That output has to
 * arrive on a channel, and the SSH session channel is the only one that carries
 * it. This class is therefore the single place in Grom that opens one, and it
 * is reached only for [SshProvider.PINGGY] targets — a VPS target never gets
 * near it, so the "no shell on the operator's server" rule (D58) still holds
 * for every server that could actually give a shell.
 *
 * ## What it deliberately does not do
 *
 * No pseudo-terminal (a PTY makes the edge draw an interactive console that
 * cannot be parsed), no command (nothing is executed on the far side), no
 * subsystem, no environment, no `direct-tcpip` back into the edge's own control
 * ports. A shell request with no PTY is what the edge answers with a handful of
 * plain lines, and requesting no command means there is nothing to run.
 *
 * ## Bounds
 *
 * The capture is capped in bytes, the wait is capped in time, and every failure
 * is returned as "no address" rather than thrown at a tunnel that is otherwise
 * working: a forward that is up but silent is reported as exactly that.
 *
 * The clock and the sleep are injected, so the wait-and-poll decision is
 * testable without a socket or a real second.
 */
internal class TunnelSession(
    private val session: ClientSession,
    private val maxBytes: Int = MAX_BANNER_BYTES,
    private val readTimeoutMs: Long = READ_TIMEOUT_MS,
    private val pollMs: Long = POLL_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val sleep: (Long) -> Unit = { millis -> Thread.sleep(millis) }
) : AutoCloseable {

    @Volatile
    private var channel: ChannelShell? = null

    private val capture = BannerCapture(maxBytes)

    /**
     * Opens the session channel and reads until an HTTPS address appears or the
     * deadline passes. Blocking; call from a background thread.
     *
     * A channel that cannot be opened is not a tunnel failure. The forward is
     * already up by then, and the caller reports the address as unknown — which
     * is the truth — instead of tearing down a tunnel that may be carrying
     * traffic.
     */
    fun openAndRead(): PublicUrl.Found {
        // A channel exists as soon as it is created, not only after `open`
        // succeeds. If the open or the verify throws, the half-built channel is
        // closed here: leaving it registered on the session would leak one
        // channel per failed attempt for as long as the session lives.
        var created: ChannelShell? = null
        try {
            created = session.createShellChannel()
            // Both streams are captured: an edge may write the greeting to
            // either, and the reference implementation reads both.
            created.setOut(capture)
            created.setErr(capture)
            created.open().verify(OPEN_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            channel = created
        } catch (_: Throwable) {
            created?.let { runCatching { it.close(false) } }
            return PublicUrl.read(capture.lines())
        }

        return awaitUrl(
            read = { capture.lines() },
            clock = clock,
            sleep = sleep,
            timeoutMs = readTimeoutMs,
            pollMs = pollMs
        )
    }

    /** Closes the session channel. The tunnel itself is the caller's to close. */
    override fun close() {
        val opened = channel ?: return
        channel = null
        runCatching { opened.close(false) }
    }

    companion object {
        /**
         * A banner is a handful of lines. 8 KiB is far more than any edge needs
         * and far less than enough to matter if one starts shouting.
         */
        const val MAX_BANNER_BYTES: Int = 8 * 1024

        private const val OPEN_TIMEOUT_MS: Long = 10_000

        /**
         * How long to wait for the address after the channel is open. The edge
         * prints it within a beat; five seconds covers a slow uplink without
         * making a connect that will never produce an address feel hung.
         */
        private const val READ_TIMEOUT_MS: Long = 5_000

        private const val POLL_MS: Long = 250
    }
}

/**
 * Waits for an address to appear in [read]'s output, up to [timeoutMs].
 *
 * Separated from the channel so the wait is provable without a socket: every
 * case below is a clock and a supplier, and the failure it must not have is
 * "wait longer than promised" or "return early with nothing".
 */
internal fun awaitUrl(
    read: () -> List<String>,
    clock: () -> Long,
    sleep: (Long) -> Unit,
    timeoutMs: Long,
    pollMs: Long
): PublicUrl.Found {
    val deadline = clock() + timeoutMs
    while (true) {
        val found = PublicUrl.read(read())
        if (found.preferred != null) return found
        val now = clock()
        if (now >= deadline) return found
        // Sleeping past the deadline would make the wait longer than the one
        // that was promised to the caller.
        sleep(minOf(pollMs, deadline - now).coerceAtLeast(1L))
    }
}

/**
 * A bounded, line-oriented capture of whatever the edge writes (D137).
 *
 * Everything past [maxBytes] is dropped, and the drop is not an error: by then
 * the address has either arrived or it has not. Lines are split on `\n` so the
 * parser sees the same text a terminal would.
 */
internal class BannerCapture(private val maxBytes: Int) : OutputStream() {

    private val builder = StringBuilder()
    private var stored = 0

    // SSH pumps the channel's stdout and stderr on separate threads, and both
    // are pointed at this one capture, so these writes race by construction.
    // `builder` and `stored` are only ever touched under this monitor, which is
    // the same one [lines] and [text] take.
    @Synchronized
    override fun write(value: Int) {
        appendByte(value)
    }

    @Synchronized
    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        val end = offset + length
        var index = offset
        while (index < end) {
            appendByte(bytes[index].toInt() and 0xff)
            index++
        }
    }

    /** Caller holds the monitor. Split out so the bulk write takes it once. */
    private fun appendByte(value: Int) {
        if (stored >= maxBytes) return
        stored++
        val char = value.toChar()
        // A CR is line noise on top of the LF that follows it.
        if (char != '\r') builder.append(char)
    }

    /** The captured text, split into lines, at the moment of the call. */
    @Synchronized
    fun lines(): List<String> = builder.toString().split('\n')

    @Synchronized
    fun text(): String = builder.toString()
}

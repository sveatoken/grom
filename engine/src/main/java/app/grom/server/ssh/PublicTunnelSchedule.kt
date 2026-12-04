// SPDX-License-Identifier: Apache-2.0
package app.grom.server.ssh

/**
 * When a public-URL session has to be replaced (D137).
 *
 * An edge ends a free session after a stated length. The address it issued is
 * tied to that session, so Grom replaces the session shortly before the edge
 * would end it and reports the new address — which is a different URL. The
 * replacement closes the old session first (the edge is not assumed to accept
 * two concurrent tunnels), so the address has a short gap while the new
 * session comes up; this schedule only decides *when* the attempt starts.
 *
 * This is deliberately a pure schedule: no thread, no clock read, no network.
 * The loop in [app.grom.server.ssh.SshTunnelManager] asks it two questions and
 * the tests ask it the same two.
 */
internal object PublicTunnelSchedule {

    /**
     * The length to assume only when the edge did not state one.
     *
     * It is the documented free-plan session length, and the code that uses it
     * says so: it is a fallback, never a measurement. When a banner states a
     * length, that length wins.
     */
    const val DEFAULT_SESSION_MS: Long = 60L * 60 * 1000

    /**
     * How long before the stated end the replacement is attempted. Two minutes:
     * the old session is closed before the replacement is dialled, so this lead
     * is the margin in which a failed attempt can be retried before the old
     * session would have expired anyway.
     */
    const val RENEW_LEAD_MS: Long = 2L * 60 * 1000

    /** The earliest a session could end and still leave room for the lead. */
    private const val MIN_SESSION_MS: Long = 60_000

    /**
     * When the session started at [startedAtMs] ends.
     *
     * [statedMs] is what the edge said; a value too short to renew inside is
     * ignored and the documented default is used instead, because renewing
     * after the session is already over would be a renewal that always fails.
     */
    fun expiresAt(startedAtMs: Long, statedMs: Long?): Long {
        val length = statedMs?.takeIf { it >= MIN_SESSION_MS } ?: DEFAULT_SESSION_MS
        return startedAtMs + length
    }

    /** The moment the replacement connection should be started. */
    fun renewAt(expiresAtMs: Long): Long = expiresAtMs - RENEW_LEAD_MS

    /** True when [nowMs] is at or past the renewal moment. */
    fun shouldRenew(nowMs: Long, expiresAtMs: Long): Boolean =
        nowMs >= renewAt(expiresAtMs)

    /**
     * How long to wait before a failed renewal is retried.
     *
     * Doubling from five seconds, capped at a minute. [failures] is the count of
     * consecutive failures, so a single bad moment costs five seconds and a
     * dead link does not spin.
     */
    fun retryDelayMs(failures: Int): Long {
        val doublings = failures.coerceIn(0, 8)
        val delay = 5_000L shl doublings
        return delay.coerceAtMost(MAX_RETRY_MS)
    }

    private const val MAX_RETRY_MS: Long = 60_000
}

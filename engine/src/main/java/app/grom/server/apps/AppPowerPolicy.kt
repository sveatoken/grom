// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

/**
 * Whether the server may keep the CPU awake because of hosted programs (D130).
 *
 * The rule is deliberately narrow. A wake lock held for the whole server would
 * keep a phone awake for a server that hosts nothing, so the lock exists only
 * while a program the operator installed is running — and each acquisition is
 * bounded by [MAX_HOLD_MS], then renewed on the supervisor tick. A leak can
 * therefore cost at most one window, never a night.
 *
 * Pure Kotlin so the decision is tested on the JVM; the Android class only
 * acquires and releases the platform lock.
 */
object AppPowerPolicy {

    /**
     * How long one acquisition lasts. The supervisor ticks far more often than
     * this, so a healthy server renews long before expiry and a stopped one lets
     * the lock lapse on its own.
     */
    const val MAX_HOLD_MS: Long = 10 * 60_000L

    /** True when at least one hosted program is supervised as running. */
    fun shouldHold(activePrograms: Int): Boolean = activePrograms > 0

    /**
     * True when the current acquisition must be renewed now: the lock is about
     * to expire and the reason for holding it still exists.
     */
    fun shouldRenew(heldSinceMs: Long, nowMs: Long): Boolean =
        nowMs - heldSinceMs >= MAX_HOLD_MS - RENEW_BEFORE_MS

    /** Renew a little early so the window never opens while a program works. */
    const val RENEW_BEFORE_MS: Long = 60_000L
}

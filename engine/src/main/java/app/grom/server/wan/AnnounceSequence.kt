// SPDX-License-Identifier: Apache-2.0
package app.grom.server.wan

/**
 * The publish counter a node uses when it announces where it is reachable
 * (D117, D124).
 *
 * A rendezvous record's `sequence` is what the relay uses to decide which of
 * two claims is newer, so it must be **strictly increasing for one identity**
 * and it must survive a process restart. A wall clock alone is not enough: two
 * announcements in the same millisecond would tie, and a clock that moved
 * backwards after a reboot would make a fresh record look older than the one
 * the relay already holds.
 *
 * The rule is therefore: the next sequence is the larger of `last + 1` and the
 * current time in milliseconds. Time keeps it roughly meaningful; `last + 1`
 * keeps it monotone no matter what the clock does. It is a pure function so the
 * whole matrix is a JVM test, and a host persists `last` wherever it persists
 * its own state.
 */
object AnnounceSequence {

    /** Nothing has been published yet. */
    const val FIRST: Long = 1L

    /**
     * The sequence for the next announcement.
     *
     * @param last the highest sequence this node has already published, or
     *   anything at or below zero when it has never published.
     * @param nowMs the wall clock at publish time.
     */
    fun next(last: Long, nowMs: Long): Long = maxOf(last + 1, nowMs)

    /**
     * Whether the relay may accept [offered] over a record it already holds
     * with [previous]. Equal is not newer: two documents at one sequence are a
     * disagreement, and the relay keeps the one it has (D117).
     */
    fun accepts(previous: Long, offered: Long): Boolean = offered > previous

    /** True when [candidate] is a legal sequence for a node with no history. */
    fun isFirst(candidate: Long): Boolean = candidate >= FIRST
}

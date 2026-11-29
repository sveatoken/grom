// SPDX-License-Identifier: Apache-2.0
package app.grom.server.embed

/**
 * The two actions a foreground notification may carry, and how they are read
 * back (D116).
 *
 * Background servers are started by a host and stopped by a host — until D116
 * there was no way to stop one from the notification, which meant the only exit
 * was to find the host's own screen. `Stop` and `Restart` fix that, and they are
 * the only two things a notification may ask the server to do.
 *
 * The security of the pair rests on two independent facts, and this object is
 * only the second:
 *
 *  1. **The receiver is not exported.** It is declared `exported="false"` in
 *     `:engine`'s manifest with no intent filter, so only this package can send
 *     it a broadcast at all; the `PendingIntent` the notification carries is
 *     `FLAG_IMMUTABLE`, so a holder of the notification cannot rewrite its
 *     action either.
 *  2. **The action name is compared exactly.** An intent that reaches the
 *     receiver with anything else — including a name in our own namespace that
 *     we never send — matches no [Command] and does nothing. There is no prefix
 *     match, no "starts with", and no default branch that falls back to stopping
 *     the server: a stop is the destructive one, so it can never be the answer
 *     to an unknown input.
 *
 * Pure Kotlin, so every branch is a JVM test rather than a claim about a
 * receiver nobody can run here.
 */
object NotificationAction {

    /** Stop the server. Delivered as an explicit, same-package broadcast. */
    const val ACTION_STOP: String = "app.grom.server.action.NOTIFICATION_STOP"

    /** Stop and start the server in place, without dropping the service. */
    const val ACTION_RESTART: String = "app.grom.server.action.NOTIFICATION_RESTART"

    /** What the receiver should do for a given intent action. */
    enum class Command {
        STOP,
        RESTART,

        /** No action on the intent: not something we sent. */
        IGNORE_NONE,

        /** An action string we do not issue: ignored, and never treated as Stop. */
        IGNORE_UNKNOWN
    }

    /**
     * Maps an intent action to the one thing it may do.
     *
     * Total by construction: `null` and every unknown string are ignored, so a
     * caller cannot forget a branch and accidentally stop a running server.
     */
    fun decide(action: String?): Command = when (action) {
        null -> Command.IGNORE_NONE
        ACTION_STOP -> Command.STOP
        ACTION_RESTART -> Command.RESTART
        else -> Command.IGNORE_UNKNOWN
    }

    /** True for the two actions this engine issues; used by tests and policy. */
    fun isIssued(action: String?): Boolean = when (decide(action)) {
        Command.STOP, Command.RESTART -> true
        Command.IGNORE_NONE, Command.IGNORE_UNKNOWN -> false
    }
}

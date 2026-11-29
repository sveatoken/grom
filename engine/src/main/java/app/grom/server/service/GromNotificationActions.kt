// SPDX-License-Identifier: Apache-2.0
package app.grom.server.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import app.grom.server.embed.NotificationAction

/**
 * The `Stop` and `Restart` buttons on the foreground notification (D116).
 *
 * A server started from a host's screen had no way back except that screen, and
 * an operator who has forgotten which app started it had none at all. This
 * receiver is the whole entry point for the two buttons, and it is deliberately
 * the smallest one Android offers:
 *
 *  * **Not exported.** `:engine`'s manifest declares it `exported="false"` with
 *    no intent filter, so only this package can send to it. The notification's
 *    `PendingIntent` is `FLAG_IMMUTABLE`, so whoever can read the notification
 *    cannot rewrite the action either. Nothing here is reachable from another
 *    app, which is why there is no permission and no uid check to get wrong.
 *  * **Exact action match.** [NotificationAction.decide] maps only the two names
 *    this engine issues to a command; everything else — including something in
 *    our own namespace — is ignored. A stop is destructive, so it is never the
 *    answer to an input we do not recognise.
 *  * **No work on the main thread beyond a hand-off.** `Stop` asks the platform
 *    to stop the service (which runs `onDestroy`, including the bounded
 *    notification flush); `Restart` asks the running service to rebuild itself on
 *    its own thread. Both return immediately, so a broadcast cannot be killed for
 *    running long.
 *
 * `Restart` rebuilds the runtime **inside** the service instead of stopping and
 * restarting the service. On Android 12+ a foreground-service start from the
 * background is refused, so a stop-then-start from a notification could not bring
 * the server back; rebuilding in place keeps the process, the foreground state
 * and the notification, and needs no exemption.
 */
class GromNotificationActions : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        when (NotificationAction.decide(intent?.action)) {
            NotificationAction.Command.STOP -> {
                Log.i(TAG, "notification action: stop")
                runCatching { context.stopService(Intent(context, GromService::class.java)) }
                    .onFailure { Log.w(TAG, "notification stop refused") }
            }
            NotificationAction.Command.RESTART -> {
                Log.i(TAG, "notification action: restart")
                // False means no service was running: nothing to restart, and
                // starting one from a background broadcast is exactly what
                // Android forbids. Doing nothing is the honest answer.
                if (!GromService.requestRestartFromNotification()) {
                    Log.i(TAG, "notification restart ignored: no server running")
                }
            }
            NotificationAction.Command.IGNORE_NONE,
            NotificationAction.Command.IGNORE_UNKNOWN -> {
                // The action text is not our constant, so it is not logged: an
                // unexpected sender must not be able to write into our log.
                Log.w(TAG, "notification action ignored: not one of ours")
            }
        }
    }

    companion object {
        private const val TAG = "GromNotification"
    }
}

// SPDX-License-Identifier: Apache-2.0
package app.grom.examples.embedded

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import app.grom.server.embed.EmbedAction
import app.grom.server.embed.EmbedConsent
import app.grom.server.embed.EmbedHealth
import app.grom.server.embed.EmbedSettings
import app.grom.server.embed.GromEmbed

/**
 * The whole "2 in 1" host flow, in the order an operator meets it (D112).
 *
 * Four steps, and nothing else is required: say what starts, record the answer,
 * start from a visible Activity, and show what was measured. Everything a host
 * needs on top of that — the port, the consent version, the health projection —
 * is engine behaviour behind these calls; a host that invents its own diagnosis
 * or its own port logic is doing work the engine already did.
 *
 * This file is compiled, so `:engine` cannot drift away from the API the guide
 * documents without the build failing. Its pure parts live in [EmbedMessages].
 */
object EmbedExample {

    /** Bump when the text below changes meaning (D88); pass the same to `start`. */
    const val NOTICE_VERSION: String = "1"

    /**
     * What the host shows before the first start.
     *
     * The engine owns no wording (D55): this is a template that a real host
     * translates and shortens, not a constant it inherits.
     */
    data class Notice(
        val version: String,
        val title: String,
        val body: String,
        val points: List<String>
    )

    fun notice(): Notice = Notice(
        version = NOTICE_VERSION,
        title = "Run a local server?",
        body = "This app can run a small server for its own features while it is open. " +
            "It uses a notification so Android does not stop it, and it works best when it is " +
            "exempt from battery optimisation. You can stop it at any time.",
        points = listOf(
            "Nothing is reachable from other devices unless you turn that on yourself.",
            "It never connects to an account or a cloud service.",
            "Android may still stop it (for example when the phone runs out of memory); " +
                "a stopped server does not delete your data."
        )
    )

    /**
     * `true` when the operator has not answered *this* notice.
     *
     * A recorded `true` from an older notice does not count, and neither does a
     * missing record: both mean the dialog is shown again (D88).
     */
    fun needsConsent(record: EmbedConsent.Record?): Boolean =
        record == null || record.noticeVersion != NOTICE_VERSION

    /**
     * Records the operator's answer. Call it from the dialog, before [start].
     *
     * "No" is recorded too — it clears an earlier "yes", so a refusal is not
     * overwritten by a stale agreement.
     */
    fun recordAnswer(context: Context, granted: Boolean) {
        GromEmbed.recordConsent(context, noticeVersion = NOTICE_VERSION, granted = granted)
    }

    /**
     * Starts the embedded server from a visible Activity.
     *
     * Not from `Application.onCreate`: on Android 12+ a foreground-service start
     * from the background is refused, and the refusal would be hidden behind a
     * spin that never ends. [GromEmbed.AUTO_PORT] keeps the server away from a
     * standalone Grom's 47001 without asking the operator what a port is — and
     * the same on the data plane (D113), whose default 47002 a standalone Grom
     * also holds. Both choices are returned, so the host can show them instead
     * of guessing.
     *
     * The returned message is a start *request*, not a health claim; ask
     * [health] for the measurement.
     */
    fun start(activity: Activity): EmbedMessages.Message {
        if (needsConsent(GromEmbed.consentRecord(activity))) {
            return EmbedMessages.startRefused(EmbedConsent.REQUIRED)
        }
        val copy = notification()
        val result = GromEmbed.start(
            activity,
            GromEmbed.Options(
                projectId = "embed-demo",
                projectTitle = "Embed demo",
                noticeVersion = NOTICE_VERSION,
                controlPort = GromEmbed.AUTO_PORT,
                dataPlanePort = GromEmbed.DATA_PLANE_AUTO_PORT,
                // D116: the notification belongs to the host that started the
                // server. Without these the operator of this app would read
                // "Grom is running" and have no way to stop it.
                notificationChannel = copy.channel,
                notificationTitle = copy.title,
                notificationText = copy.text,
                notificationControls = copy.controls
            )
        )
        if (!result.requested) return EmbedMessages.startRefused(result.reason, result.detail)
        return EmbedMessages.startRefused(null)
    }

    /**
     * The two halves of the boot recipe (D113).
     *
     * `enableStartOnBoot` is the operator's opt-in. The receiver that makes it
     * do anything is declared by the **host** (TWO-IN-ONE §3.4.1) and checked by
     * `tools/check-embed`, because a library cannot add a component the host did
     * not ask for — and this module is a library with no manifest of its own.
     */
    fun enableStartOnBoot(context: Context, enabled: Boolean) =
        GromEmbed.setStartOnBoot(context, enabled)

    /**
     * The notification wording this host asks for (D116).
     *
     * Three fields and one switch, and each one matters to an operator: the
     * channel is where they silence this server separately from the rest of the
     * app, the title is the only sentence they see on a locked screen, and the
     * buttons are how they stop the server without finding this screen again.
     *
     * The text must stay short and must never carry a credential — it is drawn,
     * not interpreted. The engine trims, collapses and caps it anyway, so a
     * translated string that runs long degrades instead of breaking.
     */
    data class NotificationCopy(
        val channel: String,
        val title: String,
        val text: String,
        val controls: Boolean
    )

    fun notification(): NotificationCopy = NotificationCopy(
        channel = "Embed demo server",
        title = "Embed demo is serving",
        text = "Keeps this app's local server reachable while it runs",
        controls = true
    )

    /** Stops the server and the heartbeat. Nothing on disk is deleted. */
    fun stop(context: Context) = GromEmbed.stop(context)

    /**
     * Measures and describes the server for the host's screen.
     *
     * The callback runs on a background thread; marshal to the main thread before
     * touching views.
     */
    fun health(context: Context, onMessage: (EmbedMessages.Message, EmbedHealth) -> Unit) {
        GromEmbed.health(context) { measured ->
            onMessage(EmbedMessages.health(measured), measured)
        }
    }

    /**
     * Opens the system screen an advice item points at.
     *
     * Vendor ROMs remove some of these pages, so the reminder is caught and the
     * code is reported instead of the app crashing on a missing Activity.
     */
    fun openAdvice(context: Context, action: EmbedAction): Boolean {
        val intent = EmbedSettings.intentFor(context, action) ?: return false
        return try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }
}

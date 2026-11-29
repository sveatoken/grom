// SPDX-License-Identifier: Apache-2.0
package app.grom.server.service

import android.content.Context
import app.grom.server.core.BindPolicy
import app.grom.server.embed.EmbedNotification

/**
 * Small typed wrapper over the app preferences (D14, D23, S3-R026…S3-R028).
 * Only non-secret, user-controlled settings live here; the token is in
 * [app.grom.server.store.SecureStore].
 */
object GromPrefs {

    private const val FILE = "grom"
    private const val KEY_START_ON_BOOT = "start_on_boot"
    private const val KEY_PORT = "port"
    private const val KEY_QUARANTINED = "quarantined"
    private const val KEY_QUARANTINE_REASON = "quarantine_reason"

    /**
     * The host's notification wording (D116).
     *
     * Stored here, and not only on the start intent, because a sticky restart
     * arrives with a `null` intent: without a durable copy, a restarted server
     * would silently fall back to "Grom is running" inside somebody else's app.
     * These four keys are **not secrets** — the host writes them, the operator
     * reads them on screen, and by contract they never contain a credential
     * (`docs/TWO-IN-ONE.md` §3.4.2). The token lives in
     * [app.grom.server.store.SecureStore].
     */
    private const val KEY_NOTIFY_CHANNEL = "notification.channel"
    private const val KEY_NOTIFY_TITLE = "notification.title"
    private const val KEY_NOTIFY_TEXT = "notification.text"
    private const val KEY_NOTIFY_CONTROLS = "notification.controls"

    private fun prefs(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun startOnBoot(context: Context): Boolean = prefs(context).getBoolean(KEY_START_ON_BOOT, false)

    fun setStartOnBoot(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_START_ON_BOOT, enabled).apply()
    }

    fun port(context: Context): Int {
        val value = prefs(context).getInt(KEY_PORT, BindPolicy.DEFAULT_PORT)
        return if (BindPolicy.isAllowedPort(value)) value else BindPolicy.DEFAULT_PORT
    }

    /**
     * Reserves the loopback control port for a host that cannot use 47001 (D85).
     *
     * Two Groms can share one phone — the standalone app and a host application
     * that embeds `:engine` are separate packages — so the second one must be
     * able to move off the default. Only `GromEmbed` writes this key; the
     * standalone app keeps the default and reports a conflict honestly instead
     * of silently moving to a port its clients do not know.
     */
    fun setPort(context: Context, port: Int) {
        if (BindPolicy.isAllowedPort(port)) {
            prefs(context).edit().putInt(KEY_PORT, port).apply()
        }
    }

    /** Quarantine survives process death and reboot (S3-R020). */
    fun isQuarantined(context: Context): Boolean = prefs(context).getBoolean(KEY_QUARANTINED, false)

    fun quarantineReason(context: Context): String? =
        prefs(context).getString(KEY_QUARANTINE_REASON, null)

    fun setQuarantined(context: Context, reason: String?) {
        prefs(context).edit()
            .putBoolean(KEY_QUARANTINED, reason != null)
            .putString(KEY_QUARANTINE_REASON, reason)
            .apply()
    }

    /**
     * The host's notification request, as stored (D116).
     *
     * Only fields a host actually supplied are present; the rest are `null`, so
     * the engine default applies. Nothing is sanitised here — [EmbedNotification]
     * cleans on the way in and on the way out, so a value written by an older
     * build is still safe to draw.
     */
    fun notification(context: Context): EmbedNotification.HostValues {
        val prefs = prefs(context)
        return EmbedNotification.HostValues(
            channelTitle = prefs.getString(KEY_NOTIFY_CHANNEL, null),
            title = prefs.getString(KEY_NOTIFY_TITLE, null),
            text = prefs.getString(KEY_NOTIFY_TEXT, null),
            controls = if (prefs.contains(KEY_NOTIFY_CONTROLS)) {
                prefs.getBoolean(KEY_NOTIFY_CONTROLS, false)
            } else {
                null
            }
        )
    }

    /**
     * Persists a host's notification request, field by field.
     *
     * A `null` field removes its key instead of writing an empty string: "the
     * host did not say" and "the host said blank" resolve to the same text, but
     * only the first keeps the door open for an engine default to change.
     */
    fun saveNotification(context: Context, values: EmbedNotification.HostValues) {
        val editor = prefs(context).edit()
        if (values.channelTitle == null) editor.remove(KEY_NOTIFY_CHANNEL)
        else editor.putString(KEY_NOTIFY_CHANNEL, values.channelTitle)
        if (values.title == null) editor.remove(KEY_NOTIFY_TITLE)
        else editor.putString(KEY_NOTIFY_TITLE, values.title)
        if (values.text == null) editor.remove(KEY_NOTIFY_TEXT)
        else editor.putString(KEY_NOTIFY_TEXT, values.text)
        if (values.controls == null) editor.remove(KEY_NOTIFY_CONTROLS)
        else editor.putBoolean(KEY_NOTIFY_CONTROLS, values.controls)
        editor.apply()
    }
}

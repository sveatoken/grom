// SPDX-License-Identifier: Apache-2.0
package app.grom.server.service

import android.content.Context
import android.os.PowerManager
import app.grom.server.apps.AppPowerPolicy

/**
 * The partial wake lock that hosted programs need, and nothing more (D130).
 *
 * Acquired only while at least one hosted program is running, for a bounded
 * window ([AppPowerPolicy.MAX_HOLD_MS]) that the supervisor renews. Released
 * the moment the last program stops, and on service shutdown.
 *
 * `setReferenceCounted(false)` keeps a double acquisition from requiring a
 * matching double release; the value held here is the only truth.
 */
class AppWakeLock(context: Context) {

    private val power: PowerManager? =
        runCatching { context.getSystemService(PowerManager::class.java) }.getOrNull()

    private var lock: PowerManager.WakeLock? = null
    private var heldSinceMs: Long = 0L

    /**
     * Brings the lock in line with how many programs are running.
     *
     * Never throws: a device that refuses a wake lock is a diagnostic, not a
     * reason to stop the server.
     */
    fun sync(activePrograms: Int, nowMs: Long = System.currentTimeMillis()) {
        if (!AppPowerPolicy.shouldHold(activePrograms)) {
            release()
            return
        }
        val current = lock
        if (current == null) {
            acquire(nowMs)
        } else if (!current.isHeld || AppPowerPolicy.shouldRenew(heldSinceMs, nowMs)) {
            release()
            acquire(nowMs)
        }
    }

    fun release() {
        runCatching { lock?.takeIf { it.isHeld }?.release() }
        lock = null
        heldSinceMs = 0L
    }

    /** Only for the status document: is the CPU being held awake right now? */
    fun isHeld(): Boolean = runCatching { lock?.isHeld == true }.getOrDefault(false)

    private fun acquire(nowMs: Long) {
        val manager = power ?: return
        val created = runCatching {
            manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG).apply {
                setReferenceCounted(false)
                acquire(AppPowerPolicy.MAX_HOLD_MS)
            }
        }.getOrNull() ?: return
        lock = created
        heldSinceMs = nowMs
    }

    private companion object {
        const val TAG: String = "grom:hosted-apps"
    }
}

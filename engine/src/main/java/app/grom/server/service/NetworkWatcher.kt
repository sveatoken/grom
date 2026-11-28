// SPDX-License-Identifier: Apache-2.0
package app.grom.server.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log

/**
 * Tells the runtime when the device's networks changed (D114).
 *
 * This is the *only* new thing here: a callback, not a decision. The question
 * "is the bound address still assigned" lives in
 * `SuperBindPolicy.isStale`, which is pure Kotlin and JVM-tested; this class
 * only says *when* to ask it. Keeping the split is what stops a network change
 * from becoming a rebind storm decided inside an Android callback.
 *
 * Two rules make it behave on a phone:
 *
 *  - **No timer.** Registration is a callback, so nothing wakes the process when
 *    the network is quiet. `registerDefaultNetworkCallback` is the smallest
 *    request that reports "the default network changed"; no polling, no
 *    `NetworkRequest` builder with capabilities we do not use.
 *  - **Every callback is advisory.** A `onAvailable`/`onLost` may arrive long
 *    after the fact, or not at all when the phone is in Doze. The reconcile
 *    therefore re-reads the interfaces when it runs and does nothing when the
 *    address is still assigned — the callback is a hint, the measurement is the
 *    truth.
 *
 * `onUnavailable` is deliberately not overridden: it fires for a request that
 * could not be satisfied, and registration here never asks for a specific
 * network.
 */
class NetworkWatcher(
    context: Context,
    private val onNetworksChanged: () -> Unit,
    private val logger: (String) -> Unit = {}
) {

    private val connectivity: ConnectivityManager? = try {
        context.applicationContext.getSystemService(ConnectivityManager::class.java)
    } catch (failure: Throwable) {
        // A vendor build can refuse the service lookup; the server then simply
        // keeps the address it bound at start, which is the pre-D114 behaviour.
        log("network watcher unavailable: ${failure.javaClass.simpleName}")
        null
    }

    @Volatile
    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = reconcile("available")

        override fun onLost(network: Network) = reconcile("lost")

        override fun onCapabilitiesChanged(
            network: Network,
            capabilities: NetworkCapabilities
        ) = reconcile("capabilities")

        private fun reconcile(reason: String) {
            try {
                onNetworksChanged()
            } catch (failure: Throwable) {
                // A failing reconcile must never take the process down: the
                // plane keeps listening and the next change asks again.
                log("data plane reconcile failed ($reason): ${failure.javaClass.simpleName}")
            }
        }
    }

    /** Registers the callback once. Safe to call twice. */
    fun start() {
        val manager = connectivity ?: return
        if (registered) return
        registered = try {
            manager.registerDefaultNetworkCallback(callback)
            true
        } catch (failure: Throwable) {
            // Documented to throw for a bad callback or a dead binder. The
            // server keeps working with the address it has (D114 is an
            // improvement, never a new dependency of the plane being up).
            log("network callback not registered: ${failure.javaClass.simpleName}")
            false
        }
    }

    /** Removes the callback; the service calls this on stop, like every radio. */
    fun stop() {
        val manager = connectivity ?: return
        if (!registered) return
        registered = false
        runCatching { manager.unregisterNetworkCallback(callback) }
            .onFailure { log("network callback not unregistered: ${it.javaClass.simpleName}") }
    }

    private fun log(line: String) {
        logger(line)
        Log.i(TAG, line)
    }

    private companion object {
        const val TAG = "GromNetworkWatcher"
    }
}


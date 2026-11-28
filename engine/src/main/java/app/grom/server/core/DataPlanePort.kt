// SPDX-License-Identifier: Apache-2.0
package app.grom.server.core

import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * Which port the public data plane should serve (D113).
 *
 * [ControlPort] solved this for the control plane in D85/D89, and the same
 * phone-holds-two-Groms problem applies one port over: the standalone app and
 * every embedding host default to 47002, and the second one to start cannot
 * bind. The control port moving was not enough — a host that never touched the
 * data plane port still could not run beside an installed Grom.
 *
 * The rules are deliberately the control plane's rules, for the same reasons:
 *
 *  1. **an explicit port is used exactly**; a taken one is named
 *     ([PORT_IN_USE]) instead of being silently replaced by a neighbour, which
 *     would leave every client pointing at a port nobody serves;
 *  2. **an automatic choice is stable between runs** — an automatic choice that
 *     moved on every restart would break the tunnel target, the hub and the
 *     host's own bookmarks;
 *  3. **an automatic choice never lands on the standalone default** (47002) nor
 *     on the control plane's port, so "the host asked for AUTO" cannot collide
 *     by construction;
 *  4. **no automatic choice at all is a refusal** ([PORT_IN_USE]) — never a
 *     quiet fallback to something that happens to work.
 *
 * Unlike the control plane, a data plane port change *can* be applied to a
 * running server: the data plane is reloaded on its own, so there is no
 * [ControlPort.RESTART_REQUIRED] equivalent here. The process and the control
 * listener are untouched (see `ServerRuntime.applyDataPlanePort`).
 *
 * The probe is injected into [resolve] so the whole matrix is a JVM test
 * (D30); [isFree] is the only function that opens a socket.
 */
object DataPlanePort {

    /**
     * The sentinel a host passes when it does not want to think about ports.
     * Shared with [ControlPort] so there is exactly one definition of "auto".
     */
    const val AUTO_PORT: Int = ControlPort.AUTO_PORT

    /**
     * Where an automatic data plane choice looks.
     *
     * Deliberately below the control plane's `47100..47199` and above the
     * standalone default, so an embedding host and an installed Grom cannot
     * collide on either plane by accident. A host that wants a port near its
     * control port can still ask for one explicitly.
     */
    val AUTO_RANGE: IntRange = 47_003..47_099

    /** A port the bind policy refuses before a socket exists. */
    const val NOT_ALLOWED: String = "BAD_DATA_PLANE_PORT"

    /** The chosen port is already held by another listener. */
    const val PORT_IN_USE: String = ControlPort.PORT_IN_USE

    /** The data plane must not share the control plane's port. */
    const val PORT_CONFLICT: String = "PORT_CONFLICT"

    /**
     * Which port the server should serve, as a decision rather than an attempt.
     *
     * @param requested what the host asked for: `null` keeps [stored],
     *   [AUTO_PORT] asks for a remembered or first free port from [AUTO_RANGE],
     *   anything else is a specific choice.
     * @param stored the port persisted in the saved data plane configuration.
     * @param controlPort the control plane's port, which the data plane must
     *   never share — the config contract refuses it as `PORT_CONFLICT`.
     * @param isFree the probe; injectable so every branch is testable without a
     *   socket.
     */
    fun resolve(
        requested: Int?,
        stored: Int,
        controlPort: Int,
        isFree: (Int) -> Boolean
    ): PortChoice {
        if (requested != null && requested != AUTO_PORT) {
            if (!BindPolicy.isAllowedPort(requested)) return PortChoice(requested, NOT_ALLOWED)
            if (requested == controlPort) return PortChoice(requested, PORT_CONFLICT)
            if (!isFree(requested)) return PortChoice(requested, PORT_IN_USE)
            return PortChoice(requested)
        }
        if (requested == AUTO_PORT) {
            // Reuse the stored choice while it is still usable: the tunnel
            // target, a paired server and the host's bookmarks all remember a
            // port, so an automatic choice has to be stable between restarts.
            if (usable(stored, controlPort) && isFree(stored)) return PortChoice(stored)
            val picked = AUTO_RANGE.firstOrNull { it != controlPort && isFree(it) }
            return if (picked != null) {
                PortChoice(picked)
            } else {
                // Every port in the band is held. Say so; do not move the host
                // onto a port it did not ask for.
                PortChoice(stored, PORT_IN_USE)
            }
        }
        if (!BindPolicy.isAllowedPort(stored)) return PortChoice(stored, NOT_ALLOWED)
        if (stored == controlPort) return PortChoice(stored, PORT_CONFLICT)
        if (!isFree(stored)) return PortChoice(stored, PORT_IN_USE)
        return PortChoice(stored)
    }

    /** A remembered port is reusable when it is bindable, not the default and not the control plane's. */
    private fun usable(port: Int, controlPort: Int): Boolean =
        BindPolicy.isAllowedPort(port) &&
            port != SuperBindPolicy.DEFAULT_PORT &&
            port != controlPort

    /**
     * True when nothing holds [port] on [address] right now.
     *
     * The address is the one the saved configuration will really bind, so a LAN
     * plane is probed on its LAN address rather than on loopback — a listener
     * on `192.168.x.y:47002` does not block a loopback bind, and probing the
     * wrong address would hand the host a "free" answer the real bind refuses.
     *
     * A port outside `1..65535` is never free: the bind policy would refuse it
     * anyway, and calling it available would send the caller into a start that
     * cannot succeed.
     */
    fun isFree(port: Int, address: InetAddress = BindPolicy.loopbackAddress()): Boolean {
        if (!BindPolicy.isAllowedPort(port)) return false
        return try {
            ServerSocket().use { socket ->
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(address, port), 1)
            }
            true
        } catch (_: BindException) {
            // The address is definitely held: this is the answer callers want.
            false
        } catch (_: Exception) {
            // The probe could not run (for example a main-thread socket policy).
            // That is not evidence the port is taken, and the real bind is
            // authoritative, so do not invent a conflict.
            true
        }
    }
}

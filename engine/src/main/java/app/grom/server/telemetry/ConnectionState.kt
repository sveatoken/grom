// SPDX-License-Identifier: Apache-2.0
package app.grom.server.telemetry

/**
 * How a peer can reach this server right now (D120).
 *
 * It is a *measured* projection, not a mode switch. Each input is nullable
 * because the honest answer to "is there internet?" on a phone is sometimes
 * "the system did not say" — and that answer is [LinkState.UNKNOWN], never
 * [LinkState.OFFLINE] and never [LinkState.LAN].
 *
 * The states describe reachability, in the order a caller should prefer:
 *
 *  * [RELAY] — a relay path is live, so a peer can reach this server from
 *    anywhere.
 *  * [LAN] — the data plane is bound to a network address and a local network
 *    exists, so a peer on the same network can dial it.
 *  * [LOCAL] — the server is up but only loopback is bound: this phone can use
 *    it, nobody else can.
 *  * [OFFLINE] — no server and no relay.
 *  * [UNKNOWN] — nothing was measured.
 */
enum class LinkState(val wireName: String) {
    RELAY("relay"),
    LAN("lan"),
    LOCAL("local"),
    OFFLINE("offline"),
    UNKNOWN("unknown");

    /** True when a peer other than this phone can reach the server. */
    fun isReachable(): Boolean = this == RELAY || this == LAN

    companion object {
        fun fromWire(raw: String?): LinkState? =
            entries.firstOrNull { it.wireName == raw?.trim() }
    }
}

/** What the data plane is bound to, as the status document already knows it. */
enum class BindKind {
    LOOPBACK,
    LAN,
    PUBLIC,
    NONE
}

object ConnectionState {

    /**
     * Decides the reachability state from measured facts.
     *
     * @param serving whether the data plane is running; null when not measured.
     * @param bind what it is bound to; [BindKind.NONE] when it is not serving.
     * @param localNetworkPresent whether a LAN interface is up; null when the
     *   platform refused to enumerate interfaces (D114).
     * @param relayConnected whether a live relay/forward exists; null unknown.
     */
    fun decide(
        serving: Boolean?,
        bind: BindKind,
        localNetworkPresent: Boolean?,
        relayConnected: Boolean?
    ): LinkState {
        if (serving == null && relayConnected == null) return LinkState.UNKNOWN
        // A live relay makes the server reachable regardless of the bind; it is
        // the only path that works behind CGNAT.
        if (relayConnected == true) return LinkState.RELAY
        if (serving == false) {
            return if (relayConnected == false) LinkState.OFFLINE else LinkState.UNKNOWN
        }
        if (serving == null) return LinkState.UNKNOWN
        return when (bind) {
            BindKind.NONE -> LinkState.OFFLINE
            BindKind.LOOPBACK -> LinkState.LOCAL
            BindKind.LAN, BindKind.PUBLIC -> when (localNetworkPresent) {
                true -> LinkState.LAN
                // Bound to a specific address the device no longer has: this is
                // the D114 stale case, and calling it LAN would be the lie that
                // decision removed.
                false -> LinkState.OFFLINE
                null -> LinkState.UNKNOWN
            }
        }
    }

    /** The status projection: a state and a stable sentence, no address (D59). */
    fun toJson(state: LinkState): Map<String, Any?> = linkedMapOf(
        "state" to state.wireName,
        "reachable" to state.isReachable()
    )
}

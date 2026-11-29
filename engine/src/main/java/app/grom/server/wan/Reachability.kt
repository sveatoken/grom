// SPDX-License-Identifier: Apache-2.0
package app.grom.server.wan

/**
 * How this node will try to reach a peer over the internet (D117).
 *
 * The decision is deliberately conservative. A direct path is claimed only when
 * something actually makes it plausible — a public endpoint on one side, or two
 * cone NATs, or a punch that has already been confirmed by a received datagram.
 * Everything else falls back to a relay, because a wrong "direct" costs a
 * timeout on every call while a relay always works, only slower.
 *
 * There is no third answer here. A caller that reads [Path.NONE] knows there is
 * neither a working direct path nor a relay, and must say so instead of retrying
 * forever without telling the operator.
 */
enum class NatType {
    /** No NAT: a publicly routed address. */
    OPEN,

    /** Endpoint-independent mapping: hole punching usually works. */
    CONE,

    /** Endpoint-dependent mapping: a punch very rarely succeeds. */
    SYMMETRIC,

    /** Nothing was measured; the layer may not assume any of the above. */
    UNKNOWN
}

/** The route a peer will be reached on. */
enum class Path(val wireName: String) {
    /** The peer can be dialled at the endpoint it published. */
    DIRECT("direct"),

    /** Both sides must send first; the rendezvous node only signalled it. */
    HOLE_PUNCH("hole_punch"),

    /** All traffic goes through the relay; slower, always available. */
    RELAY("relay"),

    /** No path exists; the caller must report this, not retry silently. */
    NONE("none")
}

/** Why [Reachability.decide] chose its path. Stable and safe to log. */
enum class ReachabilityReason(val wireName: String) {
    PUBLIC_ENDPOINT("public_endpoint"),
    PUNCH_CONFIRMED("punch_confirmed"),
    CONE_BOTH("cone_both"),
    SYMMETRIC_NAT("symmetric_nat"),
    NAT_UNKNOWN("nat_unknown"),
    NO_PEER_ENDPOINT("no_peer_endpoint"),
    RELAY_UNAVAILABLE("relay_unavailable");

    companion object {
        fun fromWire(raw: String?): ReachabilityReason? =
            entries.firstOrNull { it.wireName == raw?.trim() }
    }
}

/** The chosen path and the sentence that explains it. */
data class ReachabilityPlan(
    val path: Path,
    val reason: ReachabilityReason
) {

    fun isDirect(): Boolean = path == Path.DIRECT

    fun needsRelay(): Boolean = path == Path.RELAY

    fun toJson(): Map<String, Any?> = linkedMapOf(
        "path" to path.wireName,
        "reason" to reason.wireName
    )
}

object Reachability {

    /**
     * Chooses a path from measured NAT facts only.
     *
     * @param localNat this device's mapping behaviour, [NatType.UNKNOWN] when
     *   nothing probed it.
     * @param remoteNat what the peer reported, or null when it reported nothing.
     * @param hasRemoteEndpoint whether the peer's signed record carried at least
     *   one usable address.
     * @param punchConfirmed whether a datagram from the peer already arrived on
     *   a punched path. This is a measurement, not a hope.
     * @param relayAvailable whether the operator configured a relay node.
     */
    fun decide(
        localNat: NatType,
        remoteNat: NatType?,
        hasRemoteEndpoint: Boolean,
        punchConfirmed: Boolean,
        relayAvailable: Boolean
    ): ReachabilityPlan {
        // A confirmed punch outranks every NAT guess: a datagram arrived.
        if (punchConfirmed) {
            return ReachabilityPlan(Path.HOLE_PUNCH, ReachabilityReason.PUNCH_CONFIRMED)
        }
        if (!hasRemoteEndpoint) {
            return if (relayAvailable) {
                ReachabilityPlan(Path.RELAY, ReachabilityReason.NO_PEER_ENDPOINT)
            } else {
                ReachabilityPlan(Path.NONE, ReachabilityReason.NO_PEER_ENDPOINT)
            }
        }
        // One publicly reachable side is enough for a plain inbound dial.
        if (localNat == NatType.OPEN || remoteNat == NatType.OPEN) {
            return ReachabilityPlan(Path.DIRECT, ReachabilityReason.PUBLIC_ENDPOINT)
        }
        // Two cone NATs are the textbook punchable pair.
        if (localNat == NatType.CONE && remoteNat == NatType.CONE) {
            return ReachabilityPlan(Path.HOLE_PUNCH, ReachabilityReason.CONE_BOTH)
        }
        // A symmetric side makes the mapped port differ per destination; a punch
        // is not worth claiming without a measurement.
        if (localNat == NatType.SYMMETRIC || remoteNat == NatType.SYMMETRIC) {
            return if (relayAvailable) {
                ReachabilityPlan(Path.RELAY, ReachabilityReason.SYMMETRIC_NAT)
            } else {
                ReachabilityPlan(Path.NONE, ReachabilityReason.SYMMETRIC_NAT)
            }
        }
        // Anything still unknown is not a basis for "direct".
        return if (relayAvailable) {
            ReachabilityPlan(Path.RELAY, ReachabilityReason.NAT_UNKNOWN)
        } else {
            ReachabilityPlan(Path.NONE, ReachabilityReason.NAT_UNKNOWN)
        }
    }
}

// SPDX-License-Identifier: Apache-2.0
package app.grom.server.core

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * How the public data plane chooses its listening address (D39, S5-R006…S5-R012).
 *
 * This is deliberately separate from [BindPolicy], which stays loopback-only for
 * the control plane. A non-loopback choice here is always an explicit operator
 * decision; it is never a fallback.
 */
enum class BindMode {
    /** `127.0.0.1` only. The default and the only mode that needs no credential. */
    LOOPBACK,

    /** The device's current site-local IPv4 address, so a phone on Wi-Fi is reachable. */
    LAN,

    /** The wildcard IPv4 address (all interfaces). Requires an explicit acknowledgement. */
    PUBLIC
}

sealed class BindResolution {
    data class Bound(val address: InetAddress, val display: String) : BindResolution()
    data class Rejected(val code: String, val message: String) : BindResolution()
}

/**
 * Whether the address a listening plane is bound to still exists on this device
 * (D114).
 *
 * It is a *measurement*, not a guess. A phone changes networks — Wi-Fi to
 * cellular, a new DHCP lease, a hotspot or a VPN switched on and off — and a
 * plane bound to `192.168.x.y:47002` keeps its socket while that address goes
 * away. The listener still reports `running: true` and nothing can reach it.
 * Saying so is the whole point of this value, and [UNKNOWN] exists so a failed
 * enumeration is never turned into either answer.
 */
enum class BindFreshness {
    /** The address is still assigned, or the bind names none that can vanish. */
    FRESH,

    /** The bound address is no longer assigned: the listener cannot be reached. */
    STALE,

    /** Nothing was measured — nothing is bound, or the interfaces could not be read. */
    UNKNOWN
}

object SuperBindPolicy {

    const val DEFAULT_PORT: Int = 47002

    /**
     * Recorded here so that no other file needs to mention it; `tools/test-policy`
     * allows this literal only inside a bind-policy file.
     */
    private const val WILDCARD_V4: String = "0.0.0.0"

    private val WILDCARD_BYTES = byteArrayOf(0, 0, 0, 0)

    /**
     * Resolves a mode to a concrete address. [candidates] is injectable so the
     * selection rule is testable without touching the host's interfaces.
     */
    fun resolve(
        mode: BindMode,
        candidates: List<InetAddress> = localAddresses()
    ): BindResolution = when (mode) {
        BindMode.LOOPBACK -> BindResolution.Bound(BindPolicy.loopbackAddress(), "127.0.0.1")
        BindMode.LAN -> {
            val lan = selectLan(candidates)
            if (lan == null) {
                BindResolution.Rejected(
                    "NO_LAN_ADDRESS",
                    "no LAN address is assigned; connect to Wi-Fi or Ethernet and start again"
                )
            } else {
                BindResolution.Bound(lan, lan.hostAddress ?: "lan")
            }
        }
        BindMode.PUBLIC -> BindResolution.Bound(
            InetAddress.getByAddress(WILDCARD_BYTES),
            WILDCARD_V4
        )
    }

    /**
     * Prefers a private (site-local) IPv4 address, then any non-loopback IPv4.
     * Link-local and loopback addresses are never selected.
     */
    fun selectLan(candidates: List<InetAddress>): InetAddress? {
        val usable = candidates.filter {
            it is Inet4Address && !it.isLoopbackAddress && !it.isAnyLocalAddress && !it.isLinkLocalAddress
        }
        return usable.firstOrNull { it.isSiteLocalAddress }
            ?: usable.firstOrNull()
    }

    /** Enumerates the interface addresses visible to the app. */
    fun localAddresses(): List<InetAddress> = localAddressesOrNull() ?: emptyList()

    /**
     * The same enumeration, with the failure kept apart from the answer (D114).
     *
     * [localAddresses] collapses "this device has no LAN address" and "the
     * interfaces could not be read" into one empty list, which is the right
     * answer when choosing an address at start (`NO_LAN_ADDRESS` either way).
     * It is the wrong answer for a *staleness* question: a locked-down ROM that
     * refuses enumeration would make every LAN bind look dead. `null` here
     * means "not measured", and [isStale] turns it into [BindFreshness.UNKNOWN].
     */
    fun localAddressesOrNull(): List<InetAddress>? {
        return try {
            val result = ArrayList<InetAddress>()
            // A platform that reports no list at all has told us nothing.
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (networkInterface in interfaces) {
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                for (address in networkInterface.inetAddresses) {
                    if (!address.isLoopbackAddress) result.add(address)
                }
            }
            result
        } catch (_: Exception) {
            // Interface enumeration can fail on locked-down devices. An empty
            // list turns LAN mode into a truthful NO_LAN_ADDRESS at start; for
            // staleness it must stay "unknown" instead.
            null
        }
    }

    /**
     * Whether a bound resolution still names an address this device has (D114).
     *
     * Only a **specific** address can go stale, and the resolution itself says
     * which kind it is — no mode needs to be passed in and none is trusted:
     *
     *  - a **loopback** bind never goes stale, because `127.0.0.1` is always
     *    assigned while the stack exists;
     *  - the **wildcard** bind (`PUBLIC`) never goes stale either: it listens on
     *    whatever the device has now, so a network change is invisible to it;
     *  - any other address is the one `LAN` chose, and it is assigned only
     *    while the interface that carries it is up.
     *
     * [addresses] is nullable on purpose: `null` is "not measured" and yields
     * [BindFreshness.UNKNOWN], never `STALE`, so a ROM that refuses
     * enumeration cannot make a healthy server look broken.
     */
    fun isStale(bound: BindResolution, addresses: List<InetAddress>?): BindFreshness =
        when (bound) {
            is BindResolution.Rejected -> BindFreshness.UNKNOWN
            is BindResolution.Bound -> isStale(bound.address, addresses)
        }

    /**
     * The same question for an address already in hand, such as the one a live
     * listener is bound to.
     */
    fun isStale(address: InetAddress?, addresses: List<InetAddress>?): BindFreshness {
        if (address == null) return BindFreshness.UNKNOWN
        if (address.isLoopbackAddress || address.isAnyLocalAddress) return BindFreshness.FRESH
        val current = addresses ?: return BindFreshness.UNKNOWN
        return if (current.any { sameAddress(it, address) }) {
            BindFreshness.FRESH
        } else {
            BindFreshness.STALE
        }
    }

    /**
     * Address identity by bytes, not by [InetAddress.equals].
     *
     * `Inet6Address` equality includes the scope id, so the same link-local
     * address seen through two interfaces compares unequal. This policy never
     * selects a link-local address, but the comparison is the one that answers
     * "does this interface still hold that address" rather than "did we build
     * the same object twice".
     */
    private fun sameAddress(first: InetAddress, second: InetAddress): Boolean =
        first.address.contentEquals(second.address)

    /** True only for the wildcard address; used by the start-time policy check. */
    fun isWildcard(address: InetAddress?): Boolean =
        address != null && address.isAnyLocalAddress

    /** A human label for the status document. Never includes a secret. */
    fun describe(bind: BindResolution, port: Int): String = when (bind) {
        is BindResolution.Bound -> "${bind.display}:$port"
        is BindResolution.Rejected -> "not bound (${bind.code})"
    }
}

// SPDX-License-Identifier: Apache-2.0
package app.grom.server.core

/** Whether a data plane whose address may have vanished should be rebuilt (D114). */
enum class RebindDecision {
    /** Leave the listener exactly as it is. */
    HOLD,

    /** Rebuild it so it binds the address the device has now. */
    REBIND
}

/**
 * The one decision behind `ServerRuntime.refreshDataPlane()` (D114).
 *
 * The network callback fires whenever Android notices a network change, which
 * on a phone means it fires for things that did not break anything: a
 * capabilities update, a metered flag, a second Wi-Fi network. Rebuilding the
 * data plane for those would drop every open connection for no reason, so the
 * callback is only ever a **question**, and this is the answer.
 *
 * A rebuild is allowed in exactly one combination:
 *
 *  - the plane is **serving** — a stopped or disabled plane has no address to
 *    lose, and binding one that nobody asked for is the thing
 *    `reloadSuperServer` refuses with `SERVER_STOPPED`;
 *  - the bound address is measured **`STALE`** — `FRESH` needs nothing, and
 *    `UNKNOWN` (the interfaces could not be read) must not be turned into a
 *    reason to move a healthy listener. A missing measurement is not evidence.
 *
 * Pure Kotlin on purpose: the Android callback cannot be unit-tested, but every
 * combination of its two inputs can be, and the failure it prevents — a rebind
 * loop that tears down a working server — is exactly what a test should hold.
 */
object DataPlaneRebindPolicy {

    fun decide(serving: Boolean, freshness: BindFreshness): RebindDecision =
        if (serving && freshness == BindFreshness.STALE) {
            RebindDecision.REBIND
        } else {
            RebindDecision.HOLD
        }
}

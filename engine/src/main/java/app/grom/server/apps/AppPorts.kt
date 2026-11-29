// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

/**
 * Which loopback port a hosted program listens on (D126).
 *
 * The same shape as [app.grom.server.core.ControlPort] and
 * [app.grom.server.core.DataPlanePort], for the same reason: a port is a
 * decision, and "it happened to bind" is not a decision.
 *
 * The range is above every range the server itself uses (47001 control plane,
 * 47002 data plane, 47003..47099 automatic data plane, 47100..47199 automatic
 * control port), so a hosted program cannot collide with Grom's own listeners
 * by construction.
 *
 * A probe is not a reservation. The authoritative answer is the program's own
 * bind; the probe only makes a conflict arrive earlier and with a name.
 */
object AppPorts {

    /** Where an automatic choice looks. Deliberately disjoint from Grom's own. */
    val AUTO_RANGE: IntRange = 47200..47299

    /**
     * @param requested the operator's explicit port, or `null` for automatic
     * @param preferred a port this application used before, reused when free
     * @param isFree the probe; injectable so the matrix is testable (D30)
     */
    fun resolve(
        requested: Int?,
        preferred: Int?,
        isFree: (Int) -> Boolean
    ): Choice {
        if (requested != null) {
            return if (requested !in AUTO_RANGE && requested !in 1024..65535) {
                Choice.Rejected("BAD_APP_PORT")
            } else if (isFree(requested)) {
                Choice.Bound(requested, explicit = true)
            } else {
                // An explicit choice is never silently replaced: the operator
                // asked for that port, so the answer is its name.
                Choice.Rejected("PORT_IN_USE")
            }
        }

        if (preferred != null && preferred in AUTO_RANGE && isFree(preferred)) {
            return Choice.Bound(preferred, explicit = false)
        }

        for (port in AUTO_RANGE) {
            if (isFree(port)) return Choice.Bound(port, explicit = false)
        }
        return Choice.Rejected("PORT_RANGE_EXHAUSTED")
    }

    sealed interface Choice {
        data class Bound(val port: Int, val explicit: Boolean) : Choice

        data class Rejected(val code: String) : Choice
    }
}

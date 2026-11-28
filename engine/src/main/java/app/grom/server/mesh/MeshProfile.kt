// SPDX-License-Identifier: Apache-2.0
package app.grom.server.mesh

/**
 * Which radios this *build* can run (D115).
 *
 * The engine is one library with two manifest profiles. A `core` host gets the
 * whole server and the LAN carrier, but no Bluetooth, Wi-Fi Direct or legacy
 * location permissions, so two of the four radios cannot run there — not
 * because the phone lacks hardware, and not because the operator refused, but
 * because the application never declared the permission. That is a third state,
 * and it is the one the screen used to get wrong: it reported the permission as
 * "missing" and offered a request Android answers with an immediate denial, so
 * the row asked forever for something the app could never be granted.
 *
 * The decision is pure Kotlin: it takes the set of permissions the *package*
 * declares — read from `PackageManager` — and answers per radio. Nothing here
 * imports `android.*`, so every branch is a JVM test, exactly like the
 * discovery book and the Doctor's rules.
 */
object MeshProfile {

    /**
     * The radio code for "this build does not declare what the radio needs".
     *
     * Distinct from `MESH_PERMISSION_REQUIRED` on purpose: one is fixed by the
     * operator in Settings, the other only by the developer in the manifest.
     */
    const val NOT_IN_BUILD_ERROR: String = "MESH_NOT_IN_BUILD"

    /**
     * Every permission only the server network's radios need.
     *
     * Spelled as strings rather than `android.Manifest.permission.*` so this file
     * stays free of the platform jar and can be tested as plain Kotlin. The
     * Android adapter is the only place that maps these to the real constants,
     * and `MeshProfileTest` pins the list against typos.
     */
    val MESH_PERMISSIONS: Set<String> = linkedSetOf(
        "android.permission.BLUETOOTH",
        "android.permission.BLUETOOTH_ADMIN",
        "android.permission.BLUETOOTH_SCAN",
        "android.permission.BLUETOOTH_ADVERTISE",
        "android.permission.BLUETOOTH_CONNECT",
        "android.permission.NEARBY_WIFI_DEVICES",
        "android.permission.ACCESS_WIFI_STATE",
        "android.permission.CHANGE_WIFI_STATE",
        "android.permission.ACCESS_FINE_LOCATION",
        "android.permission.ACCESS_COARSE_LOCATION"
    )

    /** What the package's declarations add up to, as a headline. */
    enum class Mode {
        /** No mesh permission is declared: the radios cannot run here. */
        CORE,

        /** Every mesh permission is declared: the standalone app's profile. */
        MESH,

        /** Some but not all — a host that removed part of the radio surface. */
        PARTIAL,

        /**
         * The declarations could not be read. Not a profile: nothing is claimed,
         * and every radio answers as it would in a full build (D80).
         */
        UNKNOWN
    }

    /** Per radio: can it run at all, and if not, why? */
    enum class Presence {
        /** Declared and granted. */
        GRANTED,

        /** Declared, not granted: the operator can fix this in the dialog. */
        MISSING,

        /** Not declared: only the developer can fix this, by choosing a profile. */
        NOT_IN_BUILD
    }

    /**
     * The headline for a set of declarations.
     *
     * [declared] is nullable because reading it can fail; `UNKNOWN` then says
     * "not measured" rather than guessing `CORE` — a build that merely could not
     * be inspected must not be told it has no radios.
     */
    fun mode(declared: Set<String>?): Mode {
        if (declared == null) return Mode.UNKNOWN
        val present = MESH_PERMISSIONS.count { it in declared }
        return when (present) {
            0 -> Mode.CORE
            MESH_PERMISSIONS.size -> Mode.MESH
            else -> Mode.PARTIAL
        }
    }

    /**
     * The permissions [required] that the package never declares.
     *
     * Empty when the declarations could not be read: "I could not look" must not
     * be reported as "this build cannot do it", which would hide a working radio.
     */
    fun notInBuild(declared: Set<String>?, required: List<String>): List<String> =
        if (declared == null) emptyList() else required.filter { it !in declared }

    /**
     * The state of one radio, given the declarations and a grant predicate.
     *
     * `NOT_IN_BUILD` wins over `MISSING`: if any required permission is absent
     * from the manifest the radio cannot be made to work from the screen, so
     * asking for the rest would be noise.
     */
    fun presence(
        declared: Set<String>?,
        required: List<String>,
        granted: (String) -> Boolean
    ): Presence {
        if (required.isEmpty()) return Presence.GRANTED
        if (declared != null && required.any { it !in declared }) return Presence.NOT_IN_BUILD
        return if (required.all(granted)) Presence.GRANTED else Presence.MISSING
    }

    /** The wire name for the headline, for the Binder document. */
    fun wireName(mode: Mode): String = mode.name.lowercase()
}

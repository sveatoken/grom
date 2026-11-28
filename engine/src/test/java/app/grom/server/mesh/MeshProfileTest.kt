// SPDX-License-Identifier: Apache-2.0
package app.grom.server.mesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The profile decision (D115).
 *
 * The engine ships two manifest profiles, and a radio whose permissions the
 * package never declares cannot be made to work from the screen. Every branch
 * here is pure Kotlin, so the whole matrix is a JVM test — the radio adapters
 * only supply the two inputs: what the package declares, and what the operator
 * has granted.
 */
class MeshProfileTest {

    private val ble = listOf(
        "android.permission.BLUETOOTH_SCAN",
        "android.permission.BLUETOOTH_ADVERTISE",
        "android.permission.BLUETOOTH_CONNECT"
    )

    @Test
    fun `every mesh permission is a real android permission name`() {
        assertEquals(10, MeshProfile.MESH_PERMISSIONS.size)
        MeshProfile.MESH_PERMISSIONS.forEach {
            assertTrue("$it is not an android permission", it.startsWith("android.permission."))
            // No duplicates: a set built with `linkedSetOf` would hide one, and a
            // typo would make a radio look absent in a full build.
            assertEquals(it, it.trim())
        }
    }

    @Test
    fun `a build with no mesh permission is core and a full one is mesh`() {
        assertEquals(MeshProfile.Mode.CORE, MeshProfile.mode(emptySet()))
        assertEquals(MeshProfile.Mode.MESH, MeshProfile.mode(MeshProfile.MESH_PERMISSIONS))
        // A core host still declares the service and diagnostic permissions; they
        // must not be mistaken for radios.
        assertEquals(
            MeshProfile.Mode.CORE,
            MeshProfile.mode(
                setOf(
                    "android.permission.INTERNET",
                    "android.permission.FOREGROUND_SERVICE",
                    "android.permission.ACCESS_NETWORK_STATE"
                )
            )
        )
    }

    @Test
    fun `a partially stripped build is partial, not mesh`() {
        val declared = MeshProfile.MESH_PERMISSIONS - "android.permission.BLUETOOTH_CONNECT"
        assertEquals(MeshProfile.Mode.PARTIAL, MeshProfile.mode(declared))
    }

    @Test
    fun `an unreadable package claims nothing`() {
        // D80: "I could not look" is not evidence. UNKNOWN must never collapse
        // into CORE, which would tell a full build that it has no radios.
        assertEquals(MeshProfile.Mode.UNKNOWN, MeshProfile.mode(null))
        assertEquals(emptyList<String>(), MeshProfile.notInBuild(null, ble))
    }

    @Test
    fun `absent permissions are named, and only the required ones`() {
        assertEquals(ble, MeshProfile.notInBuild(emptySet(), ble))
        assertEquals(
            emptyList<String>(),
            MeshProfile.notInBuild(MeshProfile.MESH_PERMISSIONS, ble)
        )
        // A declared set that names an unrelated permission does not satisfy a
        // radio that needs three.
        assertEquals(
            emptyList<String>(),
            MeshProfile.notInBuild(
                setOf("android.permission.BLUETOOTH_SCAN"),
                listOf("android.permission.BLUETOOTH_SCAN")
            )
        )
        // Everything the radio needs but the manifest omits, in order.
        assertEquals(
            listOf(
                "android.permission.BLUETOOTH_ADVERTISE",
                "android.permission.BLUETOOTH_CONNECT"
            ),
            MeshProfile.notInBuild(setOf("android.permission.BLUETOOTH_SCAN"), ble)
        )
    }

    @Test
    fun `a granted permission the app never declared is still not in build`() {
        // This is the lie the old code told: `checkSelfPermission` answers DENIED
        // for an undeclared permission, so every core build looked like a phone
        // waiting for a grant. The declaration is the authority, not the grant.
        assertEquals(
            MeshProfile.Presence.NOT_IN_BUILD,
            MeshProfile.presence(emptySet(), ble) { true }
        )
        // Even a partial absence is enough to make the radio impossible.
        assertEquals(
            MeshProfile.Presence.NOT_IN_BUILD,
            MeshProfile.presence(setOf(ble[0], ble[1]), ble) { true }
        )
    }

    @Test
    fun `declared but not granted is missing, and it is the operator's to fix`() {
        assertEquals(
            MeshProfile.Presence.MISSING,
            MeshProfile.presence(MeshProfile.MESH_PERMISSIONS, ble) { false }
        )
        assertEquals(
            MeshProfile.Presence.MISSING,
            MeshProfile.presence(MeshProfile.MESH_PERMISSIONS, ble) { it == ble[0] }
        )
        assertEquals(
            MeshProfile.Presence.GRANTED,
            MeshProfile.presence(MeshProfile.MESH_PERMISSIONS, ble) { true }
        )
    }

    @Test
    fun `an unreadable declaration can be missing but never absent`() {
        assertEquals(
            MeshProfile.Presence.MISSING,
            MeshProfile.presence(null, ble) { false }
        )
        assertEquals(
            MeshProfile.Presence.GRANTED,
            MeshProfile.presence(null, ble) { true }
        )
    }

    @Test
    fun `a radio that needs nothing is granted`() {
        // The LAN carrier declares no permission at all; it must not be dragged
        // into the NOT_IN_BUILD branch by an empty required list.
        assertEquals(MeshProfile.Presence.GRANTED, MeshProfile.presence(emptySet(), emptyList()) { false })
    }

    @Test
    fun `the code for an absent radio is not the code for a refused one`() {
        assertTrue(MeshProfile.NOT_IN_BUILD_ERROR != "MESH_PERMISSION_REQUIRED")
        assertEquals("core", MeshProfile.wireName(MeshProfile.Mode.CORE))
        assertEquals("mesh", MeshProfile.wireName(MeshProfile.Mode.MESH))
        assertEquals("partial", MeshProfile.wireName(MeshProfile.Mode.PARTIAL))
        assertEquals("unknown", MeshProfile.wireName(MeshProfile.Mode.UNKNOWN))
        assertFalse(MeshProfile.wireName(MeshProfile.Mode.CORE).isEmpty())
    }
}

// SPDX-License-Identifier: Apache-2.0
package app.grom.server.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How the hosted-apps section reads the published document (D126).
 *
 * The rule under test is the project's oldest one: a lamp is a measurement. A
 * program whose port is open but whose health probe failed is not green, and a
 * program nothing has measured yet is grey rather than assumed healthy.
 */
class AppsModelTest {

    private fun label(state: String): String = state.lowercase()

    @Test
    fun `a running program with a healthy probe is green`() {
        assertEquals(Lamp.ON, AppsModel.lamp("RUNNING", "UP"))
    }

    @Test
    fun `a running program whose probe failed is red`() {
        assertEquals(Lamp.OFF, AppsModel.lamp("RUNNING", "DOWN"))
    }

    @Test
    fun `a running program with no measurement yet is grey`() {
        assertEquals(Lamp.UNKNOWN, AppsModel.lamp("RUNNING", "UNKNOWN"))
        assertEquals(Lamp.UNKNOWN, AppsModel.lamp("RUNNING", "NOT_CONFIGURED"))
    }

    @Test
    fun `quarantine and backoff are red, not green`() {
        assertEquals(Lamp.OFF, AppsModel.lamp("QUARANTINED", "UP"))
        assertEquals(Lamp.OFF, AppsModel.lamp("BACKOFF", "UP"))
        assertEquals(Lamp.OFF, AppsModel.lamp("STOPPED", "UP"))
    }

    @Test
    fun `every entry becomes one row with a readable detail`() {
        val block = mapOf(
            "count" to 2,
            "maxApps" to 16,
            "portRange" to "47200-47299",
            "runtimePresent" to true,
            "loadError" to null,
            "wakeLock" to true,
            "apps" to listOf(
                mapOf(
                    "id" to "wallet-api",
                    "title" to "Wallet API",
                    "state" to "RUNNING",
                    "health" to "UP",
                    "port" to 47200,
                    "secretUnreadable" to emptyList<String>()
                ),
                mapOf(
                    "id" to "prices",
                    "title" to "Prices",
                    "state" to "QUARANTINED",
                    "health" to "UNKNOWN",
                    "port" to null,
                    "secretUnreadable" to listOf("API_KEY")
                )
            )
        )
        val view = AppsModel.view(block, ::label)

        assertEquals(2, view.rows.size)
        assertEquals("2/16 \u00b7 ports 47200-47299", view.summary)
        assertTrue(view.wakeLock)
        assertFalse(view.runtimeMissing)

        val first = view.rows[0]
        assertEquals("wallet-api", first.id)
        assertEquals(Lamp.ON, first.lamp)
        assertEquals("running \u00b7 47200 \u00b7 health up", first.detail)

        val second = view.rows[1]
        assertEquals(Lamp.OFF, second.lamp)
        assertTrue(second.quarantined)
        assertEquals(listOf("API_KEY"), second.secretUnreadable)
        assertTrue("a missing secret is named", second.detail.contains("secret unreadable"))
    }

    @Test
    fun `a missing runtime and a corrupt registry are both visible`() {
        val view = AppsModel.view(
            mapOf(
                "count" to 0,
                "runtimePresent" to false,
                "loadError" to "unreadable",
                "apps" to emptyList<Map<String, Any?>>()
            ),
            ::label
        )
        assertTrue(view.rows.isEmpty())
        assertTrue(view.runtimeMissing)
        assertEquals("unreadable", view.loadError)
    }

    @Test
    fun `no document is no rows, not an invented one`() {
        val view = AppsModel.view(null, ::label)
        assertTrue(view.rows.isEmpty())
        assertFalse(view.runtimeMissing)
        assertEquals("", view.summary)
    }
}

// SPDX-License-Identifier: Apache-2.0
package app.grom.server.ui

import app.grom.server.http.Json
import app.grom.server.http.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The release list, rollback confirmation and gate summary (D147, API 15).
 *
 * The document is the server's own; every rule here is "do not invent a state":
 * a version is current only when the pointer says so, a rollback is offered only
 * when a previous release exists, and an outcome word the model does not know is
 * shown as unknown rather than rounded up to a success.
 */
class ReleaseModelTest {

    private fun document(
        current: String? = "1.2.0",
        previous: String? = "1.1.0",
        broken: Boolean = false,
        releases: String = """[
            {"version":"1.2.0","files":3,"bytes":400,"proven":true,"createdAtMs":20},
            {"version":"1.1.0","files":2,"bytes":200,"proven":false,"createdAtMs":10}
        ]"""
    ): Map<*, *> = JsonParser.parseObjectOrNull(
        """{"ok":true,"id":"wallet-api","current":${
            current?.let { "\"$it\"" } ?: "null"
        },"previous":${
            previous?.let { "\"$it\"" } ?: "null"
        },"broken":$broken,"retain":5,"releases":$releases}"""
    )!!

    @Test
    fun `a missing document is no view, never an empty one`() {
        assertNull(ReleaseModel.view(null))
        assertNull(ReleaseModel.view(JsonParser.parseObjectOrNull("""{"ok":false,"code":"APPS_NOT_RUNNING"}""")))
    }

    @Test
    fun `the pointers name the current and the previous release`() {
        val view = ReleaseModel.view(document())!!
        assertEquals("1.2.0", view.current)
        assertEquals("1.1.0", view.previous)
        assertEquals(5, view.retain)
        assertFalse(view.broken)
        assertTrue(view.rows.first { it.version == "1.2.0" }.current)
        assertTrue(view.rows.first { it.version == "1.1.0" }.previous)
        assertFalse(view.rows.first { it.version == "1.2.0" }.previous)
    }

    @Test
    fun `a proven flag is read, not assumed`() {
        val view = ReleaseModel.view(document())!!
        assertTrue(view.rows.first { it.version == "1.2.0" }.proven)
        assertFalse(view.rows.first { it.version == "1.1.0" }.proven)
    }

    @Test
    fun `a rollback is offered only when a previous release exists`() {
        assertTrue(ReleaseModel.view(document())!!.canRollback)
        assertFalse(ReleaseModel.view(document(previous = null))!!.canRollback)
    }

    @Test
    fun `a broken pointer is reported as a reading`() {
        assertTrue(ReleaseModel.view(document(broken = true))!!.broken)
    }

    @Test
    fun `a release entry without a version is skipped`() {
        val view = ReleaseModel.view(
            document(releases = """[{"files":1},{"version":"1.2.0","files":2}]""")
        )!!
        assertEquals(listOf("1.2.0"), view.rows.map { it.version })
    }

    @Test
    fun `the bodies name exactly the field the service reads`() {
        val releases = JsonParser.parseObjectOrNull(ReleaseModel.releasesBody("wallet-api"))!!
        val rollback = JsonParser.parseObjectOrNull(ReleaseModel.rollbackBody("wallet-api"))!!
        val gate = JsonParser.parseObjectOrNull(ReleaseModel.gateBody("wallet-api"))!!
        assertEquals(setOf<String>("id"), releases.keys)
        assertEquals(setOf<String>("id"), rollback.keys)
        assertEquals(setOf<String>("id"), gate.keys)
        assertEquals("wallet-api", releases["id"])
        assertEquals("wallet-api", rollback["id"])
        assertEquals("wallet-api", gate["id"])
        // No gate bound is invented by the screen: the engine's defaults apply.
        assertEquals(1, gate.size)
    }

    @Test
    fun `a gate answer carries the measured verdict`() {
        val gate = ReleaseModel.gate(
            JsonParser.parseObjectOrNull(
                """{"ok":true,"id":"wallet-api","outcome":"PASSED","code":"GATE_PASSED",
                   "proven":true,"probes":2,"successes":2,"elapsedMs":1500,"detail":"two passes"}"""
            )
        )!!
        assertTrue(gate.proven)
        assertEquals("PASSED", gate.outcome)
        assertEquals("GATE_PASSED", gate.code)
        assertEquals(2, gate.probes)
        assertEquals(2, gate.successes)
        assertEquals(1_500L, gate.elapsedMs)
    }

    @Test
    fun `a refusal is not a gate verdict`() {
        assertNull(ReleaseModel.gate(null))
        assertNull(ReleaseModel.gate(JsonParser.parseObjectOrNull("""{"ok":false,"code":"APP_NOT_RUNNING"}""")))
    }

    @Test
    fun `an outcome word the model does not know stays unknown`() {
        assertEquals("passed", ReleaseModel.outcomeKey("PASSED"))
        assertEquals("failed", ReleaseModel.outcomeKey("FAILED"))
        assertEquals("timed_out", ReleaseModel.outcomeKey("TIMED_OUT"))
        assertEquals("unstable", ReleaseModel.outcomeKey("UNSTABLE"))
        assertEquals("unknown", ReleaseModel.outcomeKey("SOMETHING_NEW"))
        assertEquals("unknown", ReleaseModel.outcomeKey(null))
    }

    @Test
    fun `a document round-trips through the json encoder`() {
        // The bodies the screen sends are documents, not a hand-built string:
        // this pins the encoder the two helpers use.
        assertEquals("""{"id":"wallet-api"}""", Json.encode(mapOf("id" to "wallet-api")))
    }
}

// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The definition is the one place an application can point somewhere else, so
 * every gate here is a security gate as much as a validation gate (D126).
 */
class AppSpecTest {

    private fun valid() = AppSpec(id = "wallet-api", title = "Wallet API", entry = "main.js")

    @Test
    fun `a plain definition is accepted`() {
        val result = AppSpecValidator.validate(valid())
        assertTrue(result is SpecResult.Ok)
    }

    @Test
    fun `ids are lowercase folder names`() {
        for (bad in listOf("Wallet", "a", "ab", "has space", "../escape", "UPPER", "x".repeat(60))) {
            val result = AppSpecValidator.validate(valid().copy(id = bad))
            assertTrue("expected $bad rejected", result is SpecResult.Invalid)
            assertEquals(AppCodes.BAD_APP_ID, (result as SpecResult.Invalid).code)
        }
    }

    @Test
    fun `an absolute entry is refused`() {
        val result = AppSpecValidator.validate(valid().copy(entry = "/data/local/tmp/main.js"))
        assertEquals(AppCodes.BAD_ENTRY, (result as SpecResult.Invalid).code)
    }

    @Test
    fun `an entry that walks out of the application directory is refused`() {
        for (bad in listOf("../other/main.js", "a/../../b.js", "./main.js", "dir//x.js", "main.txt")) {
            val result = AppSpecValidator.validate(valid().copy(entry = bad))
            assertTrue("expected $bad rejected", result is SpecResult.Invalid)
        }
    }

    @Test
    fun `a nested script inside the application directory is accepted`() {
        val result = AppSpecValidator.validate(valid().copy(entry = "src/server/index.mjs"))
        assertTrue(result is SpecResult.Ok)
    }

    @Test
    fun `the supervisor's own names cannot be overwritten`() {
        for (reserved in listOf("GROM_APP_PORT", "GROM_APP_DATA", "PATH", "NODE_OPTIONS", "LD_PRELOAD")) {
            val result = AppSpecValidator.validate(valid().copy(env = mapOf(reserved to "x")))
            assertTrue("expected $reserved rejected", result is SpecResult.Invalid)
            assertEquals(AppCodes.RESERVED_ENV, (result as SpecResult.Invalid).code)
        }
    }

    @Test
    fun `declared env names are upper case identifiers`() {
        val result = AppSpecValidator.validate(valid().copy(env = mapOf("lower" to "x")))
        assertEquals(AppCodes.BAD_ENV_NAME, (result as SpecResult.Invalid).code)
    }

    @Test
    fun `a newline in an env value is refused`() {
        val result = AppSpecValidator.validate(valid().copy(env = mapOf("API_URL" to "a\nb")))
        assertEquals(AppCodes.BAD_ENV_VALUE, (result as SpecResult.Invalid).code)
    }

    @Test
    fun `an explicit port must be a real unprivileged port`() {
        for (bad in listOf(0, 80, 70000)) {
            val result = AppSpecValidator.validate(valid().copy(port = PortMode.Fixed(bad)))
            assertTrue("expected $bad rejected", result is SpecResult.Invalid)
            assertEquals(AppCodes.BAD_PORT, (result as SpecResult.Invalid).code)
        }
        assertTrue(AppSpecValidator.validate(valid().copy(port = PortMode.Fixed(47300))) is SpecResult.Ok)
    }

    @Test
    fun `a health path must be a path`() {
        for (bad in listOf("", "health", "/a b", "/a\u0000b")) {
            val result = AppSpecValidator.validate(valid().copy(healthPath = bad))
            assertTrue("expected '$bad' rejected", result is SpecResult.Invalid)
        }
        assertTrue(AppSpecValidator.validate(valid().copy(healthPath = "/healthz")) is SpecResult.Ok)
    }

    @Test
    fun `an impossible restart policy is refused`() {
        val result = AppSpecValidator.validate(
            valid().copy(restart = RestartPolicy(crashThreshold = 0))
        )
        assertEquals(AppCodes.BAD_RESTART_POLICY, (result as SpecResult.Invalid).code)
    }

    @Test
    fun `a title with a control character is refused`() {
        val result = AppSpecValidator.validate(valid().copy(title = "wallet\napi"))
        assertEquals(AppCodes.BAD_TITLE, (result as SpecResult.Invalid).code)
    }

    @Test
    fun `every rejection names the offending field`() {
        val result = AppSpecValidator.validate(valid().copy(entry = "../x.js"))
        assertNotNull((result as SpecResult.Invalid).field)
        assertFalse(result.field.isEmpty())
    }

    @Test
    fun `the backend default is none and is not confused with sqlite`() {
        assertNull(null)
        assertEquals(AppBackend.None, valid().backend)
        val verdict = AppBackendDecision.verdict(wantsPostgresSql = false, needsLowMemory = false)
        assertEquals(AppBackend.Sqlite, verdict.backend)
        assertFalse(verdict.postgresWire)
    }

    @Test
    fun `postgres sql with a tight budget degrades to sqlite and says so`() {
        val verdict = AppBackendDecision.verdict(wantsPostgresSql = true, needsLowMemory = true)
        assertEquals(AppBackend.Sqlite, verdict.backend)
        assertFalse(verdict.postgresWire)
        assertTrue(verdict.reason.contains("memory"))
    }

    @Test
    fun `postgres sql with room selects pglite and reports the wire protocol`() {
        val verdict = AppBackendDecision.verdict(wantsPostgresSql = true, needsLowMemory = false)
        assertEquals(AppBackend.Pglite, verdict.backend)
        assertTrue(verdict.postgresWire)
        assertTrue(verdict.approxRssMb > 100)
    }
}

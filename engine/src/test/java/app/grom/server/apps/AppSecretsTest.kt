// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import app.grom.server.store.SecretBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Sealing a hosted program's secret environment (D128).
 *
 * The document on disk must never contain the credential, a value sealed by
 * another key must not come back as a plausible secret, and a program whose
 * secret cannot be opened must not be started with a missing value.
 */
class AppSecretsTest {

    private class ReversingBox : SecretBox {
        override fun seal(plaintext: String): String =
            "v1:" + plaintext.reversed() + ":end"

        override fun open(sealed: String): String? {
            if (!sealed.startsWith("v1:") || !sealed.endsWith(":end")) return null
            return sealed.removePrefix("v1:").removeSuffix(":end").reversed()
        }
    }

    private class BrokenBox : SecretBox {
        override fun seal(plaintext: String): String = "v1:bad"
        override fun open(sealed: String): String? = null
    }

    private fun tempFile(): File {
        val dir = Files.createTempDirectory("grom-secrets").toFile()
        return File(dir, "apps.json")
    }

    private fun spec(secret: String = "s3cr3t-value") = AppSpec(
        id = "wallet-api",
        title = "Wallet API",
        entry = "main.js",
        env = mapOf("RPC_URL" to "https://rpc.example", "API_KEY" to secret),
        secretEnv = setOf("API_KEY")
    )

    @Test
    fun `a declared secret is never written in the clear`() {
        val file = tempFile()
        val registry = AppRegistry(file, ReversingBox())
        assertTrue(registry.upsert(spec()) is SpecResult.Ok)

        val text = file.readText()
        assertFalse("the credential must not reach the file", text.contains("s3cr3t-value"))
        // The non-secret value is still readable: sealing is a declared choice,
        // not a blanket encryption that hides the whole configuration.
        assertTrue(text.contains("https://rpc.example"))
        assertTrue(text.contains("sealed"))
    }

    @Test
    fun `a sealed value comes back when the same box opens it`() {
        val file = tempFile()
        AppRegistry(file, ReversingBox()).upsert(spec())

        val reopened = AppRegistry(file, ReversingBox())
        val loaded = reopened.load().single()
        assertEquals("s3cr3t-value", loaded.env["API_KEY"])
        assertEquals(setOf("API_KEY"), loaded.secretEnv)
        assertTrue(reopened.unreadableSecrets("wallet-api").isEmpty())
    }

    @Test
    fun `a value sealed by another key is named, not silently dropped`() {
        val file = tempFile()
        AppRegistry(file, ReversingBox()).upsert(spec())

        val foreign = AppRegistry(file, BrokenBox())
        val loaded = foreign.load().single()
        // The definition still loads, so the operator can see the program and
        // re-enter the key — but the missing secret is a named fact.
        assertNull(loaded.env["API_KEY"])
        assertEquals(listOf("API_KEY"), foreign.unreadableSecrets("wallet-api"))
    }

    @Test
    fun `a definition cannot mark a name it did not set`() {
        val invalid = AppSpec(
            id = "wallet-api",
            title = "Wallet API",
            entry = "main.js",
            env = mapOf("RPC_URL" to "x"),
            secretEnv = setOf("API_KEY")
        )
        val result = AppSpecValidator.validate(invalid)
        assertTrue(result is SpecResult.Invalid)
        assertEquals(AppCodes.BAD_SECRET_NAME, (result as SpecResult.Invalid).code)
    }

    @Test
    fun `a secret cannot be written without a box`() {
        val file = tempFile()
        val registry = AppRegistry(file, null)
        val result = registry.upsert(spec())
        assertTrue(result is SpecResult.Invalid)
        assertEquals("APP_REGISTRY_WRITE_FAILED", (result as SpecResult.Invalid).code)
        assertFalse("nothing may be written in the clear", file.exists())
    }

    @Test
    fun `an ordinary definition still writes without a box`() {
        val file = tempFile()
        val registry = AppRegistry(file, null)
        val plain = AppSpec(id = "plain", title = "Plain", entry = "main.js")
        assertNotNull(registry.upsert(plain) as? SpecResult.Ok)
        assertEquals(1, AppRegistry(file, null).load().size)
    }
}

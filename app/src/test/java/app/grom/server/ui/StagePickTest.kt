// SPDX-License-Identifier: Apache-2.0
package app.grom.server.ui

import app.grom.server.apps.ReleaseStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The release-delivery rules (D145, API 14).
 *
 * The screen is not allowed to invent a version, to stage a path, or to send a
 * body whose field names the service does not read. Each of those is a property
 * of this object, asserted here, so the phone only has to render the answer.
 */
class StagePickTest {

    @Test
    fun `a version is the store's grammar and nothing else`() {
        assertEquals("1.2.3", StagePick.version("1.2.3"))
        assertEquals("1.2.3", StagePick.version("  1.2.3  "))
        assertEquals("1.2.3", StagePick.version("1.2.3 "))
        assertEquals("1.2.3-beta.1", StagePick.version("1.2.3-beta.1"))
        assertNull(StagePick.version(""))
        assertNull(StagePick.version("1.2"))
        assertNull(StagePick.version("v1.2.3"))
        assertNull(StagePick.version("../1.2.3"))
        assertNull(StagePick.version("1.2.3/../../x"))
        assertNull(StagePick.version("1.2.3.4"))
        assertNull(StagePick.version(null))
    }

    @Test
    fun `a version the screen accepts is a version the store accepts`() {
        // The point of reusing the grammar: the two cannot drift.
        for (text in listOf("1.2.3", "1.2.3-beta.1", "10.20.30-rc.2", "0.0.1")) {
            val version = StagePick.version(text)
            assertTrue("$text was refused by the screen", version != null)
            assertTrue("$text was refused by the store", ReleaseStore.isValidVersion(version!!))
        }
    }

    @Test
    fun `an archive name suggests its own version`() {
        assertEquals("1.2.3", StagePick.defaultVersion("wallet-1.2.3.zip"))
        assertEquals("1.2.3", StagePick.defaultVersion("wallet_1.2.3.zip"))
        assertEquals("1.2.3", StagePick.defaultVersion("1.2.3.zip"))
        assertEquals("1.2.3-beta.1", StagePick.defaultVersion("wallet-1.2.3-beta.1.zip"))
        assertEquals("1.2.3", StagePick.defaultVersion("WALLET-1.2.3.ZIP"))
        assertEquals("1.2.3", StagePick.defaultVersion("wallet-1.2.3"))
    }

    @Test
    fun `a name without a version suggests nothing`() {
        assertEquals("", StagePick.defaultVersion("wallet.zip"))
        assertEquals("", StagePick.defaultVersion("wallet-1.2.zip"))
        assertEquals("", StagePick.defaultVersion("wallet-1.2.3.4.zip"))
        assertEquals("", StagePick.defaultVersion("archive.tar.gz"))
        assertEquals("", StagePick.defaultVersion(""))
        assertEquals("", StagePick.defaultVersion(null))
    }

    @Test
    fun `a suggestion is always a version the deploy will accept`() {
        for (name in listOf("a-1.2.3.zip", "b-9.9.9-rc.1.zip", "3.0.0.zip")) {
            val suggestion = StagePick.defaultVersion(name)
            assertTrue("$name suggested a non-version '$suggestion'", ReleaseStore.isValidVersion(suggestion))
            assertFalse("$name suggested its own extension", suggestion.endsWith(".zip"))
        }
    }

    @Test
    fun `only a content document may be staged`() {
        assertTrue(StagePick.acceptsUri("content://com.android.providers.downloads.documents/document/1"))
        assertTrue(StagePick.acceptsUri("content://x/y"))
        assertFalse("a bare path is not a picker result", StagePick.acceptsUri("/sdcard/wallet.zip"))
        assertFalse("a file URI is not a picker result", StagePick.acceptsUri("file:///sdcard/wallet.zip"))
        assertFalse(StagePick.acceptsUri("content://"))
        assertFalse(StagePick.acceptsUri(""))
        assertFalse(StagePick.acceptsUri(null))
    }

    @Test
    fun `the display name is one printable line`() {
        assertEquals("wallet.zip", StagePick.displayName("wallet.zip"))
        assertEquals("a?b.zip", StagePick.displayName("a\nb.zip"))
        assertEquals("archive", StagePick.displayName(null))
        assertEquals("archive", StagePick.displayName(""))
    }

    @Test
    fun `the stage body names exactly the fields the service reads`() {
        val body = StagePick.stageBody(
            "wallet-api",
            "1.2.3",
            "content://provider/document/7",
            "wallet-1.2.3.zip"
        )
        assertTrue(body.contains("\"id\":\"wallet-api\""))
        assertTrue(body.contains("\"version\":\"1.2.3\""))
        assertTrue(body.contains("\"uri\":\"content://provider/document/7\""))
        assertTrue(body.contains("\"name\":\"wallet-1.2.3.zip\""))
        // The name is a log word only; it must never be sent as a path field.
        assertFalse(body.contains("\"zip\""))
        assertFalse(body.contains("\"path\""))
    }

    @Test
    fun `a name with a quote cannot break the body`() {
        val body = StagePick.stageBody("a", "1.2.3", "content://x/y", "ev\"il.zip")
        // The encoder escapes it, so the body still parses as the same four fields.
        val decoded = app.grom.server.http.JsonParser.parseObjectOrNull(body)
        assertEquals("ev\"il.zip", decoded?.get("name"))
        assertEquals("1.2.3", decoded?.get("version"))
    }

    @Test
    fun `the deploy body carries only the program and the version`() {
        val body = StagePick.deployBody("wallet-api", "1.2.3")
        val decoded = app.grom.server.http.JsonParser.parseObjectOrNull(body)
        assertEquals("wallet-api", decoded?.get("id"))
        assertEquals("1.2.3", decoded?.get("version"))
        assertEquals(2, decoded?.size)
    }

    // -------------------------------------------------- https source (T-13)

    @Test
    fun `only an https address with a host is sent`() {
        assertTrue(StagePick.acceptsUrl("https://example.test/wallet-1.2.3.zip"))
        assertTrue(StagePick.acceptsUrl("HTTPS://example.test/wallet.zip"))
        // A LAN or loopback HTTPS server has no dot in its name; the engine
        // accepts it, so the screen must not refuse it for looking unusual.
        assertTrue(StagePick.acceptsUrl("https://localhost/wallet.zip"))
        assertTrue(StagePick.acceptsUrl("https://192.168.1.5:8443/wallet.zip"))
        assertFalse("plain http is not sent", StagePick.acceptsUrl("http://example.test/wallet.zip"))
        assertFalse("a bare host is not a url", StagePick.acceptsUrl("example.test/wallet.zip"))
        assertFalse(StagePick.acceptsUrl("file:///sdcard/wallet.zip"))
        assertFalse("a credential in the authority is refused", StagePick.acceptsUrl("https://user:pass@example.test/wallet.zip"))
        assertFalse(StagePick.acceptsUrl("https://"))
        assertFalse(StagePick.acceptsUrl(""))
        assertFalse(StagePick.acceptsUrl(null))
    }

    @Test
    fun `a url host is shown and the query is not`() {
        assertEquals("example.test", StagePick.urlHost("https://example.test/wallet.zip?token=s3cret"))
        assertEquals("example.test", StagePick.urlHost("https://user@example.test:443/wallet.zip"))
        assertEquals("", StagePick.urlHost("http://example.test/wallet.zip"))
        assertEquals("", StagePick.urlHost(null))
        assertFalse(
            "a signed query must not reach the dialog",
            StagePick.urlHost("https://example.test/wallet.zip?token=s3cret").contains("s3cret")
        )
    }

    @Test
    fun `the url stage body names exactly the fields the service reads`() {
        val body = StagePick.stageUrlBody(
            "wallet-api",
            "1.2.3",
            "  https://example.test/wallet-1.2.3.zip  "
        )
        val decoded = app.grom.server.http.JsonParser.parseObjectOrNull(body)
        assertEquals("wallet-api", decoded?.get("id"))
        assertEquals("1.2.3", decoded?.get("version"))
        assertEquals("https://example.test/wallet-1.2.3.zip", decoded?.get("url"))
        assertEquals(3, decoded?.size)
    }
}

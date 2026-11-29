// SPDX-License-Identifier: Apache-2.0
package app.grom.server.embed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The notification wording decision (D116).
 *
 * Every branch here is the branch the service takes, because the service asks
 * this object and draws the answer. The cases that matter are the ones an
 * operator would notice: a host that changed one field and not the others, a
 * pasted string with a newline, a title longer than the collapsed layout, and a
 * notification that must never end up nameless.
 */
class EmbedNotificationTest {

    private val defaults = EmbedNotification.Defaults(
        channelTitle = "Grom server",
        title = "Grom is running",
        text = "Local server"
    )

    private fun resolve(
        channelTitle: String? = null,
        title: String? = null,
        text: String? = null,
        controls: Boolean? = null
    ): EmbedNotification.Settings = EmbedNotification.resolve(
        EmbedNotification.HostValues(channelTitle, title, text, controls),
        defaults
    )

    // --------------------------------------------------------------- defaults

    @Test
    fun `a host that says nothing gets the engine wording`() {
        val settings = resolve()
        assertEquals("Grom server", settings.channelTitle)
        assertEquals("Grom is running", settings.title)
        assertEquals("Local server", settings.text)
        assertFalse("controls must stay off unless the host asks", settings.controls)
    }

    @Test
    fun `a host that names every field replaces all three`() {
        val settings = resolve("Wallet", "Wallet server", "Running beside your vault")
        assertEquals("Wallet", settings.channelTitle)
        assertEquals("Wallet server", settings.title)
        assertEquals("Running beside your vault", settings.text)
    }

    @Test
    fun `an empty field means the default, never an empty title`() {
        val settings = resolve(channelTitle = "", title = "", text = "")
        assertEquals("Grom server", settings.channelTitle)
        assertEquals("Grom is running", settings.title)
        assertEquals("Local server", settings.text)
    }

    @Test
    fun `whitespace alone is the same as empty`() {
        val settings = resolve(title = "   \t \n ")
        assertEquals("Grom is running", settings.title)
    }

    @Test
    fun `blank engine defaults still produce a drawable notification`() {
        val settings = EmbedNotification.resolve(
            EmbedNotification.HostValues(),
            EmbedNotification.Defaults("", "  ", "")
        )
        assertTrue(settings.channelTitle.isNotBlank())
        assertTrue(settings.title.isNotBlank())
        assertTrue(settings.text.isNotBlank())
    }

    // ------------------------------------------------------------ sanitising

    @Test
    fun `a pasted newline does not become a second line`() {
        val settings = resolve(title = "Wallet\nserver", text = "line one\r\nline two")
        assertEquals("Wallet server", settings.title)
        assertEquals("line one line two", settings.text)
        assertFalse(settings.title.contains('\n'))
        assertFalse(settings.text.contains('\r'))
    }

    @Test
    fun `control characters and unicode separators are collapsed`() {
        val settings = resolve(text = "a\u0000b\u0007c\u2028d\u2029e")
        assertEquals("a b c d e", settings.text)
    }

    @Test
    fun `runs of whitespace collapse to one space`() {
        assertEquals("a b", EmbedNotification.clean("a \t\t  \n b", 40))
    }

    @Test
    fun `the title and the text are capped`() {
        val longTitle = "t".repeat(200)
        val longText = "x".repeat(400)
        val settings = resolve(channelTitle = "c".repeat(200), title = longTitle, text = longText)
        assertEquals(EmbedNotification.MAX_CHANNEL_CHARS, settings.channelTitle.length)
        assertEquals(EmbedNotification.MAX_TITLE_CHARS, settings.title.length)
        assertEquals(EmbedNotification.MAX_TEXT_CHARS, settings.text.length)
    }

    @Test
    fun `a surrogate pair next to the limit is never split`() {
        // Each emoji is two UTF-16 units; capping by units would leave a lone
        // high surrogate, which renders as a replacement character.
        val emoji = "\uD83D\uDD10" // 🔐
        val settings = resolve(title = emoji.repeat(50))
        assertFalse(
            "a truncated emoji left a lone surrogate",
            settings.title.isNotEmpty() && Character.isHighSurrogate(settings.title.last())
        )
        assertFalse(Character.isLowSurrogate(settings.title.first()))
    }

    @Test
    fun `clean returns null for nothing usable`() {
        assertNull(EmbedNotification.clean(null, 10))
        assertNull(EmbedNotification.clean("", 10))
        assertNull(EmbedNotification.clean("   ", 10))
        assertNull(EmbedNotification.clean("abc", 0))
    }

    @Test
    fun `clean trims the ends`() {
        assertEquals("title", EmbedNotification.clean("   title   ", 20))
    }

    // -------------------------------------------------------------- controls

    @Test
    fun `the host can turn the control buttons on`() {
        assertTrue(resolve(controls = true).controls)
    }

    @Test
    fun `controls stay off when the host does not ask`() {
        assertFalse(resolve(controls = null).controls)
    }

    // ---------------------------------------------------------- field layering

    @Test
    fun `a later request keeps the fields it does not name`() {
        val stored = EmbedNotification.HostValues(channelTitle = "Wallet", title = "Wallet server", controls = true)
        val merged = EmbedNotification.HostValues(text = "Running").over(stored)
        assertEquals("Wallet", merged.channelTitle)
        assertEquals("Wallet server", merged.title)
        assertEquals("Running", merged.text)
        assertEquals(true, merged.controls)
    }

    @Test
    fun `a later request replaces the field it names`() {
        val stored = EmbedNotification.HostValues(title = "Old")
        assertEquals("New", EmbedNotification.HostValues(title = "New").over(stored).title)
    }

    @Test
    fun `an empty request changes nothing`() {
        assertFalse(EmbedNotification.HostValues().hasAny())
        val stored = EmbedNotification.HostValues(title = "Wallet")
        assertEquals(stored, EmbedNotification.HostValues().over(stored))
    }

    // ---------------------------------------------------------------- stability

    @Test
    fun `resolving twice changes nothing`() {
        val once = resolve("Wallet", "Wallet server", "Running", controls = true)
        val twice = EmbedNotification.resolve(once.toHostValues(), defaults)
        assertEquals(once, twice)
    }

    @Test
    fun `settings round-trip through the stored form`() {
        val settings = resolve(title = "Wallet server", controls = true)
        val again = EmbedNotification.resolve(settings.toHostValues(), defaults)
        assertEquals(settings, again)
    }
}

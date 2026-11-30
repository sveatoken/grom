// SPDX-License-Identifier: Apache-2.0
package app.grom.server.ui

import app.grom.server.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The menu legend (D131).
 *
 * The value of this screen is entirely in one property: **it covers the menu**.
 * A legend missing a row is worse than no legend, because it reads as complete.
 * So the first assertion here is set equality with [MenuModel] — not "it has
 * fifteen entries", which would pass again the day the menu gains a sixteenth.
 *
 * The rest keeps the text honest and readable: static (it may explain, never
 * claim something is currently running), no address or amount, one distinct
 * paragraph per field, and no entry that is a copy of another.
 */
class GuideModelTest {

    @Test
    fun `the legend explains exactly the rows the menu shows`() {
        // Both roles, because peripheral26 shows a smaller menu and the legend
        // must shrink with it rather than promise sections that build lacks.
        for (serverRole in listOf(true, false)) {
            assertEquals(
                "guide and menu disagree for serverRole=$serverRole",
                MenuModel.entries(serverRole).map { it.key },
                GuideModel.entries(serverRole).map { it.key }
            )
        }
    }

    @Test
    fun `every explanation keeps the menu's own heading`() {
        // The heading is reused from the menu entry, so a renamed section
        // cannot leave a stale title here.
        val menu = MenuModel.entries(serverRole = true).associateBy { it.key }
        for (entry in GuideModel.entries(serverRole = true)) {
            assertEquals(
                "heading drifted for ${entry.key}",
                menu.getValue(entry.key).titleRes,
                entry.headingRes
            )
        }
    }

    @Test
    fun `the legend covers every section the server offers`() {
        // Guards the opposite failure: a key that is dropped from both lists at
        // once would satisfy set equality above while quietly losing a row.
        val keys = GuideModel.entries(serverRole = true).map { it.key }.toSet()
        listOf(
            MenuModel.KEY_SSH, MenuModel.KEY_FLEET, MenuModel.KEY_MESH,
            MenuModel.KEY_NOSTR, MenuModel.KEY_AI, MenuModel.KEY_PROJECTS,
            MenuModel.KEY_APPS, MenuModel.KEY_ALERTS, MenuModel.KEY_ACCESS,
            MenuModel.KEY_RUNTIME, MenuModel.KEY_DOCTOR, MenuModel.KEY_UPDATE,
            MenuModel.KEY_INVITE, MenuModel.KEY_HELP, MenuModel.KEY_GUIDE
        ).forEach { key ->
            assertTrue("no explanation for '$key'", keys.contains(key))
        }
    }

    @Test
    fun `the legend explains itself last`() {
        // It is a row in the same menu, so leaving it out would be a gap of
        // exactly the kind this screen closes.
        assertEquals(
            MenuModel.KEY_GUIDE,
            GuideModel.entries(serverRole = true).last().key
        )
    }

    @Test
    fun `a role without a server gets a shorter legend, never a longer one`() {
        val full = GuideModel.entries(serverRole = true)
        val small = GuideModel.entries(serverRole = false)
        assertEquals(4, small.size)
        assertEquals(full.takeLast(4), small)
    }

    @Test
    fun `no field is empty, reused or a copy of another entry`() {
        val all = GuideModel.entries(serverRole = true)
        val ids = all.flatMap { listOf(it.headingRes, it.whatRes, it.whenRes, it.gainRes) }
        assertEquals("a resource is referenced twice", ids.size, ids.toSet().size)
        assertTrue(ids.none { it == 0 })

        // Three paragraphs per entry and every one of them distinct: a
        // copy-paste that left the same sentence in two cards is a real defect
        // on a screen whose only job is to tell rows apart.
        val paragraphs = all.flatMap { listOf(it.whatRes, it.whenRes, it.gainRes) }
        assertEquals(paragraphs.size, paragraphs.toSet().size)
    }

    @Test
    fun `the part labels and the footnote are their own resources`() {
        val labels = listOf(
            GuideModel.whatLabelRes(),
            GuideModel.whenLabelRes(),
            GuideModel.gainLabelRes(),
            GuideModel.footnoteRes()
        )
        assertTrue(labels.none { it == 0 })
        assertEquals(4, labels.toSet().size)
        val entryRes = GuideModel.entries(serverRole = true)
            .flatMap { listOf(it.whatRes, it.whenRes, it.gainRes) }
        assertTrue("a label must not double as an explanation", labels.none { entryRes.contains(it) })
        assertNotEquals(GuideModel.footnoteRes(), GuideModel.entries(serverRole = true).last().gainRes)
    }

    @Test
    fun `every guide string exists in strings xml`() {
        val xml = stringsXml()
        assumeTrue("strings.xml not reachable from this working dir", xml != null)
        val defined = Regex("""<string name="([A-Za-z0-9_]+)"""")
            .findAll(xml!!)
            .map { it.groupValues[1] }
            .toSet()
        val referenced = guideReferences(xml)
        assertTrue("no guide references found at all", referenced.isNotEmpty())
        for (name in referenced) {
            assertTrue("missing string: $name", defined.contains(name))
        }
    }

    @Test
    fun `no guide text is left behind unused`() {
        // The reverse direction of the test above: a `guide_` string in the XML
        // that GuideModel never references is text an operator will never read,
        // and it survives a rewrite of the screen unnoticed.
        val xml = stringsXml()
        assumeTrue("strings.xml not reachable from this working dir", xml != null)
        val definedGuide = Regex("""<string name="(guide_[A-Za-z0-9_]+)"""")
            .findAll(xml!!)
            .map { it.groupValues[1] }
            .toSet()
        assertEquals(definedGuide, guideReferences(xml))
    }

    @Test
    fun `every explanation is a readable length`() {
        val xml = stringsXml()
        assumeTrue("strings.xml not reachable from this working dir", xml != null)
        val bodies = Regex("""<string name="(guide_[A-Za-z0-9_]+)">(.*?)</string>""")
            .findAll(xml!!)
            // `guide_label_*` are the three tiny part labels, not paragraphs.
            .filter { !it.groupValues[1].startsWith("guide_label_") }
            .filter { !it.groupValues[1].startsWith("guide_footnote") }
            .filter { it.groupValues[1].endsWith("_what") || it.groupValues[1].endsWith("_when") || it.groupValues[1].endsWith("_get") }
            .toList()
        assertEquals("one paragraph per part per entry", 45, bodies.size)
        for (body in bodies) {
            val value = body.groupValues[2].replace("\\u2014", "\u2014").replace("\\u2019", "\u2019")
            assertTrue("empty: ${body.groupValues[1]}", value.trim().length >= 20)
            // Long enough to explain, short enough to read in a dialog without
            // scrolling three screens for one row.
            assertTrue("too long: ${body.groupValues[1]}", value.length <= 320)
        }
    }

    @Test
    fun `the legend promises nothing it cannot keep`() {
        val xml = stringsXml()
        assumeTrue("strings.xml not reachable from this working dir", xml != null)
        val text = Regex("""<string name="(guide_[A-Za-z0-9_]+)">(.*?)</string>""")
            .findAll(xml!!)
            .joinToString(" ") { it.groupValues[2] }
            .lowercase()
        assertTrue(text.isNotEmpty())
        // Same rule the help text follows: no address, no amount, no uptime.
        listOf("http://", "https://", "www.", "\u20ac", "$", "usd", "eur", "balance", "payout")
            .forEach { marker ->
                assertFalse("guide text must not contain '$marker'", text.contains(marker))
            }
        assertFalse("guide must not promise uptime", text.contains("always online"))
        assertFalse("guide must not promise uptime", text.contains("guaranteed"))
    }

    /**
     * The `guide_` names the model actually points at. Read from the source so
     * the check cannot be satisfied by editing a list in the test itself.
     */
    private fun guideReferences(xml: String): Set<String> {
        val source = listOf(
            File("src/main/java/app/grom/server/ui/GuideModel.kt"),
            File("app/src/main/java/app/grom/server/ui/GuideModel.kt")
        ).firstOrNull { it.isFile }?.readText() ?: return emptySet()
        return Regex("""R\.string\.(guide_[A-Za-z0-9_]+)""")
            .findAll(source)
            .map { it.groupValues[1] }
            .toSet()
    }

    private fun stringsXml(): String? {
        val candidates = listOf(
            File("src/main/res/values/strings.xml"),
            File("app/src/main/res/values/strings.xml")
        )
        return candidates.firstOrNull { it.isFile }?.readText()
    }
}

// SPDX-License-Identifier: Apache-2.0
package app.grom.server.ui

import app.grom.server.cluster.PeerScope
import app.grom.server.superserver.BearerKeyConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * App API key management (D143): a label the operator chooses, grants the
 * operator ticks, and a revocation that takes exactly one key away.
 *
 * The point of these tests is that the *limits* are properties, not promises:
 * the grantable list cannot include a scope a paired device may not hold, a key
 * cannot be issued with no grants (nothing would ever accept it), and revoking
 * one key cannot quietly take the others with it.
 */
class BearerKeyModelTest {

    private fun key(
        id: String,
        label: String = "app",
        scopes: List<String> = PeerScope.wireNames(PeerScope.PEER_GRANTABLE)
    ): BearerKeyConfig = BearerKeyConfig(
        keyId = id,
        label = label,
        // A fixed digest is enough here: nothing in this file compares secrets.
        secretSha256 = "a".repeat(BearerKeyConfig.DIGEST_LENGTH),
        scopes = scopes
    )

    @Test
    fun `the grantable permissions are exactly what a paired device may hold`() {
        val offered = BearerKeyModel.options().map { it.scope }
        // Written out here, not read from the model, so both the membership and
        // the order are pinned: a scope added to the peer set, or one reordered,
        // is a change the operator will see in the dialog.
        assertEquals(
            listOf(
                "status.read", "config.read", "services.read", "services.call",
                "ai.read", "ai.chat", "apps.read", "apps.call"
            ),
            offered.map { it.wireName }
        )
        assertEquals(PeerScope.PEER_GRANTABLE, offered.toSet())
        assertTrue(offered.none { it == PeerScope.APPS_CONTROL })
    }

    @Test
    fun `every grantable permission has its own human label`() {
        val labels = BearerKeyModel.options().mapNotNull { it.labelRes }
        assertEquals("a grantable permission has no label", BearerKeyModel.options().size, labels.size)
        assertEquals("two permissions share a label", labels.size, labels.toSet().size)
        assertTrue(labels.none { it == 0 })
    }

    @Test
    fun `a blank label becomes the default and a real one is trimmed`() {
        assertEquals(BearerKeyModel.DEFAULT_LABEL, BearerKeyModel.label(null))
        assertEquals(BearerKeyModel.DEFAULT_LABEL, BearerKeyModel.label("   "))
        assertEquals("home tablet", BearerKeyModel.label("  home tablet  "))
    }

    @Test
    fun `a label longer than the record allows is refused, never truncated`() {
        assertEquals(
            "x".repeat(BearerKeyConfig.MAX_LABEL),
            BearerKeyModel.label("x".repeat(BearerKeyConfig.MAX_LABEL))
        )
        assertNull(BearerKeyModel.label("x".repeat(BearerKeyConfig.MAX_LABEL + 1)))
        // Whitespace is trimmed before the bound is checked, so a padded name
        // that fits is accepted.
        assertTrue(
            BearerKeyModel.label("  " + "x".repeat(BearerKeyConfig.MAX_LABEL) + "  ") != null
        )
    }

    @Test
    fun `a key cannot be issued with no permissions`() {
        // An empty key reaches nothing but the health check, and the screen
        // offers no way to add a grant afterwards.
        assertNull(BearerKeyModel.scopes(emptyList()))
    }

    @Test
    fun `a permission outside the grantable set is refused, not dropped`() {
        assertNull(BearerKeyModel.scopes(listOf(PeerScope.APPS_CONTROL.wireName)))
        assertNull(
            BearerKeyModel.scopes(
                listOf(PeerScope.STATUS_READ.wireName, PeerScope.APPS_CONTROL.wireName)
            )
        )
        // An unknown name is a stale or edited value, and guessing would grant
        // something the operator never saw.
        assertNull(BearerKeyModel.scopes(listOf("everything")))
    }

    @Test
    fun `the chosen permissions are the ones the record carries`() {
        val scopes = BearerKeyModel.scopes(
            listOf(PeerScope.AI_CHAT.wireName, PeerScope.STATUS_READ.wireName)
        )
        assertEquals(setOf(PeerScope.AI_CHAT, PeerScope.STATUS_READ), scopes)
        val (record, _) = BearerKeyConfig.issue("tablet", scopes!!)
        assertEquals("tablet", record.label)
        assertEquals(
            listOf(PeerScope.AI_CHAT.wireName, PeerScope.STATUS_READ.wireName).sorted(),
            record.scopes
        )
        assertEquals(setOf(PeerScope.AI_CHAT, PeerScope.STATUS_READ), record.decodedScopes())
    }

    @Test
    fun `duplicate ticks are one grant`() {
        val scopes = BearerKeyModel.scopes(
            listOf(PeerScope.STATUS_READ.wireName, PeerScope.STATUS_READ.wireName)
        )
        assertEquals(setOf(PeerScope.STATUS_READ), scopes)
    }

    @Test
    fun `a row names the key by its label, its id and its scopes`() {
        val rows = BearerKeyModel.rows(
            listOf(
                key("bk_1", "phone", listOf(PeerScope.STATUS_READ.wireName)),
                key("bk_2", "tablet", listOf(PeerScope.AI_CHAT.wireName, PeerScope.STATUS_READ.wireName))
            )
        )
        assertEquals(2, rows.size)
        assertEquals("phone \u00b7 bk_1", rows[0].title)
        // Sorted, so a hand-edited file cannot reorder the line between opens.
        assertEquals("status.read", rows[0].scopes)
        assertEquals("ai.chat, status.read", rows[1].scopes)
        assertTrue(rows.all { it.scopesReadable && it.enabled })
    }

    @Test
    fun `an unlabelled key is identified by its id alone`() {
        assertEquals("bk_9", BearerKeyModel.rows(listOf(key("bk_9", ""))).single().title)
    }

    @Test
    fun `a key with an unreadable scope list says so instead of showing none`() {
        val row = BearerKeyModel.rows(listOf(key("bk_3", "app", listOf("not-a-scope")))).single()
        assertFalse(row.scopesReadable)
        assertEquals("", row.scopes)
        // "empty" would read as a deliberate grant of nothing; this is not that.
        assertFalse(row.scopesEmpty)
    }

    @Test
    fun `a key that stores no scopes is readable and empty`() {
        val row = BearerKeyModel.rows(listOf(key("bk_4", "app", emptyList()))).single()
        assertTrue(row.scopesReadable)
        assertTrue(row.scopesEmpty)
    }

    @Test
    fun `revoking one key leaves the others untouched`() {
        val first = key("bk_a", "first")
        val second = key("bk_b", "second")
        val third = key("bk_c", "third")
        val remaining = BearerKeyModel.revoke(listOf(first, second, third), "bk_b")
        assertEquals(listOf("bk_a", "bk_c"), remaining?.map { it.keyId })
        // Not a "remove all": the survivors are the same records, not new ones.
        assertSame(first, remaining?.get(0))
        assertSame(third, remaining?.get(1))
    }

    @Test
    fun `revoking a key that is not there reports nothing removed`() {
        val keys = listOf(key("bk_a"))
        assertNull(BearerKeyModel.revoke(keys, "bk_missing"))
        assertNull(BearerKeyModel.revoke(keys, ""))
        assertNull(BearerKeyModel.revoke(emptyList(), "bk_a"))
    }

    @Test
    fun `a key revoked twice is refused the second time`() {
        val once = BearerKeyModel.revoke(listOf(key("bk_a"), key("bk_b")), "bk_a")
        assertEquals(listOf("bk_b"), once?.map { it.keyId })
        assertNull(BearerKeyModel.revoke(once!!, "bk_a"))
    }
}

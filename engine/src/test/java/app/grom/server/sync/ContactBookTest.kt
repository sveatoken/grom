// SPDX-License-Identifier: Apache-2.0
package app.grom.server.sync

import app.grom.server.superserver.auth.Ed25519
import app.grom.server.wan.RendezvousRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The contact list as a key-exchange surface (D119).
 *
 * The rule that matters: a node id can never change its public key in place, and
 * a public projection can never carry private material.
 */
class ContactBookTest {

    private val now = 1_700_000_000_000L

    private fun contact(seedByte: Int = 1, label: String = "Alice", note: String? = null): Contact {
        val seed = ByteArray(32) { (it + seedByte).toByte() }
        val publicKey = Ed25519.derivePublicKey(seed)
        return Contact(
            nodeId = Ed25519.keyId(publicKey),
            publicKey = RendezvousRecord.hex(publicKey),
            label = label,
            addedAtMs = now,
            note = note
        )
    }

    @Test
    fun `a well formed contact is added and found`() {
        val book = ContactBook()
        val alice = contact()
        assertEquals(ContactResult.ADDED, book.add(alice))
        assertEquals(alice.nodeId, book.lookup(alice.nodeId)?.nodeId)
        assertEquals(1, book.size())
    }

    @Test
    fun `a node id that is not the key hash is refused`() {
        val book = ContactBook()
        val forged = contact().copy(nodeId = "0123456789abcdef")
        assertEquals(ContactResult.INVALID, book.add(forged))
        assertEquals(0, book.size())
    }

    @Test
    fun `a changed key under the same node id is a conflict, never a replacement`() {
        val book = ContactBook()
        val alice = contact()
        book.add(alice)
        // Same id, a different key: the fingerprint the operator verified no
        // longer describes this contact, so the book must refuse.
        val otherKey = RendezvousRecord.hex(Ed25519.derivePublicKey(ByteArray(32) { 99 }))
        val swapped = alice.copy(publicKey = otherKey)
        assertEquals(ContactResult.KEY_CONFLICT, book.add(swapped))
        assertEquals(alice.publicKey, book.lookup(alice.nodeId)?.publicKey)
    }

    @Test
    fun `an update keeps a verified contact verified`() {
        val book = ContactBook()
        val alice = contact()
        book.add(alice)
        assertTrue(book.verify(alice.nodeId, now + 5))
        val renamed = contact(label = "Alice (work)")
        assertEquals(ContactResult.UPDATED, book.add(renamed))
        assertTrue(book.lookup(alice.nodeId)!!.isVerified())
        assertEquals("Alice (work)", book.lookup(alice.nodeId)!!.label)
        assertEquals(now, book.lookup(alice.nodeId)!!.addedAtMs)
    }

    @Test
    fun `only a verified contact is in the trusted projection`() {
        val book = ContactBook()
        val alice = contact()
        val bob = contact(seedByte = 7, label = "Bob")
        book.add(alice)
        book.add(bob)
        assertTrue(book.verified().isEmpty())
        book.verify(alice.nodeId, now)
        assertEquals(listOf(alice.nodeId), book.verified().map { it.nodeId })
        assertFalse(book.verify("missing", now))
    }

    @Test
    fun `a full book refuses a new contact`() {
        val book = ContactBook(maxContacts = 1)
        book.add(contact())
        assertEquals(ContactResult.FULL, book.add(contact(seedByte = 7)))
        assertEquals(1, book.size())
    }

    @Test
    fun `the projection carries no private or secret field`() {
        val json = contact(note = "met at the conference").toJson()
        assertFalse(json.keys.any { it.contains("seed", ignoreCase = true) })
        assertFalse(json.keys.any { it.contains("private", ignoreCase = true) })
        assertTrue(json.containsKey("fingerprint"))
        assertEquals(
            app.grom.server.cluster.NodeIdentity.formatFingerprint(contact().nodeId),
            json["fingerprint"]
        )
    }

    @Test
    fun `labels and notes are cleaned and capped`() {
        val messy = contact(label = "  Al\u0000ice  ").copy(note = "  note\u0007  ")
        val book = ContactBook()
        assertEquals(ContactResult.ADDED, book.add(messy))
        assertEquals("Alice", book.lookup(messy.nodeId)!!.label)
        assertEquals("note", book.lookup(messy.nodeId)!!.note)
        assertNull(Contact.cleanNote("   "))
    }

    @Test
    fun `removal drops the contact`() {
        val book = ContactBook()
        val alice = contact()
        book.add(alice)
        assertTrue(book.remove(alice.nodeId))
        assertFalse(book.remove(alice.nodeId))
        assertNull(book.lookup(alice.nodeId))
    }
}

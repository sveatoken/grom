// SPDX-License-Identifier: Apache-2.0
package app.grom.server.sync

import app.grom.server.cluster.NodeIdentity

/**
 * A peer the operator has chosen to remember (D119).
 *
 * A contact is the **public** half of a key exchange: a node id, the public key
 * it was derived from, a human label and whether a person compared the
 * fingerprint on two screens. There is deliberately **no private key field** and
 * no seed: a contact book is not a key store, and a shared library that could
 * hold private material would be a different trust question (S1-R004, D15).
 *
 * [verifiedAtMs] is the only thing that turns a contact into trust. A contact
 * added from a signed record is *known*, not *trusted*; the pair still has to
 * complete the existing pairing handshake (D71).
 */
data class Contact(
    val nodeId: String,
    /** 64 lowercase hex characters: the 32-byte Ed25519 public key. */
    val publicKey: String,
    val label: String,
    val addedAtMs: Long,
    /** Non-null only after a person confirmed the fingerprint. */
    val verifiedAtMs: Long? = null,
    val note: String? = null
) {

    fun isVerified(): Boolean = verifiedAtMs != null

    /** `1234-5678-9abc-def0`, for comparing on two screens. */
    fun fingerprint(): String = NodeIdentity.formatFingerprint(nodeId)

    /** The public projection: safe for status and export. */
    fun toJson(): Map<String, Any?> = linkedMapOf(
        "nodeId" to nodeId,
        "publicKey" to publicKey,
        "label" to label,
        "addedAtMs" to addedAtMs,
        "verifiedAtMs" to verifiedAtMs,
        "note" to note,
        "fingerprint" to fingerprint()
    )

    companion object {

        const val MAX_LABEL_CHARS: Int = 64
        const val MAX_NOTE_CHARS: Int = 120

        internal val PUBLIC_KEY_HEX = Regex("^[0-9a-f]{64}$")

        fun cleanLabel(raw: String?, fallback: String = NodeIdentity.DEFAULT_LABEL): String =
            (raw ?: "")
                .filter { !it.isISOControl() }
                .trim()
                .take(MAX_LABEL_CHARS)
                .ifEmpty { fallback }

        fun cleanNote(raw: String?): String? =
            (raw ?: "")
                .filter { !it.isISOControl() }
                .trim()
                .take(MAX_NOTE_CHARS)
                .ifEmpty { null }
    }
}

/** What [ContactBook.add] decided. Only [ADDED] and [UPDATED] change the book. */
enum class ContactResult {
    ADDED,
    UPDATED,
    /** A different public key arrived for a known node id: refused, never replaced. */
    KEY_CONFLICT,
    FULL,
    INVALID
}

/**
 * The operator's contact list (D119).
 *
 * One rule makes this a key-exchange surface rather than an address book: **a
 * node id can never change its public key in place.** A node id *is* a hash of
 * the key, so a different key under the same id is either a bug or an attack;
 * the book refuses it with [ContactResult.KEY_CONFLICT] and requires an explicit
 * remove-then-add, so an automated import cannot silently swap the key a peer is
 * known by.
 *
 * The book is bounded and stores only public data. It never holds a private
 * key, a password, a token or an endpoint — [Contact.toJson] has no field for
 * one, so there is no path by which a secret could be persisted here even by a
 * caller that tried.
 */
class ContactBook(private val maxContacts: Int = MAX_CONTACTS) {

    private val contacts = LinkedHashMap<String, Contact>()

    @Synchronized
    fun add(contact: Contact): ContactResult {
        // Checked *before* full validation so a swapped key is named as the
        // conflict it is, rather than as a generic malformed contact. The
        // outcome is the same refusal either way; the diagnosis is not.
        val existing = contacts[contact.nodeId]
        if (existing != null && existing.publicKey != contact.publicKey) {
            // Same id, different key: the fingerprint no longer means what the
            // operator verified. Refusing is the only safe answer.
            return ContactResult.KEY_CONFLICT
        }
        if (!valid(contact)) return ContactResult.INVALID
        if (existing != null) {
            // A verified contact stays verified unless the caller explicitly
            // clears it; an import must not downgrade trust.
            val merged = contact.copy(
                addedAtMs = existing.addedAtMs,
                verifiedAtMs = existing.verifiedAtMs ?: contact.verifiedAtMs
            )
            contacts[contact.nodeId] = merged
            return ContactResult.UPDATED
        }
        if (contacts.size >= maxContacts) return ContactResult.FULL
        contacts[contact.nodeId] = contact.copy(
            label = Contact.cleanLabel(contact.label),
            note = Contact.cleanNote(contact.note)
        )
        return ContactResult.ADDED
    }

    /** Records that a person compared the fingerprint. Returns false when unknown. */
    @Synchronized
    fun verify(nodeId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val existing = contacts[nodeId] ?: return false
        if (existing.verifiedAtMs != null) return true
        contacts[nodeId] = existing.copy(verifiedAtMs = nowMs)
        return true
    }

    @Synchronized
    fun remove(nodeId: String): Boolean = contacts.remove(nodeId) != null

    @Synchronized
    fun lookup(nodeId: String): Contact? = contacts[nodeId]

    /** Verified contacts only — the set a caller may actually reach. */
    @Synchronized
    fun verified(): List<Contact> = contacts.values.filter { it.isVerified() }

    /** All contacts, sorted by label then id, so a UI is stable. */
    @Synchronized
    fun list(): List<Contact> =
        contacts.values.sortedWith(compareBy({ it.label.lowercase() }, { it.nodeId }))

    @Synchronized
    fun size(): Int = contacts.size

    /** Counters for a status line; no ids. */
    @Synchronized
    fun counters(): Map<String, Any?> = linkedMapOf(
        "contacts" to contacts.size,
        "verified" to contacts.values.count { it.isVerified() }
    )

    private fun valid(contact: Contact): Boolean {
        if (!NodeIdentity.NODE_ID_PATTERN.matches(contact.nodeId)) return false
        if (!Contact.PUBLIC_KEY_HEX.matches(contact.publicKey)) return false
        if (contact.addedAtMs < 0) return false
        val key = app.grom.server.wan.RendezvousRecord.decodeHex(contact.publicKey) ?: return false
        // The id must be the hash of the key it claims, or the fingerprint a
        // person compares would describe a key they never saw.
        return app.grom.server.superserver.auth.Ed25519.keyId(key) == contact.nodeId
    }

    companion object {
        /** A personal contact list; a fleet roster is a different object. */
        const val MAX_CONTACTS: Int = 256
    }
}

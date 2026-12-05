// SPDX-License-Identifier: Apache-2.0
package app.grom.server.ui

import app.grom.server.R
import app.grom.server.cluster.PeerScope
import app.grom.server.superserver.BearerKeyConfig

/**
 * App API keys as the operator manages them: a label, a chosen set of grants,
 * and a revocation that takes exactly one key away (D143).
 *
 * This file is deliberately pure Kotlin and holds **no secret**: the only value
 * that is ever a credential is the one `BearerKeyConfig.issue` returns, shown
 * once by the activity. Everything here works on the stored record — an id, a
 * label, the digest and the scope names — so nothing in this model can leak a
 * key into a status document, an export or a log line.
 *
 * The grantable list is *derived* from [PeerScope.PEER_GRANTABLE] rather than
 * written out again. That is what makes "an app key can never be given a scope
 * a paired device may not hold" a property of the code instead of a promise:
 * [BearerKeyModelTest] asserts the derived list equals the peer set, so a new
 * scope appears here automatically and fails the gate until it has a human
 * label.
 */

/** One grant the operator may tick, with the resource that names it. */
data class ScopeOption(val scope: PeerScope, val labelRes: Int?)

/**
 * One row of the key list: everything needed to tell two keys apart and to
 * decide which one to revoke.
 *
 * [scopes] is the API's own vocabulary (`status.read`, …), not a translation:
 * an operator matching a key against a client's request log needs the same
 * words the client sees. [scopesReadable] is false when the stored list cannot
 * be decoded — the key then refuses every call, and the screen must say that
 * instead of printing "none".
 */
data class KeyRow(
    val keyId: String,
    val label: String,
    val scopes: String,
    val scopesReadable: Boolean,
    val enabled: Boolean
) {
    /** Label and id together, or the id alone when no label was given. */
    val title: String get() = if (label.isBlank()) keyId else "$label \u00b7 $keyId"

    /** True when the key is readable and grants nothing. */
    val scopesEmpty: Boolean get() = scopesReadable && scopes.isEmpty()
}

object BearerKeyModel {

    /**
     * What an unlabelled key is called. A blank field is not an error: the
     * operator tapped "Create" without naming the app, and the key still has to
     * be identifiable in the list.
     */
    const val DEFAULT_LABEL: String = "app"

    /**
     * Every grant an app key may carry, in the order the scope enum declares
     * them — `status` before `config` before `services` before `ai` before
     * `apps`, which is the order an operator reads them in. Deriving the list
     * from `PeerScope.entries` (rather than from the set's own iteration order)
     * means the ordering is a property of the enum, not of a hash.
     */
    fun options(): List<ScopeOption> = PeerScope.entries
        .filter { it in PeerScope.PEER_GRANTABLE }
        .map { ScopeOption(it, labelRes(it)) }

    /**
     * The label to store, or null when it is longer than the record allows.
     *
     * A too-long label is refused rather than truncated: a key silently renamed
     * to 64 characters is a key the operator cannot recognise later, and the
     * field is right there to shorten.
     */
    fun label(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.length > BearerKeyConfig.MAX_LABEL) return null
        return text.ifEmpty { DEFAULT_LABEL }
    }

    /**
     * The scopes to issue, or null when the selection cannot be granted.
     *
     * Every chosen name must resolve *and* be in [PeerScope.PEER_GRANTABLE]. An
     * unknown name is not dropped: the UI may be stale, and a key quietly losing
     * a permission is worse than a refused tap. An empty selection is refused
     * too — such a key reaches nothing but `/v1/health`, and there is no later
     * screen to fix it.
     */
    fun scopes(chosen: Collection<String>): Set<PeerScope>? {
        if (chosen.isEmpty()) return null
        val out = LinkedHashSet<PeerScope>(chosen.size)
        for (name in chosen) {
            val scope = PeerScope.fromWire(name) ?: return null
            if (scope !in PeerScope.PEER_GRANTABLE) return null
            out.add(scope)
        }
        return out
    }

    /** The stored keys as rows, in the order they are kept. */
    fun rows(keys: List<BearerKeyConfig>): List<KeyRow> = keys.map { key ->
        val decoded = key.decodedScopes()
        KeyRow(
            keyId = key.keyId,
            label = key.label,
            scopes = decoded?.map { it.wireName }?.sorted()?.joinToString(", ").orEmpty(),
            scopesReadable = decoded != null,
            enabled = key.enabled
        )
    }

    /**
     * Revokes exactly one key.
     *
     * Returns null when the id is not in the list, so a stale tap cannot be
     * mistaken for a successful revocation, and an already-revoked key is never
     * silently "revoked again". Every other key is returned unchanged — revoking
     * one must not be a disguised "remove all".
     */
    fun revoke(keys: List<BearerKeyConfig>, keyId: String): List<BearerKeyConfig>? {
        if (keyId.isBlank()) return null
        if (keys.none { it.keyId == keyId }) return null
        return keys.filterNot { it.keyId == keyId }
    }

    /**
     * The human name of a grant. The `else` is unreachable while the enum and
     * this `when` agree; returning null there is what the test turns into a red
     * gate when a new grantable scope is added without a string.
     */
    private fun labelRes(scope: PeerScope): Int? = when (scope) {
        PeerScope.STATUS_READ -> R.string.scope_status_read
        PeerScope.CONFIG_READ -> R.string.scope_config_read
        PeerScope.SERVICES_READ -> R.string.scope_services_read
        PeerScope.SERVICES_CALL -> R.string.scope_services_call
        PeerScope.AI_READ -> R.string.scope_ai_read
        PeerScope.AI_CHAT -> R.string.scope_ai_chat
        PeerScope.APPS_READ -> R.string.scope_apps_read
        PeerScope.APPS_CALL -> R.string.scope_apps_call
        else -> null
    }
}

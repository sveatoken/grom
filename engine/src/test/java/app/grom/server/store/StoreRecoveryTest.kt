// SPDX-License-Identifier: Apache-2.0
package app.grom.server.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The recovery decision after an unclean stop (D121).
 *
 * The invariant under test: the only path to an empty store is that there was
 * nothing to serve. A damaged identity store is a refusal, never a silent reset.
 */
class StoreRecoveryTest {

    private fun file(
        name: String,
        state: StoreFileState,
        required: Boolean = false
    ): StoreFile = StoreFile(name, state, required)

    @Test
    fun `nothing on disk is a fresh start`() {
        val plan = StoreRecovery.decide(emptyList())
        assertEquals(RecoveryVerdict.FRESH_START, plan.verdict)
        assertTrue(plan.mayStart)
    }

    @Test
    fun `all stores merely absent is a fresh start`() {
        val plan = StoreRecovery.decide(
            listOf(file("token", StoreFileState.MISSING), file("peers", StoreFileState.MISSING))
        )
        assertEquals(RecoveryVerdict.FRESH_START, plan.verdict)
        assertEquals(2, plan.actions.count { it.kind == RecoveryActionKind.CREATE_EMPTY })
    }

    @Test
    fun `intact stores are healthy`() {
        val plan = StoreRecovery.decide(
            listOf(file("token", StoreFileState.VALID), file("identity", StoreFileState.VALID, required = true))
        )
        assertEquals(RecoveryVerdict.HEALTHY, plan.verdict)
        assertEquals(2, plan.actions.count { it.kind == RecoveryActionKind.KEEP })
    }

    @Test
    fun `a temp file is quarantined and the rest is served`() {
        val plan = StoreRecovery.decide(
            listOf(file("token", StoreFileState.VALID), file("peers.tmp", StoreFileState.TEMP))
        )
        assertEquals(RecoveryVerdict.QUARANTINE, plan.verdict)
        assertTrue(plan.actions.any { it.name == "peers.tmp" && it.kind == RecoveryActionKind.QUARANTINE })
        assertTrue(plan.mayStart)
    }

    @Test
    fun `a corrupt optional store is dropped, not fatal`() {
        val plan = StoreRecovery.decide(
            listOf(file("token", StoreFileState.VALID), file("cache", StoreFileState.CORRUPT))
        )
        assertEquals(RecoveryVerdict.QUARANTINE, plan.verdict)
        assertTrue(plan.actions.any { it.name == "cache" && it.kind == RecoveryActionKind.DROP })
    }

    @Test
    fun `a corrupt required store refuses to start`() {
        val plan = StoreRecovery.decide(
            listOf(file("token", StoreFileState.VALID), file("identity", StoreFileState.CORRUPT, required = true))
        )
        assertEquals(RecoveryVerdict.REFUSE_START, plan.verdict)
        assertFalse(plan.mayStart)
        assertTrue(plan.actions.any { it.name == "identity" && it.kind == RecoveryActionKind.REFUSE })
        // The intact store is still kept: a refusal is not a deletion.
        assertTrue(plan.actions.any { it.name == "token" && it.kind == RecoveryActionKind.KEEP })
    }

    @Test
    fun `a single corrupt required store with nothing else still refuses`() {
        val plan = StoreRecovery.decide(
            listOf(file("identity", StoreFileState.CORRUPT, required = true))
        )
        assertEquals(RecoveryVerdict.REFUSE_START, plan.verdict)
    }
}

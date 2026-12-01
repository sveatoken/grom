// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * The manager's release surface (T-03), without a process.
 *
 * [AndroidAppManager] is named for Android because it owns the spawn and the
 * pipes, but the release path does not need either: a program that is not
 * running is snapshotted, rolled back and listed through plain files. That is
 * exactly the part a JVM can test, and the part a mistake in would be silent.
 *
 * The process-spawning half (start, health, crash, quarantine) stays a device
 * concern; nothing here pretends to exercise it.
 */
class AppReleaseManagerTest {

    private val now = 1_700_000_000_000L

    private fun root(): File = Files.createTempDirectory("grom-release-manager").toFile()

    /**
     * A manager over a real registry and a real directory tree.
     *
     * The runtime file only has to exist: `createRelease` and `rollback` never
     * call `start` when the program was not running, so no process is spawned.
     */
    private fun manager(root: File): AndroidAppManager {
        val registry = AppRegistry(File(root, AppRegistry.FILE_NAME), null)
        val spec = AppSpec(id = "wallet-api", title = "Wallet", entry = "server.js")
        assertTrue(registry.upsert(spec) is SpecResult.Ok)
        val layout = AppLayout(root, "wallet-api").also { it.ensure() }
        File(layout.appDir, "server.js").writeText("// v1")
        val binary = File(root, "libnode.so").apply { writeText("not a real runtime") }
        return AndroidAppManager(
            rootDir = root,
            registry = registry,
            backupRoot = File(root, "app-backups"),
            runtime = AppLauncher.Runtime(binary = binary),
            clock = { now }
        )
    }

    private fun code(result: Map<String, Any?>): String = result["code"] as? String ?: ""

    private fun app(status: Map<String, Any?>): Map<*, *> =
        (status["apps"] as List<*>).first() as Map<*, *>

    @Test
    fun `a release is recorded, listed and reported as current`() {
        val root = root()
        val manager = manager(root)
        try {
            val created = manager.createRelease("wallet-api", "1.0.0")
            assertEquals(true, created["ok"])
            assertEquals("1.0.0", created["current"])

            val listed = manager.releases("wallet-api")
            assertEquals("1.0.0", listed["current"])
            assertEquals(null, listed["previous"])
            assertEquals(1, (listed["releases"] as List<*>).size)

            // The status reads the pointer from disk, so a cold start agrees
            // with the release list.
            assertEquals("1.0.0", app(manager.status())["current"])
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `rollback swaps the pointers and restores the previous code`() {
        val root = root()
        val manager = manager(root)
        try {
            manager.createRelease("wallet-api", "1.0.0")
            val layout = AppLayout(root, "wallet-api")
            File(layout.appDir, "server.js").writeText("// v2")
            manager.createRelease("wallet-api", "2.0.0")

            val rolledBack = manager.rollback("wallet-api")
            assertEquals(true, rolledBack["ok"])
            assertEquals("1.0.0", rolledBack["current"])
            assertEquals("2.0.0", rolledBack["previous"])
            assertEquals("// v1", File(layout.appDir, "server.js").readText())
            assertFalse("no swap residue", File(layout.home, AppLayout.APP + ReleaseStore.SWAP_SUFFIX).exists())
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `a rollback with no previous release is a named refusal`() {
        val root = root()
        val manager = manager(root)
        try {
            manager.createRelease("wallet-api", "1.0.0")
            assertEquals(ReleaseStore.Codes.NOTHING_TO_ROLL_BACK, code(manager.rollback("wallet-api")))
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `a release needs the entry point the definition names`() {
        val root = root()
        val manager = manager(root)
        try {
            val layout = AppLayout(root, "wallet-api")
            assertTrue(File(layout.appDir, "server.js").delete())
            assertEquals(AppCodes.ENTRY_MISSING, code(manager.createRelease("wallet-api", "1.0.0")))
            assertFalse(ReleaseStore.releaseDir(layout, "1.0.0").exists())
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `an unknown program is refused by name on every release call`() {
        val root = root()
        val manager = manager(root)
        try {
            assertEquals("UNKNOWN_APP", code(manager.createRelease("nobody", "1.0.0")))
            assertEquals("UNKNOWN_APP", code(manager.rollback("nobody")))
            assertEquals("UNKNOWN_APP", code(manager.releases("nobody")))
        } finally {
            manager.shutdown()
        }
    }
}

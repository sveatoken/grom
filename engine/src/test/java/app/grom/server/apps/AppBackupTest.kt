// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Backing one program up and restoring it (D129).
 *
 * The interesting cases are the dishonest ones: an archive edited after it was
 * written, a manifest that points outside the program's directory, and a
 * restore over live data without an explicit `replace`.
 */
class AppBackupTest {

    private fun root(): File = Files.createTempDirectory("grom-backup").toFile()

    private fun layout(root: File, id: String = "wallet-api"): AppLayout =
        AppLayout(root, id).also { it.ensure() }

    @Test
    fun `a backup holds the data and a manifest that names every file`() {
        val root = root()
        val app = layout(root)
        File(app.dataDir, "app.db").writeText("rows")
        File(app.dataDir, "sub").mkdirs()
        File(app.dataDir, "sub/state.json").writeText("{}")

        val target = File(root, "archive")
        val result = AppBackup.backup(app, target, 1_700_000_000_000L) as AppBackup.Result.Ok

        assertEquals(2, result.manifest.entries.size)
        assertTrue(target.isDirectory)
        assertTrue(File(target, AppBackup.MANIFEST).isFile)
        assertEquals("rows", File(target, "data/app.db").readText())
        assertNull("staging directory must not survive", target.list()?.firstOrNull { it.endsWith(".tmp") })
    }

    @Test
    fun `a backup covers the code only when it was asked for`() {
        val root = root()
        val app = layout(root)
        File(app.appDir, "main.js").writeText("console.log(1)")
        File(app.dataDir, "app.db").writeText("rows")

        val dataOnly = File(root, "a")
        AppBackup.backup(app, dataOnly, 1L, includeCode = false)
        assertFalse(File(dataOnly, "app/main.js").exists())

        val withCode = File(root, "b")
        AppBackup.backup(app, withCode, 1L, includeCode = true)
        assertTrue(File(withCode, "app/main.js").isFile)
    }

    @Test
    fun `restore puts the files back`() {
        val root = root()
        val app = layout(root)
        File(app.dataDir, "app.db").writeText("v1")
        val target = File(root, "archive")
        AppBackup.backup(app, target, 1L)

        File(app.dataDir, "app.db").writeText("v2")
        val result = AppBackup.restore(target, app, replace = true) as AppBackup.Result.Ok
        assertEquals(1, result.manifest.entries.size)
        assertEquals("v1", File(app.dataDir, "app.db").readText())
    }

    @Test
    fun `restore refuses to overwrite live data unless it is told to`() {
        val root = root()
        val app = layout(root)
        File(app.dataDir, "app.db").writeText("v1")
        val target = File(root, "archive")
        AppBackup.backup(app, target, 1L)

        File(app.dataDir, "app.db").writeText("v2")
        val refused = AppBackup.restore(target, app, replace = false) as AppBackup.Result.Refused
        assertEquals("RESTORE_NOT_EMPTY", refused.code)
        assertEquals("v2", File(app.dataDir, "app.db").readText())
    }

    @Test
    fun `a file edited after the backup refuses the whole restore`() {
        val root = root()
        val app = layout(root)
        File(app.dataDir, "app.db").writeText("v1")
        File(app.dataDir, "other.txt").writeText("keep")
        val target = File(root, "archive")
        AppBackup.backup(app, target, 1L)

        File(target, "data/app.db").writeText("tampered")
        File(app.dataDir, "other.txt").writeText("keep")
        val result = AppBackup.restore(target, app, replace = true) as AppBackup.Result.Refused
        assertEquals("RESTORE_SIZE_MISMATCH", result.code)
        assertEquals("keep", File(app.dataDir, "other.txt").readText())
    }

    @Test
    fun `a manifest that leaves the directory is refused before anything is written`() {
        val root = root()
        val app = layout(root)
        val archive = File(root, "archive")
        archive.mkdirs()
        File(archive, AppBackup.MANIFEST).writeText(
            AppBackup.Manifest(
                "wallet-api",
                1L,
                listOf(AppBackup.Entry("data/../../escape.txt", 1, "00"))
            ).encode()
        )
        File(archive, "escape.txt").writeText("x")

        val result = AppBackup.restore(archive, app, replace = true) as AppBackup.Result.Refused
        assertEquals("RESTORE_UNSAFE_PATH", result.code)
        assertFalse(File(root, "escape.txt").exists())
    }

    @Test
    fun `an archive belongs to one program`() {
        val root = root()
        val app = layout(root)
        File(app.dataDir, "app.db").writeText("v1")
        val target = File(root, "archive")
        AppBackup.backup(app, target, 1L)

        val other = layout(root, "other-app")
        val result = AppBackup.restore(target, other, replace = true) as AppBackup.Result.Refused
        assertEquals("RESTORE_WRONG_APP", result.code)
    }

    @Test
    fun `safe paths are the ones a restore may create`() {
        assertTrue(AppBackup.isSafePath("data/app.db"))
        assertTrue(AppBackup.isSafePath("app/node_modules/pkg/index.js"))
        assertFalse(AppBackup.isSafePath("../escape"))
        assertFalse(AppBackup.isSafePath("data/../../escape"))
        assertFalse(AppBackup.isSafePath("/absolute"))
        assertFalse(AppBackup.isSafePath("data\\windows"))
        assertFalse(AppBackup.isSafePath(""))
        assertFalse(AppBackup.isSafePath("data//double"))
    }
}

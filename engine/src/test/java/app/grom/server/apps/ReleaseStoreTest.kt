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
 * The release store (T-03, master plan §G.5).
 *
 * The cases that matter are the ones a deploy can get wrong: a version that
 * reads as a path, a staging directory that survives a failure, a pointer file
 * that names something which is not there, retention that deletes the release it
 * was meant to protect, and a rollback that leaves `app/` and the pointers
 * disagreeing about which release is live.
 *
 * Everything here runs on the JVM against a real directory tree; nothing is
 * mocked (D30).
 */
class ReleaseStoreTest {

    private fun root(): File = Files.createTempDirectory("grom-releases").toFile()

    private fun layout(root: File, id: String = "wallet-api"): AppLayout =
        AppLayout(root, id).also { it.ensure() }

    /** Writes the live code and a marker, so a swap is observable by content. */
    private fun writeApp(app: AppLayout, marker: String, file: String = "version.txt") {
        File(app.appDir, file).writeText(marker)
    }

    private fun marker(app: AppLayout, file: String = "version.txt"): String? =
        File(app.appDir, file).takeIf { it.isFile }?.readText()

    private fun ok(result: ReleaseStore.Result): ReleaseStore.Result.Ok =
        result as ReleaseStore.Result.Ok

    private fun code(result: ReleaseStore.Result): String =
        (result as ReleaseStore.Result.Refused).code

    // --------------------------------------------------------------------- create

    @Test
    fun `create records the live code and makes it current`() {
        val app = layout(root())
        writeApp(app, "one")

        val result = ok(ReleaseStore.create(app, "1.0.0", 1_000L))

        assertEquals("1.0.0", result.current)
        assertNull("the first release has nothing before it", result.previous)
        assertEquals(1, result.files)
        assertTrue(File(ReleaseStore.releaseDir(app, "1.0.0"), "version.txt").isFile)
        assertEquals("1.0.0", File(app.home, "current").readText().trim())
        assertFalse("there is no previous pointer yet", File(app.home, "previous").exists())
    }

    @Test
    fun `the second release remembers the first as previous`() {
        val app = layout(root())
        writeApp(app, "one")
        ReleaseStore.create(app, "1.0.0", 1_000L)
        writeApp(app, "two")

        val result = ok(ReleaseStore.create(app, "2.0.0", 2_000L))

        assertEquals("2.0.0", result.current)
        assertEquals("1.0.0", result.previous)
        assertEquals(listOf("2.0.0", "1.0.0"), ReleaseStore.releases(app).map { it.version })
    }

    @Test
    fun `a staging directory never survives a create`() {
        val app = layout(root())
        writeApp(app, "one")
        ReleaseStore.create(app, "1.0.0", 1_000L)

        assertFalse(ReleaseStore.stagingDir(app, "1.0.0").exists())
        assertTrue(File(ReleaseStore.releasesRoot(app), "1.0.0").isDirectory)
        assertTrue("metadata is a sibling, not a child", ReleaseStore.metaFile(app, "1.0.0").isFile)
    }

    @Test
    fun `an existing version is refused instead of overwritten`() {
        val app = layout(root())
        writeApp(app, "one")
        ReleaseStore.create(app, "1.0.0", 1_000L)

        assertEquals(ReleaseStore.Codes.VERSION_EXISTS, code(ReleaseStore.create(app, "1.0.0", 2_000L)))
        assertEquals("one", File(ReleaseStore.releaseDir(app, "1.0.0"), "version.txt").readText())
    }

    @Test
    fun `a version that reads as a path is refused before the filesystem`() {
        val app = layout(root())
        writeApp(app, "one")
        for (bad in listOf("../evil", "1.0.0/../x", "/1.0.0", "1.0", "1.0.0 ", "1.0.0\n", "v1.0.0", "1.0.0-..")) {
            assertEquals("refused: $bad", ReleaseStore.Codes.BAD_VERSION,
                code(ReleaseStore.create(app, bad, 1_000L)))
        }
        // Nothing was created outside the release root by the attempts.
        assertFalse(File(app.home.parentFile, "evil").exists())
    }

    @Test
    fun `create needs code to snapshot`() {
        val app = AppLayout(root(), "wallet-api")
        // No ensure(): `app/` was never created.
        assertEquals(ReleaseStore.Codes.APP_CODE_MISSING, code(ReleaseStore.create(app, "1.0.0", 1_000L)))
    }

    @Test
    fun `a symbolic link in the code refuses the snapshot`() {
        val app = layout(root())
        writeApp(app, "one")
        val link = File(app.appDir, "escape").toPath()
        Files.createSymbolicLink(link, app.dataDir.toPath())

        assertEquals(ReleaseStore.Codes.UNSAFE_FILE, code(ReleaseStore.create(app, "1.0.0", 1_000L)))
        assertFalse("nothing half-copied is visible", ReleaseStore.releaseDir(app, "1.0.0").exists())
        assertFalse(ReleaseStore.stagingDir(app, "1.0.0").exists())
    }

    // ------------------------------------------------------------------- commit

    @Test
    fun `a caller-filled staging directory is promoted by commit`() {
        val app = layout(root())
        val staging = ReleaseStore.stagingDir(app, "1.2.3")
        assertTrue(staging.mkdirs())
        File(staging, "server.js").writeText("console.log(1)")

        val result = ok(ReleaseStore.commit(app, "1.2.3", proven = true, nowMs = 5_000L))

        assertEquals("1.2.3", result.current)
        assertEquals(1, result.files)
        assertFalse(staging.exists())
        assertTrue(File(ReleaseStore.releaseDir(app, "1.2.3"), "server.js").isFile)
    }

    @Test
    fun `an unproven release is stored but never becomes current`() {
        val app = layout(root())
        writeApp(app, "one")
        ReleaseStore.create(app, "1.0.0", 1_000L)

        val staging = ReleaseStore.stagingDir(app, "2.0.0")
        assertTrue(staging.mkdirs())
        File(staging, "server.js").writeText("broken")

        val result = ok(ReleaseStore.commit(app, "2.0.0", proven = false, nowMs = 2_000L))

        assertEquals("1.0.0", result.current)
        assertNull(result.previous)
        assertTrue("the candidate exists", ReleaseStore.releaseDir(app, "2.0.0").isDirectory)
        assertFalse("but it was not promoted", ReleaseStore.releases(app).first { it.version == "2.0.0" }.proven)
        assertEquals("1.0.0", ReleaseStore.pointers(app).current)
    }

    @Test
    fun `commit without staging is a named refusal`() {
        val app = layout(root())
        assertEquals(ReleaseStore.Codes.STAGING_MISSING,
            code(ReleaseStore.commit(app, "1.0.0", proven = true, nowMs = 1_000L)))
    }

    // ----------------------------------------------------------------- rollback

    @Test
    fun `rollback swaps the pointers and restores the previous code`() {
        val app = layout(root())
        writeApp(app, "one")
        ReleaseStore.create(app, "1.0.0", 1_000L)
        writeApp(app, "two")
        ReleaseStore.create(app, "2.0.0", 2_000L)

        val result = ok(ReleaseStore.rollback(app, 3_000L))

        assertEquals("1.0.0", result.current)
        assertEquals("2.0.0", result.previous)
        assertEquals("one", marker(app))
        assertEquals("1.0.0", ReleaseStore.pointers(app).current)
        assertEquals("2.0.0", ReleaseStore.pointers(app).previous)
        assertFalse("no swap residue", File(app.home, AppLayout.APP + ReleaseStore.SWAP_SUFFIX).exists())
    }

    @Test
    fun `a second rollback goes back the other way`() {
        val app = layout(root())
        writeApp(app, "one")
        ReleaseStore.create(app, "1.0.0", 1_000L)
        writeApp(app, "two")
        ReleaseStore.create(app, "2.0.0", 2_000L)
        ReleaseStore.rollback(app, 3_000L)

        ok(ReleaseStore.rollback(app, 4_000L))

        assertEquals("2.0.0", ReleaseStore.pointers(app).current)
        assertEquals("two", marker(app))
    }

    @Test
    fun `rollback with no previous release is a named refusal`() {
        val app = layout(root())
        writeApp(app, "one")
        ReleaseStore.create(app, "1.0.0", 1_000L)

        assertEquals(ReleaseStore.Codes.NOTHING_TO_ROLL_BACK, code(ReleaseStore.rollback(app, 2_000L)))
        assertEquals("one", marker(app))
    }

    @Test
    fun `a pointer that names nothing is broken, never silently repaired`() {
        val app = layout(root())
        writeApp(app, "one")
        ReleaseStore.create(app, "1.0.0", 1_000L)
        // The release directory vanished, as it would after a partial cleanup.
        File(app.home, "previous").writeText("9.9.9\n")

        val pointers = ReleaseStore.pointers(app)
        assertTrue(pointers.broken)
        assertNull(pointers.previous)
        assertEquals(ReleaseStore.Codes.STATE_BROKEN, code(ReleaseStore.rollback(app, 2_000L)))
        assertEquals("one", marker(app))
    }

    @Test
    fun `a corrupt pointer file is reported, not guessed`() {
        val app = layout(root())
        writeApp(app, "one")
        ReleaseStore.create(app, "1.0.0", 1_000L)
        File(app.home, "current").writeText("../../etc/passwd\n")

        val pointers = ReleaseStore.pointers(app)
        assertTrue(pointers.broken)
        assertNull(pointers.current)
    }

    @Test
    fun `activate makes any stored release live`() {
        val app = layout(root())
        writeApp(app, "one")
        ReleaseStore.create(app, "1.0.0", 1_000L)
        writeApp(app, "two")
        ReleaseStore.create(app, "2.0.0", 2_000L)

        val result = ok(ReleaseStore.activate(app, "1.0.0", 3_000L))

        assertEquals("1.0.0", result.current)
        assertEquals("2.0.0", result.previous)
        assertEquals("one", marker(app))
    }

    @Test
    fun `activate refuses a release that is not there`() {
        val app = layout(root())
        writeApp(app, "one")
        ReleaseStore.create(app, "1.0.0", 1_000L)
        assertEquals(ReleaseStore.Codes.RELEASE_NOT_FOUND, code(ReleaseStore.activate(app, "9.9.9", 2_000L)))
    }

    // ---------------------------------------------------------------- retention

    @Test
    fun `retention keeps current and previous and reports reclaimed bytes`() {
        val app = layout(root())
        for (i in 1..4) {
            writeApp(app, "v$i", "server.js")
            ok(ReleaseStore.create(app, "$i.0.0", i * 1_000L))
        }
        assertEquals("4.0.0", ReleaseStore.pointers(app).current)
        assertEquals("3.0.0", ReleaseStore.pointers(app).previous)
        assertEquals(4, ReleaseStore.releases(app).size)

        val result = ok(ReleaseStore.retain(app, keep = 3))

        val kept = ReleaseStore.releases(app).map { it.version }.toSet()
        assertTrue("current survives", "4.0.0" in kept)
        assertTrue("previous survives", "3.0.0" in kept)
        assertEquals("current + previous + one older", 3, kept.size)
        assertTrue("the bytes of the pruned release are reported", result.reclaimed > 0)
        assertEquals(setOf("4.0.0", "3.0.0", "2.0.0"), kept)
    }

    @Test
    fun `retention never prunes an unproven release`() {
        val app = layout(root())
        writeApp(app, "one")
        ReleaseStore.create(app, "1.0.0", 1_000L)
        writeApp(app, "two")
        ReleaseStore.create(app, "2.0.0", 2_000L)

        val staging = ReleaseStore.stagingDir(app, "3.0.0")
        assertTrue(staging.mkdirs())
        File(staging, "server.js").writeText("candidate")
        ReleaseStore.commit(app, "3.0.0", proven = false, nowMs = 3_000L)

        for (i in 4..8) {
            writeApp(app, "v$i")
            ReleaseStore.create(app, "$i.0.0", i * 1_000L)
        }

        val kept = ReleaseStore.releases(app).map { it.version }.toSet()
        assertTrue("an unproven release is never deleted", "3.0.0" in kept)
        assertFalse("a proven, unpinned release may be pruned", "1.0.0" in kept)
    }

    @Test
    fun `releases ignores staging directories and metadata files`() {
        val app = layout(root())
        writeApp(app, "one")
        ReleaseStore.create(app, "1.0.0", 1_000L)
        val staging = ReleaseStore.stagingDir(app, "2.0.0")
        assertTrue(staging.mkdirs())

        val listed = ReleaseStore.releases(app).map { it.version }
        assertEquals(listOf("1.0.0"), listed)
    }

    @Test
    fun `an old staging directory is reclaimed by retention`() {
        val app = layout(root())
        writeApp(app, "one")
        ReleaseStore.create(app, "1.0.0", 1_000L)
        val staging = ReleaseStore.stagingDir(app, "2.0.0")
        assertTrue(staging.mkdirs())
        File(staging, "server.js").writeText("abandoned")
        val old = System.currentTimeMillis() - ReleaseStore.STAGING_MAX_AGE_MS - 60_000
        assertTrue(staging.setLastModified(old))

        val result = ok(ReleaseStore.retain(app, nowMs = System.currentTimeMillis()))

        assertFalse(staging.exists())
        assertTrue(result.reclaimed > 0)
    }

    @Test
    fun `a young staging directory is left for the deploy that owns it`() {
        val app = layout(root())
        writeApp(app, "one")
        ReleaseStore.create(app, "1.0.0", 1_000L)
        val staging = ReleaseStore.stagingDir(app, "2.0.0")
        assertTrue(staging.mkdirs())

        ReleaseStore.retain(app, nowMs = System.currentTimeMillis())

        assertTrue(staging.isDirectory)
    }

    // ------------------------------------------------------------------ deploy

    @Test
    fun `promote renames a staged release and moves no pointer`() {
        val app = layout(root())
        writeApp(app, "old")
        ReleaseStore.create(app, "1.0.0", 1_000L)
        writeApp(app, "new")

        val staging = ReleaseStore.stagingDir(app, "1.1.0")
        assertTrue(staging.mkdirs())
        File(staging, "version.txt").writeText("new")

        val result = ok(ReleaseStore.promote(app, "1.1.0", 2_000L))

        assertTrue(File(ReleaseStore.releaseDir(app, "1.1.0"), "version.txt").isFile)
        assertFalse("the rename consumed the staging directory", staging.exists())
        assertEquals("1.0.0", File(app.home, "current").readText().trim())
        assertEquals("a promoted release is not current", "1.0.0", result.current)
        assertFalse(
            "promotion must not mark it proven; only publish does",
            ReleaseStore.releases(app).first { it.version == "1.1.0" }.proven
        )
    }

    @Test
    fun `publish writes previous then current, and marks the release proven`() {
        val app = layout(root())
        writeApp(app, "one")
        ReleaseStore.create(app, "1.0.0", 1_000L)
        writeApp(app, "two")
        val staging = ReleaseStore.stagingDir(app, "1.1.0")
        assertTrue(staging.mkdirs())
        File(staging, "version.txt").writeText("two")
        ok(ReleaseStore.promote(app, "1.1.0", 2_000L))

        val result = ok(ReleaseStore.publish(app, "1.1.0", 3_000L))

        assertEquals("1.1.0", result.current)
        assertEquals("1.0.0", result.previous)
        assertEquals("1.1.0", File(app.home, "current").readText().trim())
        assertEquals("1.0.0", File(app.home, "previous").readText().trim())
        assertTrue(
            "publish is what makes a release proven",
            ReleaseStore.releases(app).first { it.version == "1.1.0" }.proven
        )
    }

    /**
     * The release metadata is rewritten (`proven = true`) before the pointers,
     * so the failure at the last pointer has to put the claim back. A version
     * that never became current but reads as proven is the one piece of
     * evidence a failed deploy relies on.
     *
     * The failure is induced honestly: `writePointer` writes `current.tmp`
     * first, and a directory with that name makes that write fail while every
     * other step still works.
     */
    @Test
    fun `a failed current write restores the pointer and the unproven claim`() {
        val app = layout(root())
        writeApp(app, "one")
        ReleaseStore.create(app, "1.0.0", 1_000L)
        writeApp(app, "two")
        ReleaseStore.create(app, "2.0.0", 2_000L)

        val staging = ReleaseStore.stagingDir(app, "3.0.0")
        assertTrue(staging.mkdirs())
        File(staging, "version.txt").writeText("three")
        ok(ReleaseStore.promote(app, "3.0.0", 3_000L))
        assertTrue(File(app.home, "current.tmp").mkdirs())

        val result = ReleaseStore.publish(app, "3.0.0", 3_000L)

        assertEquals(ReleaseStore.Codes.POINTER_FAILED, code(result))
        val pointers = ReleaseStore.pointers(app)
        assertEquals("the release that was live stays current", "2.0.0", pointers.current)
        assertEquals("the previous pointer is restored", "1.0.0", pointers.previous)
        assertFalse(
            "a version that never became current must not claim proven",
            ReleaseStore.releases(app).first { it.version == "3.0.0" }.proven
        )
    }

    /**
     * A rollback writes `previous` before `current`. When the last write fails,
     * `install` has already replaced `app/`; the undo has to put both the
     * pointer and the running code back, or the launcher runs a release the
     * store does not name.
     */
    @Test
    fun `a failed rollback pointer puts the pointer and the code back`() {
        val app = layout(root())
        writeApp(app, "one")
        ReleaseStore.create(app, "1.0.0", 1_000L)
        writeApp(app, "two")
        ReleaseStore.create(app, "2.0.0", 2_000L)
        assertTrue(File(app.home, "current.tmp").mkdirs())

        val result = ReleaseStore.rollback(app, 3_000L)

        assertEquals(ReleaseStore.Codes.POINTER_FAILED, code(result))
        val pointers = ReleaseStore.pointers(app)
        assertEquals("2.0.0", pointers.current)
        assertEquals("1.0.0", pointers.previous)
        assertEquals("the code current names is back in app/", "two", marker(app))
    }

    @Test
    fun `publish refuses a release that was never promoted`() {
        val app = layout(root())
        writeApp(app, "one")

        assertEquals(
            ReleaseStore.Codes.RELEASE_NOT_FOUND,
            code(ReleaseStore.publish(app, "9.9.9", 1_000L))
        )
    }

    @Test
    fun `promote refuses a staging tree that is not there`() {
        val app = layout(root())
        writeApp(app, "one")

        assertEquals(
            ReleaseStore.Codes.STAGING_MISSING,
            code(ReleaseStore.promote(app, "1.1.0", 1_000L))
        )
    }

    @Test
    fun `install replaces the live code and parks what it replaced`() {
        val app = layout(root())
        writeApp(app, "old")
        ReleaseStore.create(app, "1.0.0", 1_000L)
        val staging = ReleaseStore.stagingDir(app, "1.1.0")
        assertTrue(staging.mkdirs())
        File(staging, "version.txt").writeText("staged")
        ok(ReleaseStore.promote(app, "1.1.0", 2_000L))

        ok(ReleaseStore.install(app, "1.1.0", keepPrevious = true))

        assertEquals("staged", marker(app))
        assertEquals("1.0.0", File(app.home, "current").readText().trim())
        val parked = File(app.home, AppLayout.APP + ReleaseStore.PREVIOUS_SUFFIX)
        assertEquals("the replaced code is parked, not lost", "old",
            File(parked, "version.txt").readText())
    }

    @Test
    fun `install without keep replaces the code and leaves nothing parked`() {
        val app = layout(root())
        writeApp(app, "old")
        ReleaseStore.create(app, "1.0.0", 1_000L)

        ok(ReleaseStore.install(app, "1.0.0"))

        assertEquals("old", marker(app))
        assertFalse(File(app.home, AppLayout.APP + ReleaseStore.PREVIOUS_SUFFIX).exists())
    }

    @Test
    fun `restorePrevious puts the parked code back and moves no pointer`() {
        val app = layout(root())
        writeApp(app, "old")
        ReleaseStore.create(app, "1.0.0", 1_000L)
        val staging = ReleaseStore.stagingDir(app, "1.1.0")
        assertTrue(staging.mkdirs())
        File(staging, "version.txt").writeText("staged")
        ok(ReleaseStore.promote(app, "1.1.0", 2_000L))
        ok(ReleaseStore.install(app, "1.1.0", keepPrevious = true))

        ok(ReleaseStore.restorePrevious(app))

        assertEquals("old", marker(app))
        assertEquals("1.0.0", File(app.home, "current").readText().trim())
        assertFalse(
            File(app.home, AppLayout.APP + ReleaseStore.PREVIOUS_SUFFIX).exists()
        )
    }

    @Test
    fun `restoring when nothing was parked is a named refusal`() {
        val app = layout(root())
        writeApp(app, "old")

        assertEquals(ReleaseStore.Codes.NOTHING_TO_RESTORE, code(ReleaseStore.restorePrevious(app)))
        assertEquals("old", marker(app))
    }

    @Test
    fun `discardPrevious drops the parked code`() {
        val app = layout(root())
        writeApp(app, "old")
        val parked = File(app.home, AppLayout.APP + ReleaseStore.PREVIOUS_SUFFIX)
        assertTrue(parked.mkdirs())
        File(parked, "version.txt").writeText("old")

        assertTrue(ReleaseStore.discardPrevious(app))
        assertFalse(parked.exists())
        assertTrue("discarding nothing is a success", ReleaseStore.discardPrevious(app))
    }

    @Test
    fun `commit still promotes and publishes in one call`() {
        val app = layout(root())
        writeApp(app, "one")
        ReleaseStore.create(app, "1.0.0", 1_000L)
        val staging = ReleaseStore.stagingDir(app, "1.1.0")
        assertTrue(staging.mkdirs())
        File(staging, "version.txt").writeText("two")

        val result = ok(ReleaseStore.commit(app, "1.1.0", proven = true, nowMs = 2_000L))

        assertEquals("1.1.0", result.current)
        assertEquals("1.0.0", result.previous)
        assertTrue(ReleaseStore.releases(app).first().proven)
    }

    @Test
    fun `commit with proven false promotes without publishing`() {
        val app = layout(root())
        writeApp(app, "one")
        ReleaseStore.create(app, "1.0.0", 1_000L)
        val staging = ReleaseStore.stagingDir(app, "1.1.0")
        assertTrue(staging.mkdirs())
        File(staging, "version.txt").writeText("two")

        ok(ReleaseStore.commit(app, "1.1.0", proven = false, nowMs = 2_000L))

        assertEquals("promoting is not publishing", "1.0.0",
            File(app.home, "current").readText().trim())
        val stored = ReleaseStore.releases(app).first { it.version == "1.1.0" }
        assertFalse(stored.proven)
    }

    // ------------------------------------------------------------------ grammar

    @Test
    fun `the version grammar admits releases and rejects paths`() {
        for (good in listOf("1.0.0", "01.02.03", "1.20.300", "1.0.0-beta", "2.1.0-rc.1")) {
            assertTrue(good, ReleaseStore.isValidVersion(good))
        }
        for (bad in listOf("", "1.0", "1.0.0.0", "../1.0.0", "1.0.0/2", "1.0.0-", "1.0.0-..", "1.0.0-beta..1")) {
            assertFalse(bad, ReleaseStore.isValidVersion(bad))
        }
    }
}

// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps.source

import app.grom.server.apps.AppCodes
import app.grom.server.apps.AppLayout
import app.grom.server.apps.ReleaseStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The ZIP source (T-12).
 *
 * Every rule is asserted here rather than on a phone: an archive is untrusted
 * input, and "the name was checked" is a property of this class, not of the
 * picker that handed it over (D30).
 */
class LocalSourceTest {

    private fun root(): File = Files.createTempDirectory("grom-stage").toFile()

    private fun layout(root: File) = AppLayout(root, "wallet-api").also { it.ensure() }

    /** A ZIP built in memory; names are written verbatim, so unsafe ones are testable. */
    private fun zip(vararg entries: Pair<String, String>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { out ->
            for ((name, content) in entries) {
                out.putNextEntry(ZipEntry(name))
                out.write(content.toByteArray())
                out.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun stage(
        layout: AppLayout,
        version: String = "1.1.0",
        entry: String = "server.js",
        archive: ByteArray,
        free: Long = 1_000_000_000L,
        maxFiles: Int = LocalSource.MAX_FILES,
        maxBytes: Long = LocalSource.MAX_BYTES,
        margin: Long = LocalSource.DISK_MARGIN_BYTES
    ) = LocalSource.stage(
        layout = layout,
        version = version,
        entry = entry,
        input = ByteArrayInputStream(archive),
        freeBytes = { free },
        maxFiles = maxFiles,
        maxBytes = maxBytes,
        diskMargin = margin
    )

    private fun code(result: LocalSource.Result): String =
        (result as? LocalSource.Result.Refused)?.code ?: "OK"

    // ------------------------------------------------------------- happy paths

    @Test
    fun `an archive becomes the staging tree a deploy consumes`() {
        val root = root()
        val app = layout(root)

        val result = stage(app, archive = zip("server.js" to "// hi", "version.txt" to "1.1.0"))

        assertTrue("refused with $result", result is LocalSource.Result.Ok)
        val ok = result as LocalSource.Result.Ok
        assertEquals(2, ok.files)
        assertEquals(10L, ok.bytes)
        val staging = ReleaseStore.stagingDir(app, "1.1.0")
        assertTrue("the staging tree is what deploy reads", staging.isDirectory)
        assertEquals("// hi", File(staging, "server.js").readText())
        assertEquals("1.1.0", File(staging, "version.txt").readText())
    }

    @Test
    fun `the unpacking directory is renamed, never left behind`() {
        val root = root()
        val app = layout(root)

        stage(app, archive = zip("server.js" to "x"))

        assertFalse(
            "a half tree under .unpacking would be invisible to the release list but still on disk",
            ReleaseStore.unpackingDir(app, "1.1.0").exists()
        )
    }

    @Test
    fun `a folder zipped with its own name is unwrapped`() {
        val root = root()
        val app = layout(root)

        val result = stage(
            app,
            archive = zip(
                "wallet/server.js" to "// wrapped",
                "wallet/node_modules/dep/index.js" to "module.exports = 1"
            )
        )

        assertTrue("refused with $result", result is LocalSource.Result.Ok)
        val staging = ReleaseStore.stagingDir(app, "1.1.0")
        assertEquals("// wrapped", File(staging, "server.js").readText())
        assertTrue(File(staging, "node_modules/dep/index.js").isFile)
        assertFalse("the wrapper is gone", File(staging, "wallet").exists())
    }

    @Test
    fun `a tree that is already correct is not flattened`() {
        val root = root()
        val app = layout(root)

        stage(app, archive = zip("server.js" to "x", "tools/build.js" to "y"))

        val staging = ReleaseStore.stagingDir(app, "1.1.0")
        assertTrue("only one directory at the root is not the same as 'a wrapper'", File(staging, "tools/build.js").isFile)
        assertTrue(File(staging, "server.js").isFile)
    }

    // ---------------------------------------------------------------- refusals

    @Test
    fun `an archive without the entry point is refused and leaves nothing`() {
        val root = root()
        val app = layout(root)

        val result = stage(app, archive = zip("readme.txt" to "no entry"))

        assertEquals(AppCodes.ENTRY_MISSING, code(result))
        assertFalse(ReleaseStore.stagingDir(app, "1.1.0").exists())
        assertFalse(ReleaseStore.unpackingDir(app, "1.1.0").exists())
    }

    @Test
    fun `a name that climbs out of the program is refused`() {
        val root = root()
        val app = layout(root)
        val outside = File(root, "evil.js")

        val result = stage(app, archive = zip("../evil.js" to "pwned", "server.js" to "x"))

        assertEquals(LocalSource.Codes.UNSAFE_ENTRY, code(result))
        assertFalse(outside.exists())
        assertFalse(ReleaseStore.stagingDir(app, "1.1.0").exists())
    }

    @Test
    fun `an absolute name is refused`() {
        val root = root()
        val app = layout(root)

        assertEquals(
            LocalSource.Codes.UNSAFE_ENTRY,
            code(stage(app, archive = zip("/etc/passwd" to "x", "server.js" to "x")))
        )
    }

    @Test
    fun `a top-level path that is nearly right is still refused`() {
        val root = root()
        val app = layout(root)

        assertEquals(
            LocalSource.Codes.UNSAFE_ENTRY,
            code(stage(app, archive = zip("server.js" to "x", "a/../b.js" to "y")))
        )
        assertEquals(
            LocalSource.Codes.UNSAFE_ENTRY,
            code(stage(app, archive = zip("./server.js" to "x")))
        )
    }

    @Test
    fun `a backslash path is refused the same way`() {
        val root = root()
        val app = layout(root)
        val outside = File(root, "evil.js")

        assertEquals(
            LocalSource.Codes.UNSAFE_ENTRY,
            code(stage(app, archive = zip("..\\evil.js" to "pwned")))
        )
        assertFalse(outside.exists())
    }

    @Test
    fun `something that is not an archive is refused`() {
        val root = root()
        val app = layout(root)

        assertEquals(
            LocalSource.Codes.NOT_A_ZIP,
            code(stage(app, archive = "this is a text file, not a zip".toByteArray()))
        )
        assertEquals(LocalSource.Codes.NOT_A_ZIP, code(stage(app, archive = ByteArray(0))))
    }

    @Test
    fun `an archive with no entries is told apart from a non-archive`() {
        val root = root()
        val app = layout(root)

        assertEquals(LocalSource.Codes.EMPTY_ARCHIVE, code(stage(app, archive = zip())))
    }

    @Test
    fun `an archive of directories is not called an empty archive`() {
        val root = root()
        val app = layout(root)

        // It has content; what it lacks is a program. The two repairs differ, so
        // the two codes do.
        val result = stage(app, archive = zip("wallet/" to "", "wallet/tools/" to ""))

        assertEquals(AppCodes.ENTRY_MISSING, code(result))
    }

    @Test
    fun `more files than the ceiling is refused`() {
        val root = root()
        val app = layout(root)

        val result = stage(
            app,
            archive = zip("server.js" to "x", "a.js" to "a", "b.js" to "b"),
            maxFiles = 2
        )

        assertEquals(LocalSource.Codes.TOO_LARGE, code(result))
        assertFalse(ReleaseStore.stagingDir(app, "1.1.0").exists())
    }

    @Test
    fun `more bytes than the ceiling is refused while writing`() {
        val root = root()
        val app = layout(root)

        val result = stage(
            app,
            archive = zip("server.js" to "0123456789abcdef"),
            maxBytes = 8
        )

        assertEquals(LocalSource.Codes.TOO_LARGE, code(result))
        assertFalse(ReleaseStore.stagingDir(app, "1.1.0").exists())
    }

    @Test
    fun `a disk without the margin is refused before anything is written`() {
        val root = root()
        val app = layout(root)

        val result = stage(app, archive = zip("server.js" to "x"), free = 10L, margin = 256L)

        assertEquals(LocalSource.Codes.INSUFFICIENT_SPACE, code(result))
        assertFalse(ReleaseStore.unpackingDir(app, "1.1.0").exists())
    }

    @Test
    fun `an unmeasurable filesystem is not a refusal`() {
        val root = root()
        val app = layout(root)

        // 0 is what a filesystem that will not answer reports; refusing on it
        // would make a working phone fail for a number nobody measured.
        val result = stage(app, archive = zip("server.js" to "x"), free = 0L)

        assertTrue("refused with $result", result is LocalSource.Result.Ok)
    }

    @Test
    fun `a version that is a path is refused before a directory is built`() {
        val root = root()
        val app = layout(root)

        assertEquals(
            ReleaseStore.Codes.BAD_VERSION,
            code(stage(app, version = "../1.1.0", archive = zip("server.js" to "x")))
        )
        assertFalse(File(ReleaseStore.releasesRoot(app), "../1.1.0.staging").exists())
    }

    @Test
    fun `staging a version that already exists is refused`() {
        val root = root()
        val app = layout(root)
        val existing = ReleaseStore.releaseDir(app, "1.1.0")
        assertTrue(existing.mkdirs())

        assertEquals(
            ReleaseStore.Codes.VERSION_EXISTS,
            code(stage(app, archive = zip("server.js" to "x")))
        )
        assertTrue("the stored release is not touched", existing.isDirectory)
    }

    @Test
    fun `an interrupted unpack does not survive the next stage`() {
        val root = root()
        val app = layout(root)
        val stale = ReleaseStore.unpackingDir(app, "1.1.0")
        assertTrue(stale.mkdirs())
        File(stale, "half-written.js").writeText("torn")

        stage(app, archive = zip("server.js" to "x"))

        val staging = ReleaseStore.stagingDir(app, "1.1.0")
        assertTrue(File(staging, "server.js").isFile)
        assertFalse("the torn tree is not merged into the candidate", File(staging, "half-written.js").exists())
    }

    @Test
    fun `a refused stage leaves nothing a deploy could pick up`() {
        val root = root()
        val app = layout(root)

        val refused = listOf(
            stage(app, archive = zip("../x" to "x")),
            stage(app, archive = "nope".toByteArray()),
            stage(app, archive = zip("readme.txt" to "x")),
            stage(app, archive = zip("server.js" to "0123456789"), maxBytes = 4)
        )

        for (result in refused) assertTrue("$result", result is LocalSource.Result.Refused)
        assertFalse(ReleaseStore.stagingDir(app, "1.1.0").exists())
        assertFalse(ReleaseStore.unpackingDir(app, "1.1.0").exists())
    }

    // ------------------------------------------------------------------- names

    @Test
    fun `the drop-box accepts a bare zip name and nothing else`() {
        assertEquals("app.zip", LocalSource.safeName("app.zip"))
        assertEquals("app.zip", LocalSource.safeName("  app.zip  "))
        assertNull(LocalSource.safeName(""))
        assertNull(LocalSource.safeName("   "))
        assertNull(LocalSource.safeName("../app.zip"))
        assertNull(LocalSource.safeName("a/app.zip"))
        assertNull(LocalSource.safeName("a\\app.zip"))
        assertNull(LocalSource.safeName("C:app.zip"))
        assertNull(LocalSource.safeName(".hidden.zip"))
        assertNull(LocalSource.safeName(".."))
        assertNull(LocalSource.safeName("."))
    }

    // ------------------------------------------------------- picker (API 14, D145)

    @Test
    fun `a stream is closed even when the version alone refuses the stage`() {
        val root = root()
        val app = layout(root)
        // A version that already exists: the refusal is decided before unpacking.
        assertTrue(ReleaseStore.releaseDir(app, "1.0.0").mkdirs())

        fun tracked(): Pair<java.io.InputStream, java.util.concurrent.atomic.AtomicBoolean> {
            val closed = java.util.concurrent.atomic.AtomicBoolean(false)
            val input = object : java.io.InputStream() {
                override fun read(): Int = -1
                override fun close() {
                    closed.set(true)
                }
            }
            return input to closed
        }

        // Every one of these returns before a byte is read: the refusal is about
        // the request, not the archive. The caller's stream must still come back
        // closed, or a refused pick leaks a descriptor per attempt.
        val cases = listOf(
            Triple("../bad", 1_000_000_000L, ReleaseStore.Codes.BAD_VERSION),
            Triple("1.0.0", 1_000_000_000L, ReleaseStore.Codes.VERSION_EXISTS),
            Triple("1.1.0", 1L, LocalSource.Codes.INSUFFICIENT_SPACE)
        )
        for ((version, free, expected) in cases) {
            val (input, closed) = tracked()
            val result = LocalSource.stage(app, version, "server.js", input, freeBytes = { free })
            assertEquals(expected, (result as LocalSource.Result.Refused).code)
            assertTrue("$version left the caller's stream open", closed.get())
        }
    }

    @Test
    fun `a log label is one printable line and never empty`() {
        assertEquals("wallet.zip", LocalSource.label("wallet.zip"))
        assertEquals("wallet.zip", LocalSource.label("  wallet.zip  "))
        assertEquals("archive", LocalSource.label(null))
        assertEquals("archive", LocalSource.label(""))
        assertEquals("a?b", LocalSource.label("a\nb"))
        assertEquals("a?b", LocalSource.label("a\u0000b"))
        assertEquals("../app.zip", LocalSource.label("../app.zip"))
        assertEquals(LocalSource.MAX_LABEL, LocalSource.label("x".repeat(200)).length)
    }
}

// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import app.grom.server.apps.source.HttpSource
import app.grom.server.apps.source.LocalSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The manager's half of the ZIP source (T-12): the drop-box, the name check and
 * the one `deployLock` it shares with the transaction.
 *
 * The unpacking itself is `LocalSourceTest`; what is asserted here is that the
 * manager only ever reads a bare file name out of its own drop-box, and that a
 * stage leaves exactly the tree `deploy` consumes. `AppDeployManagerTest` covers
 * the join — a candidate that arrived as a zip and was then deployed.
 */
class AppStageManagerTest {

    private fun root(): File = Files.createTempDirectory("grom-stage-mgr").toFile()

    private fun spec() = AppSpec(
        id = "wallet-api",
        title = "Wallet",
        entry = "server.js",
        healthPath = "/healthz"
    )

    private fun manager(
        root: File,
        opener: HttpSource.Opener = HttpSource.defaultOpener
    ): AndroidAppManager {
        val registry = AppRegistry(File(root, AppRegistry.FILE_NAME), null)
        assertTrue(registry.upsert(spec()) is SpecResult.Ok)
        AppLayout(root, spec().id).ensure()
        return AndroidAppManager(
            rootDir = root,
            registry = registry,
            backupRoot = File(root, "app-backups"),
            runtime = AppLauncher.Runtime(binary = File(root, "no-runtime")),
            urlOpener = opener
        )
    }

    private fun drop(root: File, name: String, vararg entries: Pair<String, String>): File {
        val dir = File(root, LocalSource.INCOMING)
        assertTrue(dir.isDirectory || dir.mkdirs())
        val target = File(dir, name)
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { out ->
            for ((entry, content) in entries) {
                out.putNextEntry(ZipEntry(entry))
                out.write(content.toByteArray())
                out.closeEntry()
            }
        }
        target.writeBytes(bytes.toByteArray())
        return target
    }

    private fun code(result: Map<String, Any?>): String = result["code"] as? String ?: ""

    @Test
    fun `an unknown program is refused before the drop-box is touched`() {
        val root = root()
        val manager = manager(root)
        try {
            assertEquals("UNKNOWN_APP", code(manager.stage("nobody", "1.1.0", "app.zip")))
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `a zip name that is a path is refused`() {
        val root = root()
        val manager = manager(root)
        try {
            // A file outside the drop-box that a traversal would reach.
            val outside = File(root, "app.zip")
            outside.writeBytes(ByteArray(4))

            for (name in listOf("../app.zip", "a/app.zip", "C:app.zip", ".app.zip", "..")) {
                assertEquals(name, LocalSource.Codes.UNSAFE_NAME, code(manager.stage("wallet-api", "1.1.0", name)))
            }
            assertFalse(
                "the traversal never became a staging tree",
                ReleaseStore.stagingDir(AppLayout(root, "wallet-api"), "1.1.0").exists()
            )
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `a missing archive in the drop-box is a named refusal`() {
        val root = root()
        val manager = manager(root)
        try {
            assertEquals(
                LocalSource.Codes.ARCHIVE_MISSING,
                code(manager.stage("wallet-api", "1.1.0", "absent.zip"))
            )
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `a dropped zip becomes the tree deploy reads`() {
        val root = root()
        val manager = manager(root)
        try {
            drop(root, "wallet.zip", "wallet/server.js" to "// staged", "wallet/package.json" to "{}")

            val result = manager.stage("wallet-api", "1.1.0", "wallet.zip")

            assertEquals("stage should succeed: $result", true, result["ok"])
            assertEquals("1.1.0", result["version"])
            assertEquals("wallet.zip", result["zip"])
            assertEquals("server.js", result["entry"])

            val staging = ReleaseStore.stagingDir(AppLayout(root, "wallet-api"), "1.1.0")
            assertTrue("the deploy reads this directory", staging.isDirectory)
            assertEquals("// staged", File(staging, "server.js").readText())
            assertTrue(File(staging, "package.json").isFile)
            // A refusal-free stage leaves no unpacking tree behind.
            assertFalse(ReleaseStore.unpackingDir(AppLayout(root, "wallet-api"), "1.1.0").exists())
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `a refused archive leaves no staging tree for a deploy to pick up`() {
        val root = root()
        val manager = manager(root)
        try {
            drop(root, "broken.zip", "../evil.js" to "x", "server.js" to "x")

            val result = manager.stage("wallet-api", "1.1.0", "broken.zip")

            assertEquals(false, result["ok"])
            assertEquals(LocalSource.Codes.UNSAFE_ENTRY, code(result))
            assertFalse(ReleaseStore.stagingDir(AppLayout(root, "wallet-api"), "1.1.0").exists())
        } finally {
            manager.shutdown()
        }
    }

    // ------------------------------------------------------- picker (API 14, D145)

    /** A ZIP as a stream, the way the system picker hands one over. */
    private fun zipStream(vararg entries: Pair<String, String>): java.io.InputStream {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { out ->
            for ((entry, content) in entries) {
                out.putNextEntry(ZipEntry(entry))
                out.write(content.toByteArray())
                out.closeEntry()
            }
        }
        return java.io.ByteArrayInputStream(bytes.toByteArray())
    }

    @Test
    fun `a picked stream becomes the same tree the drop-box produces`() {
        val root = root()
        val manager = manager(root)
        try {
            val result = manager.stageStream(
                "wallet-api",
                "1.2.0",
                "wallet-1.2.0.zip",
                zipStream("wallet/server.js" to "// picked", "wallet/package.json" to "{}")
            )

            assertEquals("stage should succeed: $result", true, result["ok"])
            assertEquals("1.2.0", result["version"])
            // The label is a log word, not a path, and it is reported unchanged
            // when it is already one printable token.
            assertEquals("wallet-1.2.0.zip", result["zip"])

            val staging = ReleaseStore.stagingDir(AppLayout(root, "wallet-api"), "1.2.0")
            assertTrue("the deploy reads this directory", staging.isDirectory)
            assertEquals("// picked", File(staging, "server.js").readText())
            assertFalse(ReleaseStore.unpackingDir(AppLayout(root, "wallet-api"), "1.2.0").exists())
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `a picked stream for an unknown program is refused before it is read`() {
        val root = root()
        val manager = manager(root)
        try {
            val closed = java.util.concurrent.atomic.AtomicBoolean(false)
            val input = object : java.io.InputStream() {
                override fun read(): Int = -1
                override fun close() {
                    closed.set(true)
                }
            }
            val result = manager.stageStream("nobody", "1.2.0", "x.zip", input)
            assertEquals("UNKNOWN_APP", code(result))
            assertFalse("nothing was written for a program that does not exist", closed.get())
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `a label that is a path cannot leave the log line`() {
        val root = root()
        val manager = manager(root)
        try {
            val result = manager.stageStream(
                "wallet-api",
                "1.3.0",
                "../../etc/passwd\nforged",
                zipStream("server.js" to "// ok")
            )
            assertEquals("stage should still succeed: $result", true, result["ok"])
            val label = result["zip"] as String
            assertFalse("a label must not carry a newline", label.contains('\n'))
            assertFalse("a label is not a file name in the drop-box", File(File(root, LocalSource.INCOMING), label).exists())
        } finally {
            manager.shutdown()
        }
    }

    // --------------------------------------------------- https source (T-13)

    /** The smallest connection a test can drive; the body is the archive. */
    private fun connection(body: java.io.InputStream): HttpURLConnection =
        object : HttpURLConnection(URL("https://example.test/wallet.zip")) {
            override fun connect() {}
            override fun disconnect() {}
            override fun usingProxy(): Boolean = false
            override fun getResponseCode(): Int = 200
            override fun getInputStream(): java.io.InputStream = body
            override fun getContentLengthLong(): Long = -1L
        }

    @Test
    fun `a url stage becomes the tree deploy reads`() {
        val root = root()
        val manager = manager(
            root,
            HttpSource.Opener { connection(zipStream("wallet/server.js" to "// fetched")) }
        )
        try {
            val result = manager.stageUrl(
                "wallet-api",
                "1.4.0",
                "https://example.test/wallet-1.4.0.zip?token=s3cret"
            )

            assertEquals("stage should succeed: $result", true, result["ok"])
            assertEquals("1.4.0", result["version"])
            // The label is the host: a URL can carry a credential and this
            // value reaches the program's log and the audit line.
            assertEquals("example.test", result["zip"])
            assertFalse((result["zip"] as String).contains("s3cret"))

            val staging = ReleaseStore.stagingDir(AppLayout(root, "wallet-api"), "1.4.0")
            assertTrue("the deploy reads this directory", staging.isDirectory)
            assertEquals("// fetched", File(staging, "server.js").readText())
            assertFalse(ReleaseStore.unpackingDir(AppLayout(root, "wallet-api"), "1.4.0").exists())
        } finally {
            manager.shutdown()
        }
    }

    @Test
    fun `a url stage for an unknown program opens nothing`() {
        val root = root()
        val opened = AtomicBoolean(false)
        val manager = manager(
            root,
            HttpSource.Opener {
                opened.set(true)
                connection(zipStream("server.js" to "// fetched"))
            }
        )
        try {
            assertEquals("UNKNOWN_APP", code(manager.stageUrl("nobody", "1.4.0", "https://example.test/x.zip")))
            assertFalse("nothing may be fetched for a program that does not exist", opened.get())
        } finally {
            manager.shutdown()
        }
    }
}

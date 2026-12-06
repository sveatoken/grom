// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps.source

import app.grom.server.apps.AppLayout
import app.grom.server.apps.ReleaseStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * The HTTPS source (T-13, D146).
 *
 * An archive is untrusted input whatever road it took to arrive, so the
 * archive rules are [LocalSourceTest]'s and are not repeated here. What this
 * class owns is the transport's policy: **HTTPS only**, **no redirects**, a
 * **cap on the download**, and a failure that keeps its own code instead of
 * becoming "the archive was unreadable". Every one of those is asserted against
 * an injected [HttpSource.Opener], so a test never needs a TLS listener and the
 * rule is still a property of this class (D30).
 */
class HttpSourceTest {

    private fun root(): File = Files.createTempDirectory("grom-http").toFile()

    private fun layout(root: File) = AppLayout(root, "wallet-api").also { it.ensure() }

    private fun zip(entry: String, content: ByteArray): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { out ->
            out.putNextEntry(ZipEntry(entry))
            out.write(content)
            out.closeEntry()
        }
        return bytes.toByteArray()
    }

    /** Incompressible bytes, so the archive itself is genuinely over a small cap. */
    private fun noise(size: Int): ByteArray {
        val bytes = ByteArray(size)
        Random(42).nextBytes(bytes)
        return bytes
    }

    private fun stage(
        layout: AppLayout,
        url: String = "https://example.test/wallet-1.2.3.zip",
        body: InputStream = ByteArrayTracked(ByteArray(0)),
        status: Int = 200,
        declaredLength: Long = -1L,
        maxArchiveBytes: Long = HttpSource.MAX_ARCHIVE_BYTES,
        opener: HttpSource.Opener? = null
    ) = HttpSource.stage(
        layout = layout,
        version = "1.2.3",
        entry = "server.js",
        url = url,
        opener = opener ?: HttpSource.Opener {
            FakeConnection(status = status, body = body, declaredLength = declaredLength)
        },
        maxArchiveBytes = maxArchiveBytes,
        freeBytes = { 1_000_000_000L }
    )

    private fun code(result: LocalSource.Result): String =
        (result as? LocalSource.Result.Refused)?.code ?: "OK"

    // ------------------------------------------------------------ url policy

    @Test
    fun `a plain http url is refused before a socket is opened`() {
        val opened = AtomicBoolean(false)
        val result = stage(
            layout = layout(root()),
            url = "http://example.test/wallet.zip",
            opener = HttpSource.Opener {
                opened.set(true)
                FakeConnection(200, ByteArrayTracked(ByteArray(0)))
            }
        )
        assertEquals(HttpSource.Codes.INSECURE, code(result))
        assertFalse("an insecure url must never reach a connection", opened.get())
    }

    @Test
    fun `a url without a host is not one this source opens`() {
        assertEquals(HttpSource.Codes.URL_INVALID, HttpSource.checkUrl("https://"))
        assertEquals(HttpSource.Codes.URL_INVALID, HttpSource.checkUrl("not a url"))
        assertEquals(HttpSource.Codes.URL_INVALID, HttpSource.checkUrl(""))
        assertNull(HttpSource.checkUrl("https://example.test/wallet.zip"))
    }

    @Test
    fun `a url that carries a credential is refused`() {
        assertEquals(
            HttpSource.Codes.URL_INVALID,
            HttpSource.checkUrl("https://user:secret@example.test/wallet.zip")
        )
    }

    @Test
    fun `a scheme is matched without regard to case`() {
        assertNull(HttpSource.checkUrl("HTTPS://example.test/wallet.zip"))
    }

    @Test
    fun `a label is the host and never the url`() {
        val label = HttpSource.label("https://example.test/wallet.zip?token=s3cret")
        assertEquals("example.test", label)
        assertFalse(label.contains("s3cret"))
        assertEquals(HttpSource.DEFAULT_LABEL, HttpSource.label("not a url"))
    }

    // ------------------------------------------------------- transport policy

    @Test
    fun `a redirect is refused and never followed`() {
        val result = stage(layout(root()), status = 302)
        assertEquals(HttpSource.Codes.REDIRECT, code(result))
    }

    @Test
    fun `a status that is not two hundred is one stable code`() {
        assertEquals(HttpSource.Codes.STATUS, code(stage(layout(root()), status = 404)))
        assertEquals(HttpSource.Codes.STATUS, code(stage(layout(root()), status = 204)))
    }

    @Test
    fun `a declared length over the cap is refused before the body is read`() {
        val body = ByteArrayTracked(zip("server.js", "ok".toByteArray()))
        val result = stage(
            layout(root()),
            body = body,
            declaredLength = 10_000,
            maxArchiveBytes = 1_000
        )
        assertEquals(HttpSource.Codes.TOO_LARGE, code(result))
        assertEquals("the body must not be read once the header is over the cap", 0, body.readBytes)
    }

    @Test
    fun `a body larger than the cap is stopped while it is read`() {
        val root = root()
        val layout = layout(root)
        val archive = zip("server.js", noise(8_192))
        val result = stage(
            layout = layout,
            body = ByteArrayTracked(archive),
            maxArchiveBytes = 1_024
        )
        assertEquals(HttpSource.Codes.TOO_LARGE, code(result))
        assertFalse(
            "a refused download must leave no candidate",
            ReleaseStore.stagingDir(layout, "1.2.3").exists()
        )
    }

    @Test
    fun `a network failure while reading keeps its own code`() {
        val result = stage(
            layout(root()),
            body = ByteArrayTracked(zip("server.js", "ok".toByteArray()), failAfter = 8)
        )
        assertEquals(HttpSource.Codes.FAILED, code(result))
    }

    @Test
    fun `a connection failure is one stable code`() {
        val result = stage(
            layout(root()),
            opener = HttpSource.Opener { throw IOException("no route") }
        )
        assertEquals(HttpSource.Codes.FAILED, code(result))
    }

    @Test
    fun `a body that is not an archive is refused by the archive rules`() {
        val result = stage(
            layout(root()),
            body = ByteArrayTracked("<html>not a zip</html>".toByteArray())
        )
        assertEquals(LocalSource.Codes.NOT_A_ZIP, code(result))
    }

    // -------------------------------------------------------------- happy path

    @Test
    fun `a valid archive becomes the staging tree a deploy reads`() {
        val root = root()
        val layout = layout(root)
        val result = stage(
            layout = layout,
            body = ByteArrayTracked(zip("server.js", "console.log('ok')".toByteArray()))
        )
        assertTrue(result is LocalSource.Result.Ok)
        val ok = result as LocalSource.Result.Ok
        assertEquals("1.2.3", ok.version)
        assertEquals(1, ok.files)
        assertEquals("console.log('ok')", File(ReleaseStore.stagingDir(layout, "1.2.3"), "server.js").readText())
        assertFalse(
            "the unpacking directory is consumed by the rename",
            ReleaseStore.unpackingDir(layout, "1.2.3").exists()
        )
    }

    @Test
    fun `the version is checked before the connection is opened`() {
        val opened = AtomicBoolean(false)
        val result = HttpSource.stage(
            layout = layout(root()),
            version = "1.2",
            entry = "server.js",
            url = "https://example.test/wallet.zip",
            opener = HttpSource.Opener {
                opened.set(true)
                FakeConnection(200, ByteArrayTracked(ByteArray(0)))
            }
        )
        assertEquals(ReleaseStore.Codes.BAD_VERSION, code(result))
        assertFalse(opened.get())
    }

    // --------------------------------------------------------------- fixtures

    /** Bytes with a read counter, and an optional failure point. */
    private class ByteArrayTracked(
        private val body: ByteArray,
        private val failAfter: Int = -1
    ) : InputStream() {

        var readBytes: Int = 0
            private set

        private var position: Int = 0

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (failAfter >= 0 && position >= failAfter) throw IOException("connection reset")
            if (position >= body.size) return -1
            // A failing stream must fail on a later call, not by handing back
            // the whole body in one read: the archive reader asks for a buffer.
            val available = if (failAfter >= 0) failAfter - position else body.size - position
            val n = minOf(len, body.size - position, available)
            System.arraycopy(body, position, b, off, n)
            position += n
            readBytes += n
            return n
        }

        override fun close() {}
    }

    /**
     * The smallest `HttpURLConnection` a test can drive.
     *
     * `HttpURLConnection` is abstract but has a protected constructor, so the
     * exact class the production opener returns is the one exercised here —
     * only the socket is missing.
     */
    private class FakeConnection(
        private val status: Int,
        private val body: InputStream,
        private val declaredLength: Long = -1L
    ) : HttpURLConnection(URL("https://example.test/app.zip")) {

        override fun connect() {}

        override fun disconnect() {}

        override fun usingProxy(): Boolean = false

        override fun getResponseCode(): Int = status

        override fun getInputStream(): InputStream = body

        override fun getContentLengthLong(): Long = declaredLength
    }
}

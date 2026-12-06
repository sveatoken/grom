// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps.source

import app.grom.server.apps.AppLayout
import app.grom.server.apps.ReleaseStore
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.net.URL

/**
 * The candidate a deploy installs, fetched over HTTPS from a URL the operator
 * names (T-13, master plan §G.4).
 *
 * This is the second producer of `releases/<version>.staging/`: where
 * [LocalSource] reads a ZIP the operator dropped on the device, this object
 * opens one HTTPS URL and hands the body to the **same** [LocalSource.stage].
 * Every rule D144 established is inherited rather than re-implemented — the
 * per-segment name checks, the ceilings counted on bytes **written**, the disk
 * margin, and the one `renameTo` that turns `<version>.unpacking` into
 * `<version>.staging`. The only new decisions are the transport's.
 *
 * **HTTPS only.** A plain `http://` URL is refused with
 * [Codes.INSECURE] before a socket is opened. The archive becomes code the
 * launcher may run, and a phone that fetches it over cleartext is a phone whose
 * deploy can be rewritten in transit. There is no "allow insecure" flag: an
 * operator who needs a local file has [LocalSource] and the picker.
 *
 * **No redirects.** A `3xx` is [Codes.REDIRECT], never followed. The URL may
 * carry a signed query string that the server's `Location` would otherwise send
 * to a host the operator did not choose, and a redirect chain makes "what this
 * deploy fetched" impossible to name.
 *
 * **A hard cap on the archive itself.** A decompression bomb is caught by
 * [LocalSource] on the bytes **written**; this class also caps the bytes
 * **downloaded**, because a server that never stops sending would otherwise
 * fill the disk before a single entry was unpacked. The declared
 * `Content-Length` is checked first when it is present, and the stream is
 * counted as it is read either way.
 *
 * **Failures never name the URL.** A URL can carry a credential in its query
 * string, and an exception message may be logged or surfaced over the API, so
 * every refusal is a stable code and the caller gets a host-only label for the
 * log. The manager builds that label; this class never puts the URL in a
 * message.
 *
 * **The connection is closed on every path**, including the refusals decided
 * before a byte is read, by the `finally` around [LocalSource.stage]. The
 * stream itself is closed by [LocalSource.stage], which owns it from the moment
 * it is handed over.
 *
 * This class is pure Kotlin over `java.io`/`java.net`, so every rule above is
 * asserted on the JVM (`HttpSourceTest`, D30) with an injected [Opener]; the
 * one thing a test cannot honestly exercise is a real TLS handshake, and the
 * default opener is deliberately the platform's own `HttpsURLConnection`.
 */
object HttpSource {

    /** The same ceiling [LocalSource] enforces on the unpacked tree. */
    const val MAX_ARCHIVE_BYTES: Long = ReleaseStore.MAX_BYTES

    /** A URL longer than this is not one an operator meant to type. */
    const val MAX_URL_LENGTH: Int = 2_048

    const val CONNECT_TIMEOUT_MS: Int = 10_000
    const val READ_TIMEOUT_MS: Int = 30_000

    /** The only scheme this source opens. */
    const val SCHEME: String = "https"

    /** What a fetched archive is called when the URL has no usable host. */
    const val DEFAULT_LABEL: String = "url"

    /** A download that produced no answer is one failure, not a slow success. */
    private const val HTTP_OK = 200
    private const val HTTP_REDIRECT_MIN = 300
    private const val HTTP_REDIRECT_MAX = 399

    private const val TOO_LARGE_MESSAGE = "archive exceeds the download cap"

    /** Stable refusal codes (S2-R030: a code, never a sentence). */
    object Codes {
        const val URL_INVALID = "STAGE_URL_INVALID"
        const val INSECURE = "STAGE_URL_INSECURE"
        const val REDIRECT = "STAGE_HTTP_REDIRECT"
        const val STATUS = "STAGE_HTTP_STATUS"
        const val TOO_LARGE = "STAGE_HTTP_TOO_LARGE"
        const val FAILED = "STAGE_HTTP_FAILED"
    }

    /**
     * The seam a test replaces so no TLS listener is needed.
     *
     * The default is the platform's own connection: this object adds no
     * dependency and no HTTP implementation of its own.
     */
    fun interface Opener {
        fun open(url: String): HttpURLConnection
    }

    val defaultOpener: Opener = Opener { url ->
        URL(url).openConnection() as HttpURLConnection
    }

    /**
     * The host part of [url], or [DEFAULT_LABEL].
     *
     * This is the **only** value derived from a URL that may reach a log line:
     * a path or a query can carry a credential, and a host cannot. A URL that
     * does not parse gets the generic label rather than an exception.
     */
    fun label(url: String): String {
        val host = runCatching { URI(url).host }.getOrNull()
        return if (host.isNullOrBlank()) DEFAULT_LABEL else LocalSource.label(host)
    }

    /**
     * Fetches [url] and unpacks it into `releases/<version>.staging/`, or
     * refuses with a stable code. See [LocalSource.stage] for the tree rules.
     *
     * The optional [opener] and [freeBytes] are injected for the same reason
     * [LocalSource.stage] injects them: a test proves the ceiling and the
     * transport rules without a network or a full disk.
     */
    fun stage(
        layout: AppLayout,
        version: String,
        entry: String,
        url: String,
        opener: Opener = defaultOpener,
        maxArchiveBytes: Long = MAX_ARCHIVE_BYTES,
        connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        freeBytes: () -> Long = { runCatching { layout.home.usableSpace }.getOrDefault(0L) },
        maxFiles: Int = LocalSource.MAX_FILES,
        maxBytes: Long = LocalSource.MAX_BYTES,
        diskMargin: Long = LocalSource.DISK_MARGIN_BYTES
    ): LocalSource.Result {
        val invalid = checkUrl(url)
        if (invalid != null) return LocalSource.Result.Refused(invalid)
        // The archive's own grammar is checked before the network is touched:
        // there is no reason to open a connection for a version the store will
        // refuse a moment later. `LocalSource` checks it again under the deploy
        // lock, which is the check that actually guards the directory.
        if (!ReleaseStore.isValidVersion(version)) {
            return LocalSource.Result.Refused(ReleaseStore.Codes.BAD_VERSION)
        }

        val connection = try {
            opener.open(url)
        } catch (_: IOException) {
            return LocalSource.Result.Refused(Codes.FAILED)
        } catch (_: ClassCastException) {
            return LocalSource.Result.Refused(Codes.FAILED)
        }

        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept", "application/zip, application/octet-stream")

            val status = try {
                connection.responseCode
            } catch (_: IOException) {
                return LocalSource.Result.Refused(Codes.FAILED)
            }
            if (status in HTTP_REDIRECT_MIN..HTTP_REDIRECT_MAX) {
                return LocalSource.Result.Refused(Codes.REDIRECT)
            }
            if (status != HTTP_OK) {
                return LocalSource.Result.Refused(Codes.STATUS)
            }

            // A declared length over the cap is refused before the body is
            // read; a missing or lying header is caught by the counter below.
            val declared = runCatching { connection.contentLengthLong }.getOrDefault(-1L)
            if (declared > maxArchiveBytes) {
                return LocalSource.Result.Refused(Codes.TOO_LARGE)
            }

            val tracker = Tracker()
            val body = try {
                connection.inputStream
            } catch (_: IOException) {
                return LocalSource.Result.Refused(Codes.FAILED)
            }
            val stream = BoundedArchiveStream(body, maxArchiveBytes, tracker)

            val result = LocalSource.stage(
                layout = layout,
                version = version,
                entry = entry,
                input = stream,
                freeBytes = freeBytes,
                maxFiles = maxFiles,
                maxBytes = maxBytes,
                diskMargin = diskMargin
            )

            // A read failure is reported as an unpacking problem by
            // `LocalSource`, because it cannot know where the bytes came from
            // (and a `ZipException` may wrap the very `IOException` we raised).
            // The tracker does know, so it is the authority: a transport that
            // broke keeps its own code even when the archive layer has already
            // turned the failure into "not a zip".
            if (tracker.tooLarge) return LocalSource.Result.Refused(Codes.TOO_LARGE)
            if (tracker.failed) return LocalSource.Result.Refused(Codes.FAILED)
            return result
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    /**
     * The refusal a URL deserves before any connection is opened, or null.
     *
     * Kept separate from [stage] so the rule "an insecure URL never reaches a
     * socket" is one function a test can call, and so the same check can be
     * shared by the screen without copying it.
     */
    fun checkUrl(url: String): String? {
        val raw = url.trim()
        if (raw.isEmpty() || raw.length > MAX_URL_LENGTH) return Codes.URL_INVALID
        val uri = try {
            URI(raw)
        } catch (_: URISyntaxException) {
            return Codes.URL_INVALID
        }
        if (!uri.scheme.equals(SCHEME, ignoreCase = true)) {
            // `http://` is a deliberate, separate answer: the operator used the
            // right shape and the wrong scheme, and the repair is a different
            // one than "that is not a URL".
            return if (uri.scheme.equals("http", ignoreCase = true)) Codes.INSECURE else Codes.URL_INVALID
        }
        if (uri.host.isNullOrBlank()) return Codes.URL_INVALID
        // A credential in the authority would be replayed to the host and can
        // reach a log or an exception; the operator cannot configure one and it
        // is not needed, so it is refused rather than stripped silently.
        if (!uri.userInfo.isNullOrEmpty()) return Codes.URL_INVALID
        return null
    }

    // ----------------------------------------------------------------- internals

    /** What the stream saw, so a transport failure keeps a transport code. */
    private class Tracker {
        @Volatile
        var failed: Boolean = false

        @Volatile
        var tooLarge: Boolean = false
    }

    /**
     * Counts downloaded bytes and refuses past the cap.
     *
     * Counted as they are read rather than trusted from a header: a server can
     * declare `Content-Length: 1` and send a gigabyte, which is exactly the
     * shape of the attack the cap exists for.
     */
    private class BoundedArchiveStream(
        private val input: InputStream,
        private val maxBytes: Long,
        private val tracker: Tracker
    ) : InputStream() {

        private var read: Long = 0

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = try {
                input.read(b, off, len)
            } catch (e: IOException) {
                tracker.failed = true
                throw e
            }
            if (n > 0) {
                read += n
                if (read > maxBytes) {
                    tracker.tooLarge = true
                    throw IOException(TOO_LARGE_MESSAGE)
                }
            }
            return n
        }

        override fun close() {
            runCatching { input.close() }
        }

        override fun available(): Int = runCatching { input.available() }.getOrDefault(0)
    }
}

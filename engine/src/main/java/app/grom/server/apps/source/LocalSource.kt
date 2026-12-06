// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps.source

import app.grom.server.apps.AppCodes
import app.grom.server.apps.AppLayout
import app.grom.server.apps.ReleaseStore
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

/**
 * The candidate a deploy installs, taken from a ZIP archive the operator placed
 * on the device (T-12, master plan §G.4).
 *
 * The deploy transaction (T-11) reads `releases/<version>.staging/` and refuses
 * everything else; until this class existed nothing but a test or a hand-run
 * could put a tree there. This is the only producer: it unpacked an archive
 * into a directory that is a staging tree or nothing.
 *
 * **Why a ZIP and not a directory.** A single archive is one system-picker
 * result (`ACTION_GET_CONTENT` hands back one stream), one integrity unit and
 * one file to delete afterwards. A directory tree needs a recursive SAF walk
 * and a library for it (`androidx.documentfile`), and the repository has no
 * runtime dependency it does not ship in the APK. `java.util.zip` is in the
 * JDK and on Android, so this adds no dependency at all.
 *
 * **What it refuses, and why each refusal is a separate code.** An archive is
 * untrusted input:
 *
 *  - a name that is absolute, contains `..`, `.`, an empty segment, a NUL or a
 *    colon is `STAGE_UNSAFE_ENTRY`. A path is only ever built from segments
 *    this class has checked, so `../x` cannot read outside the program;
 *  - a stream that is not an archive is `STAGE_NOT_A_ZIP`, and one with no
 *    entries is `STAGE_EMPTY_ARCHIVE` — two different repairs;
 *  - more than [maxFiles] files or more than [maxBytes] written is
 *    `STAGE_TOO_LARGE`. The limit counts bytes **written**, never the size a
 *    header claims, because a header can lie and a decompression bomb is
 *    exactly what a lying header looks like;
 *  - less than [diskMargin] bytes left is `STAGE_INSUFFICIENT_SPACE`: the phone
 *    has to stay usable after the deploy (the same margin [ReleaseStore]
 *    applies to its own writes);
 *  - an archive whose entry point is not there is [AppCodes.ENTRY_MISSING] —
 *    the code a deploy already answers for the same defect, so the operator
 *    sees one word for one problem.
 *
 * **No symlink can be created.** `java.util.zip` does not expose the unix mode
 * bits, so this writer cannot make a link even if an archive stores one: every
 * entry becomes a regular file or a directory. A link entry therefore lands as
 * a small regular file holding the link's target, which [ReleaseStore.scan]
 * accepts as content and which cannot point anywhere.
 *
 * **The tree becomes a candidate in one step.** Everything is unpacked into
 * `releases/<version>.unpacking/`, and a single `renameTo` turns it into
 * `releases/<version>.staging/` only after the whole archive was read and the
 * entry point checked. A failure, or a process death, leaves a directory the
 * release list and the deploy ignore (`ReleaseStore.UNPACK_SUFFIX`), never a
 * half tree a deploy would start.
 *
 * **One convenience the operator does not have to arrange:** a folder is
 * usually zipped *with* its own name (`zip -r wallet.zip wallet/`), so a single
 * top-level directory that contains the entry point is unwrapped. The rule is
 * exact rather than clever: the entry point is missing at the root, there is
 * exactly one directory at the root, and the entry point is a file inside it.
 * Anything else is left as it is, and a wrong guess is answered by the entry
 * check rather than by a heuristic that moves code.
 *
 * This class is pure Kotlin over `java.io`/`java.util.zip` and touches no
 * Android type, so every rule above is asserted on the JVM (`LocalSourceTest`,
 * D30).
 */
object LocalSource {

    /** Where the operator drops an archive, relative to the apps root. */
    const val INCOMING: String = ".incoming"

    /** The same ceilings [ReleaseStore] enforces, so a source cannot outgrow it. */
    const val MAX_FILES: Int = ReleaseStore.MAX_FILES
    const val MAX_BYTES: Long = ReleaseStore.MAX_BYTES
    const val DISK_MARGIN_BYTES: Long = ReleaseStore.DISK_MARGIN_BYTES

    /** One read/write unit; large enough that a 20 000-file tree is not 20 000 syscalls. */
    const val BUFFER_BYTES: Int = 64 * 1024

    /** Longest label the log keeps; a longer name is cut, never used as a path. */
    const val MAX_LABEL: Int = 64

    /** What a label becomes when the supplied name has no printable character. */
    const val DEFAULT_LABEL: String = "archive"

    /** `PK\3\4`: a local file header, i.e. the stream starts an archive. */
    private const val LOCAL_HEADER: Int = 0x04034b50

    /** `PK\5\6`: the end-of-central-directory record, i.e. a valid empty archive. */
    private const val EMPTY_HEADER: Int = 0x06054b50

    /** Stable refusal codes (S2-R030: a code, never a sentence). */
    object Codes {
        const val NOT_A_ZIP = "STAGE_NOT_A_ZIP"
        const val EMPTY_ARCHIVE = "STAGE_EMPTY_ARCHIVE"
        const val UNSAFE_ENTRY = "STAGE_UNSAFE_ENTRY"
        const val UNSAFE_NAME = "STAGE_UNSAFE_NAME"
        const val ARCHIVE_MISSING = "STAGE_ARCHIVE_MISSING"
        const val TOO_LARGE = "STAGE_TOO_LARGE"
        const val INSUFFICIENT_SPACE = "STAGE_INSUFFICIENT_SPACE"
        const val UNREADABLE = "STAGE_UNREADABLE"
        const val DIRECTORY_FAILED = "STAGE_DIRECTORY_FAILED"

        /**
         * The picker (API 14) got something that is not a `content://` document,
         * or a provider that refused the read. A distinct code because the
         * repair is different: choose the file again, not re-zip it.
         */
        const val PICK_INVALID = "STAGE_PICK_INVALID"
    }

    sealed interface Result {
        /** [files] and [bytes] are what was actually **written**, not what a header claimed. */
        data class Ok(
            val version: String,
            val files: Int,
            val bytes: Long
        ) : Result

        data class Refused(val code: String) : Result
    }

    /**
     * A file name the drop-box accepts, or null.
     *
     * Only a bare name is allowed: no separator, no `..`, no leading dot (which
     * would reach the drop-box's own hidden siblings) and no NUL. Resolving
     * `File(incoming, name)` for something this function accepted cannot land
     * outside [INCOMING].
     */
    fun safeName(name: String): String? {
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.length > 255) return null
        if (trimmed.startsWith(".")) return null
        if (trimmed.contains('/') || trimmed.contains('\\') || trimmed.contains(':') || trimmed.contains('\u0000')) {
            return null
        }
        if (trimmed == "." || trimmed == "..") return null
        return trimmed
    }

    /**
     * A single-line label for a log line, from a name the caller supplied.
     *
     * The name comes from a system picker (`wallet-1.2.3.zip`) and is **never**
     * used to build a path: an archive that arrives as a stream (API 14) has no
     * location here. It still reaches the program's log and the audit line, so a
     * control character becomes `?` instead of starting a new line, and a name
     * with nothing printable in it becomes [DEFAULT_LABEL].
     *
     * A label that looks like a path is **not** refused: it cannot point at
     * anything, and refusing it would only make a correct stage fail over a
     * cosmetic name.
     */
    fun label(text: String?): String {
        val raw = text.orEmpty().trim()
        val out = StringBuilder(minOf(raw.length, MAX_LABEL))
        for (ch in raw) {
            if (out.length >= MAX_LABEL) break
            out.append(if (ch.code < 0x20 || ch.code == 0x7f) '?' else ch)
        }
        val cleaned = out.toString().trim()
        return if (cleaned.isEmpty()) DEFAULT_LABEL else cleaned
    }

    /**
     * Unpacks [input] into `releases/<version>.staging/`, or refuses.
     *
     * The stream is owned by this call and closed by it — **on every path**,
     * including the refusals that are decided before a byte is read (a bad
     * version, an existing version). Those used to return while the caller's
     * stream stayed open, which leaks one descriptor per refused request when
     * the archive arrives as a stream (API 14). [freeBytes] is injected
     * so the space rule is assertable without filling a disk, and
     * [maxFiles]/[maxBytes]/[diskMargin] are injected for the same reason: a
     * test proves the ceiling with a four-file archive instead of a 512 MB one.
     *
     * Nothing on disk changes unless the whole archive was read and its entry
     * point was found.
     */
    fun stage(
        layout: AppLayout,
        version: String,
        entry: String,
        input: InputStream,
        freeBytes: () -> Long = { runCatching { layout.home.usableSpace }.getOrDefault(0L) },
        maxFiles: Int = MAX_FILES,
        maxBytes: Long = MAX_BYTES,
        diskMargin: Long = DISK_MARGIN_BYTES
    ): Result = try {
        stageChecked(layout, version, entry, input, freeBytes, maxFiles, maxBytes, diskMargin)
    } finally {
        runCatching { input.close() }
    }

    /**
     * The body of [stage], without the closing of the stream.
     *
     * Split out so the `finally` above covers the early refusals too: the
     * version is checked before anything else, and a caller that handed over a
     * stream is entitled to get it back closed even when nothing was read.
     */
    private fun stageChecked(
        layout: AppLayout,
        version: String,
        entry: String,
        input: InputStream,
        freeBytes: () -> Long,
        maxFiles: Int,
        maxBytes: Long,
        diskMargin: Long
    ): Result {
        if (!ReleaseStore.isValidVersion(version)) {
            return Result.Refused(ReleaseStore.Codes.BAD_VERSION)
        }
        // Staging a version that already exists would make a deploy of it answer
        // RELEASE_EXISTS after two gates; say so before a byte is unpacked.
        if (ReleaseStore.releaseDir(layout, version).exists()) {
            return Result.Refused(ReleaseStore.Codes.VERSION_EXISTS)
        }
        val free = freeBytes()
        if (free > 0 && free <= diskMargin) {
            return Result.Refused(Codes.INSUFFICIENT_SPACE)
        }

        val root = ReleaseStore.releasesRoot(layout)
        if (!root.isDirectory && !root.mkdirs() && !root.isDirectory) {
            return Result.Refused(Codes.DIRECTORY_FAILED)
        }

        // A previous run that died mid-unpack is not a candidate and not an
        // input: it is replaced.
        val unpacking = ReleaseStore.unpackingDir(layout, version)
        unpacking.deleteRecursively()
        if (!unpacking.mkdirs()) return Result.Refused(Codes.DIRECTORY_FAILED)

        val extracted = extract(unpacking, input, freeBytes, maxFiles, maxBytes, diskMargin)

        if (extracted.problem != null) {
            unpacking.deleteRecursively()
            return Result.Refused(extracted.problem)
        }

        val flattenProblem = flatten(unpacking, entry)
        if (flattenProblem != null) {
            unpacking.deleteRecursively()
            return Result.Refused(flattenProblem)
        }
        if (!File(unpacking, entry).isFile) {
            unpacking.deleteRecursively()
            return Result.Refused(AppCodes.ENTRY_MISSING)
        }

        val staging = ReleaseStore.stagingDir(layout, version)
        // A staging tree of this version is a candidate a deploy may be about to
        // run; the manager serialises stage and deploy on one lock, so reaching
        // here means the tree is a leftover.
        staging.deleteRecursively()
        if (!unpacking.renameTo(staging)) {
            unpacking.deleteRecursively()
            return Result.Refused(ReleaseStore.Codes.RENAME_FAILED)
        }
        return Result.Ok(
            version = version,
            files = extracted.files,
            bytes = extracted.bytes
        )
    }

    // ----------------------------------------------------------------- internals

    private class Extraction(
        val files: Int,
        val bytes: Long,
        val problem: String? = null
    )

    /**
     * Reads the archive and writes only checked segments.
     *
     * A refusal after some files were written is safe: the caller deletes the
     * whole unpacking directory, and it was never visible as a staging tree.
     */
    private fun extract(
        into: File,
        input: InputStream,
        freeBytes: () -> Long,
        maxFiles: Int,
        maxBytes: Long,
        diskMargin: Long
    ): Extraction {
        val header = PushbackInputStream(BufferedInputStream(input, BUFFER_BYTES), 4)
        val magic = ByteArray(4)
        val read = try {
            var count = 0
            while (count < 4) {
                val n = header.read(magic, count, 4 - count)
                if (n < 0) break
                count += n
            }
            count
        } catch (e: IOException) {
            return Extraction(0, 0L, Codes.UNREADABLE)
        }
        if (read < 4) {
            header.unread(magic, 0, read)
            return Extraction(0, 0L, Codes.NOT_A_ZIP)
        }
        header.unread(magic, 0, 4)

        val first = (magic[0].toInt() and 0xff) or
            ((magic[1].toInt() and 0xff) shl 8) or
            ((magic[2].toInt() and 0xff) shl 16) or
            ((magic[3].toInt() and 0xff) shl 24)
        if (first == EMPTY_HEADER) return Extraction(0, 0L, Codes.EMPTY_ARCHIVE)
        if (first != LOCAL_HEADER) return Extraction(0, 0L, Codes.NOT_A_ZIP)

        var files = 0
        var entries = 0
        var bytes = 0L
        val buffer = ByteArray(BUFFER_BYTES)
        try {
            ZipInputStream(header, Charsets.UTF_8).use { zip ->
                while (true) {
                    val zipEntry = zip.nextEntry ?: break
                    entries += 1
                    val name = zipEntry.name
                    val path = safePath(name)
                        ?: return Extraction(files, bytes, Codes.UNSAFE_ENTRY)
                    if (path.isEmpty()) {
                        zip.closeEntry()
                        continue
                    }
                    val target = File(into, path)
                    if (zipEntry.isDirectory) {
                        if (!target.isDirectory && !target.mkdirs() && !target.isDirectory) {
                            return Extraction(files, bytes, Codes.DIRECTORY_FAILED)
                        }
                        zip.closeEntry()
                        continue
                    }
                    val parent = target.parentFile
                    if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                        return Extraction(files, bytes, Codes.DIRECTORY_FAILED)
                    }
                    files += 1
                    if (files > maxFiles) return Extraction(files, bytes, Codes.TOO_LARGE)
                    FileOutputStream(target).use { out ->
                        while (true) {
                            val n = zip.read(buffer)
                            if (n < 0) break
                            bytes += n
                            // The ceiling is on what is written, so a header that
                            // claims a small size cannot smuggle a bomb through.
                            if (bytes > maxBytes) return Extraction(files, bytes, Codes.TOO_LARGE)
                            val free = freeBytes()
                            if (free in 1..diskMargin) {
                                return Extraction(files, bytes, Codes.INSUFFICIENT_SPACE)
                            }
                            out.write(buffer, 0, n)
                        }
                    }
                    zip.closeEntry()
                }
            }
        } catch (e: ZipException) {
            return Extraction(files, bytes, Codes.NOT_A_ZIP)
        } catch (e: IOException) {
            return Extraction(files, bytes, Codes.UNREADABLE)
        }
        // An archive with directory entries but no files is not *empty*: it has
        // content and lacks a program. The entry check answers that, with the code
        // a deploy already uses, instead of calling it an empty archive.
        if (entries == 0) return Extraction(0, 0L, Codes.EMPTY_ARCHIVE)
        return Extraction(files, bytes)
    }

    /**
     * The relative path an entry may be written to, or null when it may not.
     *
     * An empty answer is the archive's own root entry and means "skip". Every
     * other reference is refused rather than normalised: a name that needs
     * rewriting is a name this class does not understand, and the operator gets
     * a code instead of a file in an unexpected place.
     */
    private fun safePath(name: String): String? {
        var normalised = name.replace('\\', '/')
        while (normalised.endsWith("/")) normalised = normalised.dropLast(1)
        if (normalised.isEmpty()) return ""
        if (normalised.startsWith("/")) return null
        for (segment in normalised.split('/')) {
            if (segment.isEmpty()) return null
            if (segment == "." || segment == "..") return null
            if (segment.contains(':') || segment.contains('\u0000')) return null
        }
        return normalised
    }

    /**
     * Removes the one directory an archive of a folder usually has.
     *
     * Answers null both when it did nothing and when it succeeded — the caller
     * decides from the entry point, so a heuristic can never be read as success.
     * It runs only when the entry point is missing at the root and present
     * exactly one level down, so a tree that is already correct is untouched.
     */
    private fun flatten(into: File, entry: String): String? {
        if (File(into, entry).isFile) return null
        val children = into.listFiles() ?: return Codes.UNREADABLE
        if (children.size != 1) return null
        val wrapper = children[0]
        if (!wrapper.isDirectory) return null
        if (!File(wrapper, entry).isFile) return null
        val inner = wrapper.listFiles() ?: return Codes.UNREADABLE
        for (child in inner) {
            if (File(into, child.name).exists()) return Codes.UNSAFE_ENTRY
        }
        for (child in inner) {
            if (!child.renameTo(File(into, child.name))) return Codes.UNREADABLE
        }
        if (!wrapper.delete()) return Codes.UNREADABLE
        return null
    }
}

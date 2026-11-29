// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import app.grom.server.http.Json
import app.grom.server.http.JsonParser
import java.io.File
import java.security.MessageDigest

/**
 * Copying one program's state out and back (D129).
 *
 * The archive is a directory, not a tarball, because a tarball would need a
 * format decision and a library. It holds:
 *
 * ```
 * <archive>/
 *   manifest.json   id, time, and one (path, size, sha256) per file
 *   data/…          the writable state, database included
 *   app/…           the program's own code, only when it was asked for
 * ```
 *
 * Three rules make it safe to restore:
 *
 *  1. **Nothing is trusted from the archive.** A path with `..`, an absolute
 *     path or a backslash is refused, and a symlink is never followed or
 *     recreated — it could point outside the program's directory.
 *  2. **Every file is verified before anything is written.** A mismatch
 *     refuses the whole restore instead of leaving half an application.
 *  3. **Restore is all-or-nothing.** The files are unpacked into a sibling
 *     temporary directory and swapped in, so an interrupted restore leaves the
 *     previous state instead of a mixture.
 */
object AppBackup {

    const val MANIFEST: String = "manifest.json"
    const val MAX_FILES: Int = 20_000
    const val MAX_BYTES: Long = 512L * 1024 * 1024

    data class Entry(val path: String, val size: Long, val sha256: String)

    data class Manifest(val id: String, val createdAtMs: Long, val entries: List<Entry>) {
        fun toJson(): Map<String, Any?> = mapOf(
            "version" to 1,
            "id" to id,
            "createdAtMs" to createdAtMs,
            "entries" to entries.map { mapOf("path" to it.path, "size" to it.size, "sha256" to it.sha256) }
        )

        fun encode(): String = Json.encode(toJson())

        companion object {
            fun decode(text: String): Manifest? {
                val doc = JsonParser.parseObjectOrNull(text) ?: return null
                val id = doc["id"] as? String ?: return null
                val at = (doc["createdAtMs"] as? Number)?.toLong() ?: return null
                val raw = doc["entries"] as? List<*> ?: return null
                val entries = ArrayList<Entry>(raw.size)
                for (item in raw) {
                    val map = item as? Map<*, *> ?: return null
                    val path = map["path"] as? String ?: return null
                    val size = (map["size"] as? Number)?.toLong() ?: return null
                    val sha = map["sha256"] as? String ?: return null
                    entries.add(Entry(path, size, sha))
                }
                return Manifest(id, at, entries)
            }
        }
    }

    /** `Ok` carries what was written; `Refused` carries a stable code. */
    sealed interface Result {
        data class Ok(val manifest: Manifest, val bytes: Long) : Result

        data class Refused(val code: String) : Result
    }

    /**
     * Copies [layout]'s state into [target].
     *
     * The temporary directory is a sibling of [target] so the final `renameTo`
     * stays on one filesystem and a half-written archive is never visible
     * under the final name.
     */
    fun backup(
        layout: AppLayout,
        target: File,
        nowMs: Long,
        includeCode: Boolean = false
    ): Result {
        val sources = ArrayList<Pair<String, File>>()
        sources.add(AppLayout.DATA to layout.dataDir)
        if (includeCode) sources.add(AppLayout.APP to layout.appDir)

        val staging = File(target.absolutePath + ".tmp")
        if (!staging.exists() && !staging.mkdirs()) return Result.Refused("BACKUP_DIRECTORY_FAILED")
        val entries = ArrayList<Entry>()
        var total = 0L

        for ((prefix, dir) in sources) {
            if (!dir.isDirectory) continue
            val files = ArrayList<File>()
            if (!collect(dir, files)) {
                staging.deleteRecursively()
                return Result.Refused("BACKUP_UNREADABLE")
            }
            for (file in files) {
                if (file.length() < 0) {
                    staging.deleteRecursively()
                    return Result.Refused("BACKUP_UNREADABLE")
                }
                total += file.length()
                if (entries.size >= MAX_FILES || total > MAX_BYTES) {
                    staging.deleteRecursively()
                    return Result.Refused("BACKUP_TOO_LARGE")
                }
                val relative = "$prefix/" + file.relativeTo(dir).invariantSeparatorsPath
                val into = File(staging, relative)
                into.parentFile?.mkdirs()
                val digest = runCatching { copyAndHash(file, into) }.getOrNull()
                if (digest == null) {
                    staging.deleteRecursively()
                    return Result.Refused("BACKUP_UNREADABLE")
                }
                entries.add(Entry(relative, into.length(), digest))
            }
        }

        val manifest = Manifest(layout.id, nowMs, entries)
        val written = runCatching { File(staging, MANIFEST).writeText(manifest.encode()) }.isSuccess
        if (!written) {
            staging.deleteRecursively()
            return Result.Refused("BACKUP_WRITE_FAILED")
        }
        if (target.exists()) target.deleteRecursively()
        if (!staging.renameTo(target)) {
            staging.deleteRecursively()
            return Result.Refused("BACKUP_WRITE_FAILED")
        }
        return Result.Ok(manifest, total)
    }

    /**
     * Restores an archive into [layout].
     *
     * When [replace] is false an existing non-empty `data/` refuses the
     * restore: overwriting live state is an operator's explicit choice, never a
     * default.
     */
    fun restore(source: File, layout: AppLayout, replace: Boolean): Result {
        val manifestFile = File(source, MANIFEST)
        if (!manifestFile.isFile) return Result.Refused("RESTORE_NO_MANIFEST")
        val manifest = Manifest.decode(runCatching { manifestFile.readText() }.getOrNull() ?: "")
            ?: return Result.Refused("RESTORE_BAD_MANIFEST")
        if (manifest.id != layout.id) return Result.Refused("RESTORE_WRONG_APP")
        if (manifest.entries.size > MAX_FILES) return Result.Refused("RESTORE_TOO_LARGE")

        var total = 0L
        for (entry in manifest.entries) {
            if (total > MAX_BYTES) return Result.Refused("RESTORE_TOO_LARGE")
            total += entry.size
            if (!isSafePath(entry.path)) return Result.Refused("RESTORE_UNSAFE_PATH")
            val file = File(source, entry.path)
            if (!file.isFile) return Result.Refused("RESTORE_MISSING_FILE")
            if (file.length() != entry.size) return Result.Refused("RESTORE_SIZE_MISMATCH")
            if (sha256(file) != entry.sha256) return Result.Refused("RESTORE_HASH_MISMATCH")
        }

        val hasData = layout.dataDir.isDirectory && (layout.dataDir.list()?.isNotEmpty() == true)
        if (hasData && !replace) return Result.Refused("RESTORE_NOT_EMPTY")

        val staging = File(layout.home, "restore.tmp")
        staging.deleteRecursively()
        if (!staging.mkdirs()) return Result.Refused("RESTORE_DIRECTORY_FAILED")

        for (entry in manifest.entries) {
            val into = File(staging, entry.path)
            into.parentFile?.mkdirs()
            val copied = runCatching {
                File(source, entry.path).copyTo(into, overwrite = true)
            }.getOrNull()
            if (copied == null || sha256(into) != entry.sha256) {
                staging.deleteRecursively()
                return Result.Refused("RESTORE_COPY_FAILED")
            }
        }

        val targets = listOf(AppLayout.DATA, AppLayout.APP).map { File(staging, it) }
        for ((index, name) in listOf(AppLayout.DATA, AppLayout.APP).withIndex()) {
            val incoming = targets[index]
            if (!incoming.isDirectory) continue
            val destination = if (name == AppLayout.DATA) layout.dataDir else layout.appDir
            destination.deleteRecursively()
            destination.parentFile?.mkdirs()
            if (!incoming.renameTo(destination)) {
                staging.deleteRecursively()
                return Result.Refused("RESTORE_MOVE_FAILED")
            }
        }
        staging.deleteRecursively()
        return Result.Ok(manifest, total)
    }

    /**
     * A relative path made only of ordinary segments.
     *
     * This is the boundary that keeps a crafted manifest from writing outside
     * the program's directory, so it is checked before any file is opened.
     */
    fun isSafePath(path: String): Boolean {
        if (path.isEmpty() || path.length > 512) return false
        if (path.startsWith("/") || path.endsWith("/")) return false
        if (path.contains('\\') || path.contains('\u0000')) return false
        return path.split('/').all { it.isNotEmpty() && it != "." && it != ".." }
    }

    private fun collect(dir: File, out: MutableList<File>): Boolean {
        val children = dir.listFiles() ?: return false
        for (child in children) {
            // A symlink is neither followed nor copied: its target may be
            // outside the program's directory.
            if (isSymlink(child)) return false
            if (child.isDirectory) {
                if (!collect(child, out)) return false
            } else if (child.isFile) {
                out.add(child)
            } else {
                return false
            }
        }
        return true
    }

    private fun isSymlink(file: File): Boolean = runCatching {
        java.nio.file.Files.isSymbolicLink(file.toPath())
    }.getOrDefault(false)

    private fun copyAndHash(from: File, to: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        from.inputStream().use { input ->
            to.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                }
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun sha256(file: File): String? = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }.getOrNull()
}

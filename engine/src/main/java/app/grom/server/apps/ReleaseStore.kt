// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import app.grom.server.http.Json
import app.grom.server.http.JsonParser
import java.io.File
import java.nio.file.Files

/**
 * Which versions of a program exist, and which one is live (T-03, master plan §G.5).
 *
 * The layout adds two things to [AppLayout]'s tree and touches nothing else:
 *
 * ```
 * files/grom/apps/<id>/
 *   app/                 the live copy the launcher runs (unchanged)
 *   releases/
 *     <version>/         a stored snapshot of some `app/`
 *     <version>.json     its metadata: proven, size, when
 *   current              one version, written last
 *   previous             one version, written last
 * ```
 *
 * Five rules are the whole design:
 *
 *  1. **A version is a grammar, not a path.** [VERSION_PATTERN] is checked
 *     before a single `File` is built from it, so `../x` is refused by shape
 *     rather than by luck.
 *  2. **Every write lands through a staging name and one `renameTo`.** A
 *     half-copied release is never visible under its final name, and a crash
 *     leaves the previous release current (§G.4).
 *  3. **`previous` is written before `current`.** If the process dies between
 *     the two, `current` still names the release that was running; the new one
 *     exists but is not live.
 *  4. **Retention never removes the current release, the previous release, or
 *     one that was never recorded as usable.** Bytes reclaimed are reported instead of
 *     assumed, because a phone has 32 GB and an operator deserves the number.
 *  5. **Rollback is a file operation, not a rebuild.** It materialises an
 *     existing `releases/<version>/` back into `app/` through the same staging
 *     rename and flips the two pointer files. No network, no compiler.
 *
 * What this class does **not** decide: whether a release is healthy. The deploy
 * pipeline (T-04/T-11) probes the candidate and then calls [commit] with
 * `proven = true`; the store records the verdict, it does not invent one.
 *
 * The class is pure Kotlin over `java.io`, so every rule above is asserted on
 * the JVM (`ReleaseStoreTest`) rather than on a phone (D30).
 */
object ReleaseStore {

    /** Where stored releases live, relative to one program's home. */
    const val RELEASES: String = "releases"

    /** The pointer that names the live version. Written last, always. */
    const val CURRENT: String = "current"

    /** The pointer that names the release a rollback would go to. */
    const val PREVIOUS: String = "previous"

    /** Metadata is a sibling of the release directory, never inside it. */
    const val META_SUFFIX: String = ".json"

    /** The name a release has while it is still being copied. */
    const val STAGING_SUFFIX: String = ".staging"

    /**
     * The name a release has while a source (T-12) is unpacking it.
     *
     * Deliberately not [STAGING_SUFFIX]: a staging tree is a candidate a deploy
     * may start, and a half-unpacked archive is not one. An extraction lands
     * here and becomes a staging tree with a single `renameTo`, so a crash in
     * the middle of an archive never leaves something a deploy would run.
     */
    const val UNPACK_SUFFIX: String = ".unpacking"

    /** The name `app/` is parked under for the length of one swap. */
    const val SWAP_SUFFIX: String = ".swap"

    /**
     * The name the *replaced* `app/` is parked under (T-11).
     *
     * A deploy that cannot prove its candidate on the stable port has to put the
     * code it replaced back, and there may be no recorded release to put back
     * (the first deploy of a program has no `current`). Parked here it is one
     * rename away, and it is deleted as soon as the deploy publishes.
     */
    const val PREVIOUS_SUFFIX: String = ".old"

    /** Five by default: current + previous + three older, proven ones (§G.5). */
    const val DEFAULT_RETAIN: Int = 5

    /** Current and previous are never pruned, so fewer than two is not a policy. */
    const val MIN_RETAIN: Int = 2

    /** A hard ceiling, so a broken deploy loop cannot fill the disk. */
    const val MAX_RELEASES: Int = 32

    const val MAX_FILES: Int = 20_000
    const val MAX_BYTES: Long = 512L * 1024 * 1024

    /**
     * The phone must stay usable after a deploy. The refusal is advisory on
     * Android, but it is a real refusal: a release that fills the disk takes the
     * whole server down with it.
     */
    const val DISK_MARGIN_BYTES: Long = 256L * 1024 * 1024

    /** A staging directory older than this cannot belong to a live deploy. */
    const val STAGING_MAX_AGE_MS: Long = 60L * 60 * 1000

    /**
     * `MAJOR.MINOR.PATCH`, optionally with a dotted pre-release tag.
     *
     * Three numeric segments are required because a release is compared and
     * displayed, and `"v2"` makes both jobs guesswork. The tag may not begin or
     * end with a dot and may not contain `..`, so a version can never read as a
     * relative path.
     */
    val VERSION_PATTERN: Regex =
        Regex("^[0-9]{1,4}\\.[0-9]{1,4}\\.[0-9]{1,4}(-[A-Za-z0-9]+([.-][A-Za-z0-9]+)*)?$")

    /** Stable refusal codes, in the same shape as [AppCodes]. */
    object Codes {
        const val BAD_VERSION = "BAD_RELEASE_VERSION"
        const val VERSION_EXISTS = "RELEASE_EXISTS"
        const val APP_CODE_MISSING = "APP_CODE_MISSING"
        const val STAGING_MISSING = "RELEASE_STAGING_MISSING"
        const val RELEASE_NOT_FOUND = "RELEASE_NOT_FOUND"
        const val NOTHING_TO_ROLL_BACK = "NOTHING_TO_ROLL_BACK"
        const val NOTHING_TO_RESTORE = "NOTHING_TO_RESTORE"
        const val STATE_BROKEN = "RELEASE_STATE_BROKEN"
        const val UNREADABLE = "RELEASE_UNREADABLE"
        const val UNSAFE_FILE = "RELEASE_UNSAFE_FILE"
        const val TOO_MANY_RELEASES = "TOO_MANY_RELEASES"
        const val TOO_LARGE = "RELEASE_TOO_LARGE"
        const val DIRECTORY_FAILED = "RELEASE_DIRECTORY_FAILED"
        const val RENAME_FAILED = "RELEASE_RENAME_FAILED"
        const val SWAP_FAILED = "RELEASE_SWAP_FAILED"
        const val POINTER_FAILED = "RELEASE_POINTER_FAILED"
        const val METADATA_FAILED = "RELEASE_METADATA_FAILED"
        const val INSUFFICIENT_SPACE = "INSUFFICIENT_SPACE"
    }

    /**
     * The two pointer files, already checked against what is on disk.
     *
     * [broken] is set when a file exists but cannot be used — unreadable, not a
     * version, or naming a release that is not there. A broken pointer is
     * reported rather than repaired: quietly choosing a different version would
     * start code the operator did not ask for (D121's rule, applied here).
     */
    data class Pointers(
        val current: String?,
        val previous: String?,
        val broken: Boolean = false
    )

    /** One stored release, as the list and the UI see it. */
    data class Release(
        val version: String,
        val dir: File,
        val bytes: Long,
        val files: Int,
        val proven: Boolean,
        val createdAtMs: Long
    )

    sealed interface Result {
        /**
         * [reclaimed] is the number of bytes retention removed during this
         * operation; it is zero when nothing was pruned.
         */
        data class Ok(
            val version: String,
            val current: String?,
            val previous: String?,
            val bytes: Long = 0,
            val files: Int = 0,
            val reclaimed: Long = 0
        ) : Result

        data class Refused(val code: String) : Result
    }

    // -------------------------------------------------------------------- paths

    fun releasesRoot(layout: AppLayout): File = File(layout.home, RELEASES)

    fun releaseDir(layout: AppLayout, version: String): File = File(releasesRoot(layout), version)

    fun stagingDir(layout: AppLayout, version: String): File =
        File(releasesRoot(layout), version + STAGING_SUFFIX)

    /** Where a source unpacks an archive before it becomes [stagingDir]. */
    fun unpackingDir(layout: AppLayout, version: String): File =
        File(releasesRoot(layout), version + UNPACK_SUFFIX)

    fun metaFile(layout: AppLayout, version: String): File =
        File(releasesRoot(layout), version + META_SUFFIX)

    fun currentFile(layout: AppLayout): File = File(layout.home, CURRENT)

    fun previousFile(layout: AppLayout): File = File(layout.home, PREVIOUS)

    /** The only check that stands between a version string and a directory name. */
    fun isValidVersion(version: String): Boolean = VERSION_PATTERN.matches(version)

    // ------------------------------------------------------------------- reading

    /**
     * The pointer files, each one verified against the directory it names.
     *
     * A missing or empty file is "no such pointer", not an error: the first
     * release of a program has no `previous`, and that is a normal state.
     */
    fun pointers(layout: AppLayout): Pointers {
        var broken = false

        fun read(file: File): String? {
            if (!file.isFile) return null
            val text = runCatching { file.readText() }.getOrNull()
            if (text == null) {
                broken = true
                return null
            }
            val version = text.trim()
            if (version.isEmpty()) return null
            if (!isValidVersion(version) || !releaseDir(layout, version).isDirectory) {
                broken = true
                return null
            }
            return version
        }

        val current = read(currentFile(layout))
        val previous = read(previousFile(layout))
        return Pointers(current, previous, broken)
    }

    /**
     * Every stored release, newest first.
     *
     * Only directories whose name is a version count; a staging directory, a
     * metadata file or a leftover swap is not a release. A release with no
     * readable metadata is reported as **unproven** and its directory time is
     * used for ordering — the conservative reading, because an unproven release
     * is never pruned.
     */
    fun releases(layout: AppLayout): List<Release> {
        val root = releasesRoot(layout)
        val children = root.listFiles() ?: return emptyList()
        val out = ArrayList<Release>(children.size)
        for (child in children) {
            if (!child.isDirectory || isSymlink(child)) continue
            val version = child.name
            if (!isValidVersion(version)) continue
            val meta = readMeta(metaFile(layout, version))
            val scan = scan(child)
            out.add(
                Release(
                    version = version,
                    dir = child,
                    bytes = scan.bytes,
                    files = scan.files,
                    proven = meta?.proven == true,
                    createdAtMs = meta?.createdAtMs ?: child.lastModified()
                )
            )
        }
        out.sortWith(compareByDescending<Release> { it.createdAtMs }.thenByDescending { it.version })
        return out
    }

    fun freeBytes(layout: AppLayout): Long =
        runCatching { layout.home.usableSpace }.getOrDefault(0L)

    // ------------------------------------------------------------------ writing

    /**
     * Records what is currently in `app/` as release [version].
     *
     * This is the operator-driven snapshot (`AndroidAppManager.createRelease`):
     * the code that is installed is copied under a version, and the two pointer
     * files move. The snapshot is a **copy**, not a move, so a program that is
     * running keeps its files.
     *
     * The deploy transaction (T-11) does **not** use this method: its candidate
     * is a staging tree, and it ends with [promote] followed by [publish].
     *
     * The caller stops the program first when it can (the manager does); a copy
     * of a directory being written is a torn snapshot, and this method cannot
     * tell.
     *
     * [proven] records what the caller knows. The operator-driven
     * `AndroidAppManager.createRelease` passes `true`: the operator chose to
     * keep the code that is installed, which is the assertion this flag means.
     * It is **not** a measured health result, and this method does not run one;
     * a deploy that has not proven a candidate calls [commit] with
     * `proven = false` instead.
     */
    fun create(
        layout: AppLayout,
        version: String,
        nowMs: Long,
        proven: Boolean = true,
        retain: Int = DEFAULT_RETAIN
    ): Result {
        if (!isValidVersion(version)) return Result.Refused(Codes.BAD_VERSION)
        if (releaseDir(layout, version).exists()) return Result.Refused(Codes.VERSION_EXISTS)
        if (!layout.appDir.isDirectory) return Result.Refused(Codes.APP_CODE_MISSING)
        if (releases(layout).size >= MAX_RELEASES) return Result.Refused(Codes.TOO_MANY_RELEASES)

        val before = scan(layout.appDir)
        before.problem?.let { return Result.Refused(it) }
        val free = freeBytes(layout)
        if (free > 0 && before.bytes + DISK_MARGIN_BYTES > free) {
            return Result.Refused(Codes.INSUFFICIENT_SPACE)
        }

        val staging = stagingDir(layout, version)
        staging.deleteRecursively()
        if (!staging.mkdirs()) return Result.Refused(Codes.DIRECTORY_FAILED)
        val copied = copy(layout.appDir, staging)
        copied.problem?.let { code ->
            staging.deleteRecursively()
            return Result.Refused(code)
        }
        return commit(layout, version, proven = proven, nowMs = nowMs, retain = retain)
    }

    /**
     * Promotes `releases/<version>.staging/` to `releases/<version>/`, and moves
     * no pointer.
     *
     * This is the atomic half of a deploy: before the rename nothing is visible
     * under the final name, after it the release exists but is not live. Step 5
     * of §G.4 is exactly this, and step 8 (the pointers) is [publish] — that is
     * why they are two methods and not one: a crash between them leaves the old
     * release current, which is the property the plan asks for.
     *
     * With `proven = false` the metadata says so, and [publish] rewrites it when
     * the release actually passed its gate.
     */
    fun promote(
        layout: AppLayout,
        version: String,
        nowMs: Long,
        proven: Boolean = false
    ): Result {
        if (!isValidVersion(version)) return Result.Refused(Codes.BAD_VERSION)
        val staging = stagingDir(layout, version)
        if (!staging.isDirectory || isSymlink(staging)) {
            return Result.Refused(Codes.STAGING_MISSING)
        }
        val target = releaseDir(layout, version)
        if (target.exists()) return Result.Refused(Codes.VERSION_EXISTS)

        val measured = scan(staging)
        measured.problem?.let { return Result.Refused(it) }
        val free = freeBytes(layout)
        if (free > 0 && measured.bytes + DISK_MARGIN_BYTES > free) {
            return Result.Refused(Codes.INSUFFICIENT_SPACE)
        }
        // A broken pointer is refused before the release is promoted: storing a
        // version in a store whose "current" cannot be read would add a second
        // unknown to a state that already has one.
        val before = pointers(layout)
        if (before.broken) return Result.Refused(Codes.STATE_BROKEN)

        // The atomic step. A failure here leaves the staging directory exactly
        // as it was, so a retry is possible and nothing half-written is live.
        if (!staging.renameTo(target)) return Result.Refused(Codes.RENAME_FAILED)
        // The pointer is the truth and the metadata is the description; a
        // release whose description could not be written is left unproven
        // instead of being promoted with a claim nobody recorded.
        if (!writeMeta(layout, version, proven, nowMs, measured)) {
            return Result.Refused(Codes.METADATA_FAILED)
        }
        return Result.Ok(
            version = version,
            current = before.current,
            previous = before.previous,
            bytes = measured.bytes,
            files = measured.files
        )
    }

    /**
     * Makes a promoted release the live one: metadata `proven`, then `previous`,
     * then `current` **last** (§G.4 step 8).
     *
     * This is the deploy's last write and the only one that changes what
     * `current` names, so it is deliberately separate from [promote] and from
     * [install]: the transaction calls it only after the release answered its
     * health probe on the stable port.
     *
     * If `current` cannot be written the `previous` pointer is put back to what
     * it was, so a half-published store does not claim that the release which is
     * still live has become the rollback target. The caller is expected to undo
     * the code it installed in that case; the pointers are not left pointing at
     * a release that was never made current.
     */
    fun publish(
        layout: AppLayout,
        version: String,
        nowMs: Long,
        retain: Int = DEFAULT_RETAIN
    ): Result {
        if (!isValidVersion(version)) return Result.Refused(Codes.BAD_VERSION)
        val target = releaseDir(layout, version)
        if (!target.isDirectory) return Result.Refused(Codes.RELEASE_NOT_FOUND)
        val before = pointers(layout)
        if (before.broken) return Result.Refused(Codes.STATE_BROKEN)
        val measured = scan(target)
        measured.problem?.let { return Result.Refused(it) }

        // The metadata is rewritten before the pointers, so a failure at the
        // `current` write must put back what the release had before. Otherwise
        // a version that never became current would be left claiming
        // `proven = true`, which is the evidence the failed deploy relies on.
        val beforeMeta = readMeta(metaFile(layout, version))
        if (!writeMeta(layout, version, proven = true, nowMs = nowMs, measured = measured)) {
            return Result.Refused(Codes.METADATA_FAILED)
        }
        if (!writePointer(previousFile(layout), before.current)) {
            return Result.Refused(Codes.POINTER_FAILED)
        }
        if (!writePointer(currentFile(layout), version)) {
            // Best effort: the release that is still live must stay the one
            // `previous` would have gone back to, and the version that never
            // became current must not keep a `proven` claim.
            writePointer(previousFile(layout), before.previous)
            writeMeta(
                layout,
                version,
                proven = beforeMeta?.proven == true,
                nowMs = beforeMeta?.createdAtMs ?: nowMs,
                measured = measured
            )
            return Result.Refused(Codes.POINTER_FAILED)
        }

        val retained = retain(layout, retain, nowMs)
        return Result.Ok(
            version = version,
            current = version,
            previous = before.current,
            bytes = measured.bytes,
            files = measured.files,
            reclaimed = (retained as? Result.Ok)?.reclaimed ?: 0L
        )
    }

    /**
     * Promotes **and** publishes in one call.
     *
     * This is the operation a successful deploy (T-11) finishes with, and the
     * shape the operator-driven `AndroidAppManager.createRelease` already used:
     * the code that is installed is copied under a version and the two pointer
     * files move. It is [promote] followed by [publish] — the same two steps, in
     * the same order, with the same refusals.
     *
     * [proven] records what the caller knows. `createRelease` passes `true`:
     * the operator chose to keep the code that is installed, which is the
     * assertion this flag means. The deploy transaction does **not** use this
     * method: it needs [promote] first, then its stable-port gate, and only then
     * [publish].
     */
    fun commit(
        layout: AppLayout,
        version: String,
        proven: Boolean,
        nowMs: Long,
        retain: Int = DEFAULT_RETAIN
    ): Result {
        val promoted = promote(layout, version, nowMs, proven = proven)
        if (promoted is Result.Refused) return promoted
        val ok = promoted as Result.Ok
        if (!proven) {
            val retained = retain(layout, retain, nowMs)
            return ok.copy(reclaimed = (retained as? Result.Ok)?.reclaimed ?: 0L)
        }
        return publish(layout, version, nowMs, retain)
    }

    /**
     * Materialises an already-stored release into `app/`, and moves no pointer
     * (T-11).
     *
     * The deploy needs this as its own step because the launcher always runs
     * `app/`: §G.4 starts the candidate on a temporary port *from the staging
     * directory*, then starts it again on the stable port *from the live
     * directory*. The old `app/` is parked at `app.old` when [keepPrevious] is
     * true, which is what lets a failed stable-port gate put back code that was
     * never recorded as a release (the first deploy has no `current`).
     */
    fun install(
        layout: AppLayout,
        version: String,
        keepPrevious: Boolean = false
    ): Result {
        if (!isValidVersion(version)) return Result.Refused(Codes.BAD_VERSION)
        val source = releaseDir(layout, version)
        if (!source.isDirectory) return Result.Refused(Codes.RELEASE_NOT_FOUND)
        val pointers = pointers(layout)
        if (pointers.broken) return Result.Refused(Codes.STATE_BROKEN)
        val measured = scan(source)
        measured.problem?.let { return Result.Refused(it) }
        val free = freeBytes(layout)
        if (free > 0 && measured.bytes + DISK_MARGIN_BYTES > free) {
            return Result.Refused(Codes.INSUFFICIENT_SPACE)
        }
        if (!materialise(layout, source, keepPrevious)) {
            return Result.Refused(Codes.SWAP_FAILED)
        }
        return Result.Ok(
            version = version,
            current = pointers.current,
            previous = pointers.previous,
            bytes = measured.bytes,
            files = measured.files
        )
    }

    /**
     * Puts the code [install] replaced back into `app/`, through the same swap.
     *
     * It is not [rollback]: nothing in `releases/` is touched and no pointer
     * moves, because the release that was live is still the one `current` names.
     * Used when a deploy's candidate passed the staging gate and failed on the
     * stable port.
     */
    fun restorePrevious(layout: AppLayout): Result {
        val parked = File(layout.home, AppLayout.APP + PREVIOUS_SUFFIX)
        if (!parked.isDirectory || isSymlink(parked)) {
            return Result.Refused(Codes.NOTHING_TO_RESTORE)
        }
        val measured = scan(parked)
        measured.problem?.let { return Result.Refused(it) }
        if (!materialise(layout, parked, keepPrevious = false)) {
            return Result.Refused(Codes.SWAP_FAILED)
        }
        parked.deleteRecursively()
        val pointers = pointers(layout)
        return Result.Ok(
            version = pointers.current.orEmpty(),
            current = pointers.current,
            previous = pointers.previous,
            bytes = measured.bytes,
            files = measured.files
        )
    }

    /** Deletes the parked copy once a deploy published; true when none is left. */
    fun discardPrevious(layout: AppLayout): Boolean {
        val parked = File(layout.home, AppLayout.APP + PREVIOUS_SUFFIX)
        return !parked.exists() || parked.deleteRecursively()
    }

    /**
     * Moves `app/` back to `previous` and swaps the two pointers.
     *
     * The caller must stop the program first: this replaces the files the
     * running process was started from, and a process whose entry point is
     * swapped underneath it is a process waiting to fail in a confusing way.
     *
     * Order matters and is deliberate: the release is materialised into `app/`
     * first, then `previous` is written, then `current` last. If the process
     * dies between the last two writes, `app/` already holds the rolled-back
     * code — which is what the operator asked for — while both pointers still
     * name the old order. Running `rollback` again then answers
     * `NOTHING_TO_ROLL_BACK` (the two pointers are equal); [activate] with
     * the release that `app/` now holds completes the move, because the release
     * directory still exists. A write failure at the same point is undone the
     * other way: `previous` is put back and `app/` is re-installed from what
     * `current` names, so a refused rollback does not leave the launcher running
     * a release the store does not name.
     */
    fun rollback(
        layout: AppLayout,
        nowMs: Long,
        retain: Int = DEFAULT_RETAIN
    ): Result {
        val pointers = pointers(layout)
        if (pointers.broken) return Result.Refused(Codes.STATE_BROKEN)
        val target = pointers.previous ?: return Result.Refused(Codes.NOTHING_TO_ROLL_BACK)
        if (target == pointers.current) return Result.Refused(Codes.NOTHING_TO_ROLL_BACK)
        if (!releaseDir(layout, target).isDirectory) return Result.Refused(Codes.STATE_BROKEN)
        return switchTo(layout, target, pointers, retain, nowMs)
    }

    /**
     * Makes an already-stored release the live one.
     *
     * The same primitive as [rollback] with the target named explicitly, so an
     * operator can return to any release that still exists. It is not a deploy:
     * the release directory is the thing that already passed its gate.
     */
    fun activate(
        layout: AppLayout,
        version: String,
        nowMs: Long = System.currentTimeMillis(),
        retain: Int = DEFAULT_RETAIN
    ): Result {
        if (!isValidVersion(version)) return Result.Refused(Codes.BAD_VERSION)
        val pointers = pointers(layout)
        if (pointers.broken) return Result.Refused(Codes.STATE_BROKEN)
        if (!releaseDir(layout, version).isDirectory) return Result.Refused(Codes.RELEASE_NOT_FOUND)
        if (version == pointers.current) {
            return Result.Ok(version = version, current = version, previous = pointers.previous)
        }
        return switchTo(layout, version, pointers, retain, nowMs)
    }

    /**
     * Prunes older releases and reports the bytes it reclaimed.
     *
     * The current and previous releases are protected by name. Among the rest,
     * only **proven** releases are candidates, newest kept first: with the
     * default five, that is current + previous + three older. Unproven releases
     * are left alone — retention is not the place to delete something that was
     * never validated.
     */
    fun retain(
        layout: AppLayout,
        keep: Int = DEFAULT_RETAIN,
        nowMs: Long = System.currentTimeMillis()
    ): Result {
        val pointers = pointers(layout)
        val protected = LinkedHashSet<String>(2)
        pointers.current?.let { protected.add(it) }
        pointers.previous?.let { protected.add(it) }

        val all = releases(layout)
        val candidates = all
            .filter { it.version !in protected && it.proven }
            .sortedByDescending { it.createdAtMs }
        val allowance = (keep.coerceIn(MIN_RETAIN, MAX_RELEASES) - protected.size).coerceAtLeast(0)
        var reclaimed = 0L
        for (release in candidates.drop(allowance)) {
            val bytes = release.bytes
            if (release.dir.deleteRecursively()) {
                metaFile(layout, release.version).delete()
                reclaimed += bytes
            }
        }
        reclaimed += sweepStaging(layout, nowMs)

        val after = pointers(layout)
        return Result.Ok(
            version = after.current.orEmpty(),
            current = after.current,
            previous = after.previous,
            reclaimed = reclaimed
        )
    }

    // ----------------------------------------------------------------- internals

    /**
     * The swap shared by [rollback] and [activate].
     *
     * [target] is already known to exist and to differ from `current`. All the
     * checks happen **before** anything is copied, so a refusal leaves `app/`
     * untouched.
     */
    private fun switchTo(
        layout: AppLayout,
        target: String,
        pointers: Pointers,
        retain: Int,
        nowMs: Long
    ): Result {
        // The same file swap the deploy uses; the only difference is that a
        // rollback moves the pointers with it.
        val installed = install(layout, target, keepPrevious = false)
        if (installed is Result.Refused) return installed
        val ok = installed as Result.Ok

        // `previous` first, `current` last (see the class note).
        if (!writePointer(previousFile(layout), pointers.current)) {
            return Result.Refused(Codes.POINTER_FAILED)
        }
        if (!writePointer(currentFile(layout), target)) {
            // A half-written swap must not claim a rollback that did not
            // happen: put `previous` back, and put the code `current` still
            // names back into `app/` (install already replaced it). Otherwise a
            // refused rollback would leave the launcher running a release the
            // store does not name.
            writePointer(previousFile(layout), pointers.previous)
            pointers.current?.let { install(layout, it, keepPrevious = false) }
            return Result.Refused(Codes.POINTER_FAILED)
        }

        val retained = retain(layout, retain, nowMs)
        return Result.Ok(
            version = target,
            current = target,
            previous = pointers.current,
            bytes = ok.bytes,
            files = ok.files,
            reclaimed = (retained as? Result.Ok)?.reclaimed ?: 0L
        )
    }

    /**
     * Copies one stored release back over `app/` through `app.swap`.
     *
     * `app/` is renamed aside, the copy takes its place, and the old directory
     * is deleted — unless [keepPrevious] is set, in which case it stays at
     * `app.old` so a failed stable-port gate can put it back (T-11). If the
     * second rename fails the old directory is put back, so a failed swap
     * leaves the program exactly as it was.
     */
    private fun materialise(layout: AppLayout, source: File, keepPrevious: Boolean = false): Boolean {
        val swap = File(layout.home, AppLayout.APP + SWAP_SUFFIX)
        swap.deleteRecursively()
        if (!swap.mkdirs()) return false
        val copied = copy(source, swap)
        if (copied.problem != null) {
            swap.deleteRecursively()
            return false
        }

        val live = layout.appDir
        val old = File(layout.home, AppLayout.APP + PREVIOUS_SUFFIX)
        old.deleteRecursively()
        if (live.exists() && !live.renameTo(old)) {
            swap.deleteRecursively()
            return false
        }
        if (!swap.renameTo(live)) {
            if (old.exists()) old.renameTo(live)
            swap.deleteRecursively()
            return false
        }
        if (!keepPrevious) old.deleteRecursively()
        return true
    }

    /**
     * Deletes tree directories left behind by a deploy or an unpack that never
     * finished ([STAGING_SUFFIX], [UNPACK_SUFFIX]).
     *
     * One younger than [STAGING_MAX_AGE_MS] may belong to a live deploy or a
     * stage in progress, so it is left alone; an older one cannot, because both
     * either finish or are abandoned in one operation.
     */
    private fun sweepStaging(layout: AppLayout, nowMs: Long = System.currentTimeMillis()): Long {
        val root = releasesRoot(layout)
        val children = root.listFiles() ?: return 0L
        var reclaimed = 0L
        for (child in children) {
            if (!child.isDirectory) continue
            if (!child.name.endsWith(STAGING_SUFFIX) && !child.name.endsWith(UNPACK_SUFFIX)) continue
            if (nowMs - child.lastModified() < STAGING_MAX_AGE_MS) continue
            val bytes = scan(child).bytes
            if (child.deleteRecursively()) reclaimed += bytes
        }
        return reclaimed
    }

    /**
     * A pointer file written through a temporary sibling.
     *
     * `null` deletes the file: "there is no previous release" is the absence of
     * a pointer, not a pointer to an empty version.
     */
    private fun writePointer(file: File, version: String?): Boolean {
        if (version == null) return runCatching { !file.exists() || file.delete() }.getOrDefault(false)
        val temp = File(file.absolutePath + ".tmp")
        return runCatching {
            temp.writeText(version + "\n")
            // Rename over the existing pointer. On the filesystems Grom runs on
            // this is atomic; deleting the target first would leave a window in
            // which the pointer does not exist at all, which is exactly the
            // state a crash at the wrong moment must not be able to produce.
            if (!temp.renameTo(file)) {
                temp.copyTo(file, overwrite = true)
                temp.delete()
            }
            true
        }.getOrDefault(false)
    }

    private data class Meta(
        val version: String,
        val createdAtMs: Long,
        val proven: Boolean
    )

    private fun readMeta(file: File): Meta? {
        if (!file.isFile) return null
        val text = runCatching { file.readText() }.getOrNull() ?: return null
        val doc = JsonParser.parseObjectOrNull(text) ?: return null
        val version = doc["version"] as? String ?: return null
        if (!isValidVersion(version)) return null
        val createdAt = (doc["createdAtMs"] as? Number)?.toLong() ?: return null
        return Meta(version, createdAt, doc["proven"] == true)
    }

    private fun writeMeta(layout: AppLayout, version: String, proven: Boolean, nowMs: Long, measured: Scan): Boolean {
        val file = metaFile(layout, version)
        val doc = mapOf(
            "version" to version,
            "proven" to proven,
            "createdAtMs" to nowMs,
            "bytes" to measured.bytes,
            "files" to measured.files
        )
        val temp = File(file.absolutePath + ".tmp")
        return runCatching {
            file.parentFile?.mkdirs()
            temp.writeText(Json.encode(doc))
            // Same reason as [writePointer]: rename over, never delete first.
            if (!temp.renameTo(file)) {
                temp.copyTo(file, overwrite = true)
                temp.delete()
            }
            true
        }.getOrDefault(false)
    }

    /**
     * What one directory tree measures, or the first thing that stops it.
     *
     * [problem] is a stable code: [Codes.UNSAFE_FILE] for a symbolic link or a
     * special file, [Codes.UNREADABLE] for a directory that cannot be listed,
     * and [Codes.TOO_LARGE] as soon as a cap is crossed — so a huge directory
     * is not walked to the end.
     */
    private data class Scan(val bytes: Long, val files: Int, val problem: String? = null)

    /** Sizes a tree without following a symbolic link. */
    private fun scan(dir: File): Scan {
        var bytes = 0L
        var files = 0

        fun walk(current: File): Scan? {
            val children = current.listFiles() ?: return Scan(bytes, files, Codes.UNREADABLE)
            for (child in children) {
                if (isSymlink(child)) return Scan(bytes, files, Codes.UNSAFE_FILE)
                if (child.isDirectory) {
                    walk(child)?.let { return it }
                } else if (child.isFile) {
                    val length = child.length()
                    if (length < 0) return Scan(bytes, files, Codes.UNREADABLE)
                    bytes += length
                    files += 1
                    if (files > MAX_FILES || bytes > MAX_BYTES) {
                        return Scan(bytes, files, Codes.TOO_LARGE)
                    }
                } else {
                    return Scan(bytes, files, Codes.UNSAFE_FILE)
                }
            }
            return null
        }

        return walk(dir) ?: Scan(bytes, files)
    }

    /** The result of a copy: its size, the first problem, and whether it landed. */
    private data class Copy(
        val bytes: Long = 0,
        val files: Int = 0,
        val problem: String? = null
    )

    /** Copies [from] into [to], preserving relative paths and refusing links. */
    private fun copy(from: File, to: File): Copy {
        var bytes = 0L
        var files = 0

        fun walk(source: File, target: File): Copy? {
            val children = source.listFiles() ?: return Copy(bytes, files, Codes.UNREADABLE)
            for (child in children) {
                if (isSymlink(child)) return Copy(bytes, files, Codes.UNSAFE_FILE)
                val into = File(target, child.name)
                if (child.isDirectory) {
                    if (!into.isDirectory && !into.mkdirs()) {
                        return Copy(bytes, files, Codes.DIRECTORY_FAILED)
                    }
                    walk(child, into)?.let { return it }
                } else if (child.isFile) {
                    val copied = runCatching { child.copyTo(into, overwrite = true) }.getOrNull()
                        ?: return Copy(bytes, files, Codes.UNREADABLE)
                    files += 1
                    bytes += copied.length()
                    if (files > MAX_FILES || bytes > MAX_BYTES) {
                        return Copy(bytes, files, Codes.TOO_LARGE)
                    }
                } else {
                    return Copy(bytes, files, Codes.UNSAFE_FILE)
                }
            }
            return null
        }

        return walk(from, to) ?: Copy(bytes, files)
    }

    private fun isSymlink(file: File): Boolean = runCatching {
        Files.isSymbolicLink(file.toPath())
    }.getOrDefault(false)
}

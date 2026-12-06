// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import app.grom.server.apps.source.HttpSource
import app.grom.server.apps.source.LocalSource
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs and supervises the operator's Node programs (D126).
 *
 * This is the Android-side half; every decision it acts on lives in a pure
 * object ([AppSpecValidator], [AppPorts], [AppSupervisor], [AppLayout],
 * [AppLauncher]) so the logic is tested on the JVM and this class only does
 * what a JVM cannot: spawn processes, read pipes and probe sockets.
 *
 * What it does not do is as deliberate as what it does:
 *  - it never installs packages (there is no `npm` on the device, and the
 *    server does not reach the network — D16);
 *  - it never execs anything from app-private storage (Android denies it —
 *    D34), only the packaged Node binary;
 *  - it never shares one environment between programs.
 */
class AndroidAppManager(
    private val rootDir: File,
    private val registry: AppRegistry,
    private val backupRoot: File,
    private val runtime: AppLauncher.Runtime,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val logSink: (String) -> Unit = {},
    /**
     * The drop-box a ZIP source reads from (T-12), a sibling of every program's
     * directory. A dotted name cannot collide with a program id (`AppSpec.ID_PATTERN`
     * requires a leading letter), which is why it is dotted.
     */
    private val incomingDir: File = File(rootDir, LocalSource.INCOMING),
    /**
     * How the HTTPS source (T-13) opens a URL. The default is the platform's
     * own connection; a test injects a fake so no TLS listener is needed, and
     * production never passes anything else.
     */
    private val urlOpener: HttpSource.Opener = HttpSource.defaultOpener
) {

    private class Running(
        val process: Process,
        val readers: List<Thread>,
        val logBuffer: AppLogBuffer,
        val logWriter: java.io.Writer?,
        var relaunchAt: Long = 0L,
        var lastHealthAt: Long = 0L
    )

    private val lock = Any()
    /** One deploy at a time (T-11); it is not [lock], which a gate must not hold. */
    private val deployLock = Any()
    private val running = HashMap<String, Running>()
    private val supervisors = HashMap<String, AppSupervisor>()
    private val buffers = HashMap<String, AppLogBuffer>()
    private val ports = HashMap<String, Int>()
    /** The last deploy health gate per program (T-04); null until one ran. */
    private val gates = HashMap<String, GateVerdict>()
    private val probe: ScheduledExecutorService = newProbeExecutor()
    private val stopped = AtomicBoolean(false)

    // ------------------------------------------------------------------ lifecycle

    /** Starts every enabled definition once the server itself is up. */
    fun startEnabled() {
        if (runtime.missing() != null) {
            logSink("apps: runtime missing (${runtime.missing()}); no application started")
            return
        }
        for (spec in registry.specs.filter { it.enabled }) {
            start(spec.id)
        }
    }

    fun start(id: String): Map<String, Any?> = synchronized(lock) {
        val spec = registry.get(id) ?: return@synchronized error("UNKNOWN_APP", id)
        if (runtime.missing() != null) return@synchronized error(AppCodes.RUNTIME_MISSING, id)
        // D128: a program whose sealed secret cannot be opened is not started
        // with a missing credential — that would look like a program bug later.
        val unreadable = registry.unreadableSecrets(id)
        if (unreadable.isNotEmpty()) return@synchronized error(AppCodes.SECRET_UNREADABLE, id)
        if (running.containsKey(id)) return@synchronized ok(id, "already running")

        val layout = AppLayout(rootDir, id)
        // `ensure()` returns the directory it could not create, and null on
        // success (see `AppLayoutTest`). The elvis form inverted that and made
        // every start answer APP_DIRECTORY_FAILED; the name is kept because the
        // refusal code is part of the surface.
        if (layout.ensure() != null) return@synchronized error("APP_DIRECTORY_FAILED", id)

        val supervisor = supervisors.getOrPut(id) { AppSupervisor(spec, clock) }
        if (supervisor.isQuarantined()) {
            return@synchronized error(AppCodes.QUARANTINED, id)
        }

        val preferred = ports[id]
        val requested = (spec.port as? PortMode.Fixed)?.port
        val choice = AppPorts.resolve(requested, preferred) { candidate -> isFree(candidate) }
        if (choice !is AppPorts.Choice.Bound) {
            val code = (choice as AppPorts.Choice.Rejected).code
            bufferFor(id).append("supervisor: cannot bind $code")
            return@synchronized error(code, id)
        }
        ports[id] = choice.port
        supervisor.occupyPort(choice.port)

        val directive = supervisor.startRequested()
        if (directive is AppDirective.Launch) {
            launchLocked(spec, layout, supervisor)
        }
        ok(id, "starting", port = choice.port)
    }

    fun stop(id: String): Map<String, Any?> = synchronized(lock) {
        val supervisor = supervisors[id]
        val entry = running[id]
        if (supervisor == null && entry == null) return@synchronized error("UNKNOWN_APP", id)
        supervisor?.stopRequested()
        entry?.let { terminate(it) }
        running.remove(id)
        supervisor?.onStopped()
        bufferFor(id).append("supervisor: stopped by operator")
        ok(id, "stopped")
    }

    fun restart(id: String): Map<String, Any?> {
        stop(id)
        return start(id)
    }

    fun reset(id: String): Map<String, Any?> = synchronized(lock) {
        supervisors[id]?.reset()
        buffers[id]?.clear()
        ok(id, "reset")
    }

    fun install(spec: AppSpec): SpecResult {
        val result = registry.upsert(spec)
        if (result is SpecResult.Ok) {
            AppLayout(rootDir, spec.id).ensure()
            bufferFor(spec.id).append("supervisor: definition accepted (${spec.entry})")
        }
        return result
    }

    /**
     * Copies one program's data (and optionally its code) into a new archive
     * under [backupRoot] (D129).
     */
    fun backup(id: String, includeCode: Boolean = false): Map<String, Any?> = synchronized(lock) {
        if (registry.get(id) == null) return@synchronized error("UNKNOWN_APP", id)
        val stamp = clock().toString()
        val target = File(File(backupRoot, id), stamp)
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            return@synchronized error("BACKUP_DIRECTORY_FAILED", id)
        }
        when (val result = AppBackup.backup(AppLayout(rootDir, id), target, clock(), includeCode)) {
            is AppBackup.Result.Ok -> linkedMapOf(
                "ok" to true,
                "id" to id,
                "name" to stamp,
                "files" to result.manifest.entries.size,
                "bytes" to result.bytes
            )
            is AppBackup.Result.Refused -> {
                bufferFor(id).append("backup: ${result.code}")
                error(result.code, id)
            }
        }
    }

    /** Lists the archives that exist for one program, newest first. */
    fun backups(id: String): List<Map<String, Any?>> {
        val dir = File(backupRoot, id)
        val names = dir.list()?.filter { File(dir, it).isDirectory && it.all(Char::isDigit) }
            ?: emptyList()
        return names.sortedDescending().map { name ->
            val manifest = File(File(dir, name), AppBackup.MANIFEST)
            linkedMapOf(
                "name" to name,
                "bytes" to File(File(dir, name), AppLayout.DATA).walkTopDown()
                    .filter { it.isFile }
                    .sumOf { it.length() },
                "present" to manifest.isFile
            )
        }
    }

    /**
     * Restores an archive over the program's state. The program is stopped
     * first: restoring underneath a running process would leave it writing into
     * files that were replaced.
     */
    fun restore(id: String, name: String, replace: Boolean): Map<String, Any?> {
        if (!name.all(Char::isDigit) || name.isEmpty()) return error("BAD_BACKUP_NAME", id)
        if (registry.get(id) == null) return error("UNKNOWN_APP", id)
        val archive = File(File(backupRoot, id), name)
        stop(id)
        val result = AppBackup.restore(archive, AppLayout(rootDir, id), replace)
        return when (result) {
            is AppBackup.Result.Ok -> {
                synchronized(lock) {
                    bufferFor(id).append("restore: ${result.manifest.entries.size} files")
                }
                linkedMapOf("ok" to true, "id" to id, "restoredFrom" to name, "bytes" to result.bytes)
            }
            is AppBackup.Result.Refused -> {
                synchronized(lock) { bufferFor(id).append("restore: ${result.code}") }
                error(result.code, id)
            }
        }
    }

    // ------------------------------------------------------------------ releases

    /**
     * The stored releases and the two pointers (T-03).
     *
     * Reading this never touches a running process: it lists directories and
     * two small files, so the operator can see what a rollback would do before
     * asking for one.
     */
    fun releases(id: String): Map<String, Any?> = synchronized(lock) {
        if (registry.get(id) == null) return@synchronized error("UNKNOWN_APP", id)
        val layout = AppLayout(rootDir, id)
        val pointers = ReleaseStore.pointers(layout)
        linkedMapOf(
            "ok" to true,
            "id" to id,
            "current" to pointers.current,
            "previous" to pointers.previous,
            "broken" to pointers.broken,
            "retain" to ReleaseStore.DEFAULT_RETAIN,
            "releases" to ReleaseStore.releases(layout).map { release ->
                linkedMapOf(
                    "version" to release.version,
                    "bytes" to release.bytes,
                    "files" to release.files,
                    "proven" to release.proven,
                    "createdAtMs" to release.createdAtMs
                )
            }
        )
    }

    /**
     * Records the code that is installed right now as release [version].
     *
     * The program is stopped for the copy and restarted afterwards when it was
     * running: a snapshot of a directory being written is a torn snapshot, and
     * "the release is subtly different from what ran" is the worst possible
     * outcome for the thing a rollback depends on.
     *
     * It calls the store with `proven = true`, which asserts exactly what the
     * operator asserted by choosing to record this code: "what is installed is
     * good enough to return to." That is an operator's word, not a measurement.
     *
     * A caller that wants the measured version asks for it with [requireGate]:
     * the deploy health gate (T-04) runs first and the release is stored only
     * when the gate passed. A program that fails its gate is **not** recorded —
     * §G.4 kills the candidate instead of keeping a version nobody proved — and
     * the gate's own code (`GATE_TIMEOUT`, `GATE_UNSTABLE`, `GATE_FAILED`) is
     * what the caller receives, with `stored = false` so the answer cannot be
     * read as a release that exists.
     */
    fun createRelease(
        id: String,
        version: String,
        requireGate: Boolean = false,
        graceMs: Long = HealthGate.DEFAULT_GRACE_MS
    ): Map<String, Any?> {
        val spec = registry.get(id) ?: return error("UNKNOWN_APP", id)
        val layout = AppLayout(rootDir, id)
        // A release of a program whose entry point is not there is a record of
        // nothing; the store cannot know the entry, so the manager checks it.
        if (!layout.entryFile(spec).isFile) return error(AppCodes.ENTRY_MISSING, id)

        var measured: Map<String, Any?>? = null
        if (requireGate) {
            measured = prove(id, graceMs = graceMs)
            if (measured["ok"] != true) {
                return measured + mapOf("stored" to false, "version" to version)
            }
        }

        val wasRunning = isAlive(id)
        if (wasRunning) stop(id)
        val result = ReleaseStore.create(layout, version, clock(), proven = true)
        val started = if (wasRunning) start(id) else null
        val reported = releaseResult(id, "created", result, started)
        if (requireGate && reported["ok"] == true) {
            return reported + mapOf("gate" to (measured?.get("code") ?: ""), "measured" to true)
        }
        return reported
    }

    /**
     * The deploy health gate for one running program (T-04, master plan §G.4).
     *
     * The gate is a question about a **live** program, so a program that is not
     * running is refused with `APP_NOT_RUNNING` instead of being started here:
     * starting one to measure it would make "record a release" a control action
     * the operator did not ask for.
     *
     * Probes run on the caller's thread, one at a time, and the loop never holds
     * [lock] across a socket or a sleep, so the manager's own supervision keeps
     * running while a gate waits. The total wait is bounded by [graceMs] plus at
     * most one probe timeout.
     *
     * The verdict is recorded, so `status()` and the data plane show the last
     * measured result without running the gate again.
     */
    fun prove(
        id: String,
        required: Int = HealthGate.DEFAULT_REQUIRED,
        graceMs: Long = HealthGate.DEFAULT_GRACE_MS,
        intervalMs: Long = HealthGate.DEFAULT_INTERVAL_MS
    ): Map<String, Any?> {
        val spec = registry.get(id) ?: return error("UNKNOWN_APP", id)
        val grace = graceMs.coerceIn(HealthGate.MIN_GRACE_MS, HealthGate.MAX_GRACE_MS)
        val port = synchronized(lock) {
            val entry = running[id]
            if (entry == null || !entry.process.isAlive) null else ports[id]
        } ?: return error("APP_NOT_RUNNING", id)

        val verdict = measure(
            spec, port, required, grace, intervalMs,
            alive = { synchronized(lock) { running[id]?.process?.isAlive == true } }
        )
        recordGate(id, verdict)
        return gateAnswer(id, verdict)
    }

    /**
     * Stages a candidate from a ZIP archive (T-12, master plan §G.4).
     *
     * [zipName] is a **bare file name** inside [incomingDir], never a path: the
     * drop-box is the only place this method reads an archive from, so an
     * operator (or a bug) cannot ask the server to unpack a file it happened to
     * be able to open. The name is checked by [LocalSource.safeName] before a
     * `File` is built from it.
     *
     * The artefact is unpacked into `releases/<version>.unpacking/` and becomes
     * `releases/<version>.staging/` with one rename, which is exactly the input
     * [deploy] consumes. A refusal leaves neither behind: nothing that a deploy
     * could pick up is ever half-written.
     *
     * **One at a time.** Staging takes the same [deployLock] as [deploy], so an
     * unpack cannot land between a deploy's preflight and its rename — the two
     * operations both own the `releases/` directory of the same program.
     */
    fun stage(id: String, version: String, zipName: String): Map<String, Any?> {
        val spec = registry.get(id) ?: return error("UNKNOWN_APP", id)
        val name = LocalSource.safeName(zipName)
            ?: return error(LocalSource.Codes.UNSAFE_NAME, id)
        val archive = File(incomingDir, name)
        if (!archive.isFile) return error(LocalSource.Codes.ARCHIVE_MISSING, id)
        return stageInput(spec, version, name, FileInputStream(archive))
    }

    /**
     * Stages a candidate whose archive is already open (API 14, D145).
     *
     * The system picker hands back a `content://` stream, not a path, so there is
     * no file in the drop-box to name. The stream is unpacked by exactly the same
     * [LocalSource.stage] the drop-box path uses — same name checks, same
     * ceilings, same one rename — and it is closed by that call on every path.
     *
     * [label] reaches the program's log and the audit line only. It is never a
     * path: [LocalSource.label] makes it one printable line, and nothing is built
     * from it.
     */
    fun stageStream(
        id: String,
        version: String,
        label: String,
        input: InputStream
    ): Map<String, Any?> {
        val spec = registry.get(id) ?: return error("UNKNOWN_APP", id)
        return stageInput(spec, version, LocalSource.label(label), input)
    }

    /**
     * Stages a candidate fetched over HTTPS from an operator-supplied URL
     * (T-13, master plan §G.4).
     *
     * This is [stage]'s twin for an archive that is not on the device: the
     * bytes come from [HttpSource], which opens one HTTPS URL, refuses a
     * redirect and a plain-`http` URL, caps the download, and then hands the
     * body to the same [LocalSource.stage] the drop-box and the picker use. The
     * resulting tree is `releases/<version>.staging/`, exactly what [deploy]
     * consumes, and a refusal leaves nothing behind.
     *
     * The label is the URL's **host**, never the URL: a query string can carry
     * a credential and this value reaches the program's log and the audit line.
     * The URL itself is not stored anywhere.
     *
     * **One at a time**, for the same reason [stage] is: the download and the
     * deploy both own the `releases/` directory, and an unpack must not land
     * between a deploy's preflight and its rename.
     */
    fun stageUrl(id: String, version: String, url: String): Map<String, Any?> {
        val spec = registry.get(id) ?: return error("UNKNOWN_APP", id)
        val layout = AppLayout(rootDir, id)
        val name = HttpSource.label(url)
        val result = synchronized(deployLock) {
            try {
                HttpSource.stage(
                    layout = layout,
                    version = version,
                    entry = spec.entry,
                    url = url,
                    opener = urlOpener,
                    freeBytes = { freeSpace(layout) }
                )
            } catch (e: IOException) {
                // `HttpSource.stage` closes the connection and the stream on
                // every path; this catch only covers a failure raised before
                // that hand-over completes.
                LocalSource.Result.Refused(HttpSource.Codes.FAILED)
            }
        }
        return stageAnswer(spec, version, name, result)
    }

    /**
     * The one staging body both entry points share.
     *
     * The archive is unpacked into `releases/<version>.unpacking/` and becomes
     * `releases/<version>.staging/` with one rename, which is exactly the input
     * [deploy] consumes. A refusal leaves neither behind: nothing that a deploy
     * could pick up is ever half-written.
     *
     * **One at a time.** Staging takes the same [deployLock] as [deploy], so an
     * unpack cannot land between a deploy's preflight and its rename — the two
     * operations both own the `releases/` directory of the same program.
     */
    private fun stageInput(
        spec: AppSpec,
        version: String,
        name: String,
        input: InputStream
    ): Map<String, Any?> {
        val id = spec.id
        val layout = AppLayout(rootDir, id)

        val result = synchronized(deployLock) {
            try {
                LocalSource.stage(
                    layout = layout,
                    version = version,
                    entry = spec.entry,
                    input = input,
                    freeBytes = { freeSpace(layout) }
                )
            } catch (e: IOException) {
                // `LocalSource.stage` closes the stream on every path it was
                // given; this catch only exists for a failure raised before the
                // hand-over completes (a stream already closed by its owner).
                runCatching { input.close() }
                LocalSource.Result.Refused(LocalSource.Codes.UNREADABLE)
            }
        }
        return stageAnswer(spec, version, name, result)
    }

    /**
     * Records a staging result and shapes the answer both sources return.
     *
     * Split out so the drop-box, the picker and the HTTPS source agree on the
     * log line, the audit word and the document the screen reads; a second copy
     * of this block is how the three would drift apart.
     */
    private fun stageAnswer(
        spec: AppSpec,
        version: String,
        name: String,
        result: LocalSource.Result
    ): Map<String, Any?> {
        val id = spec.id
        synchronized(lock) {
            bufferFor(id).append(
                when (result) {
                    is LocalSource.Result.Ok ->
                        "stage: $version from $name (${result.files} files, ${result.bytes} bytes)"
                    is LocalSource.Result.Refused -> "stage: ${result.code} ($version from $name)"
                }
            )
        }
        logSink("apps: $id stage ${version} ${result}")

        return when (result) {
            is LocalSource.Result.Ok -> linkedMapOf(
                "ok" to true,
                "id" to id,
                "version" to version,
                "zip" to name,
                "entry" to spec.entry,
                "files" to result.files,
                "bytes" to result.bytes
            )
            is LocalSource.Result.Refused -> error(result.code, id).toMutableMap().apply {
                put("version", version)
                put("zip", name)
            }
        }
    }

    /**
     * The bytes the filesystem reports, so the space rule is measured and not
     * assumed. Falls back to the apps root when a program's own directory does
     * not exist yet (a first deploy), and to 0 when nothing can be measured —
     * and 0 means "do not refuse", which is the same reading [ReleaseStore]
     * uses for a filesystem that will not answer.
     */
    private fun freeSpace(layout: AppLayout): Long = runCatching {
        val target = if (layout.home.isDirectory) layout.home else rootDir
        target.usableSpace
    }.getOrDefault(0L)

    /**
     * Deploys a candidate that is already staged (T-11, master plan §G.4).
     *
     * The input is `releases/<version>.staging/`, produced by a source (T-12/T-13,
     * not built); without one the transaction refuses in `PREFLIGHT` with
     * `DEPLOY_STAGING_MISSING` and touches nothing. The output is [AppDeploy]'s
     * report: which step ran, what the two gates said, and whether the previous
     * code is live again.
     *
     * What this method adds to [AppDeploy] is every effect, and each one is where
     * the care is:
     *
     *  - the **candidate** is launched from the staging directory, never from
     *    `app/`, so the code being replaced is not what is being measured;
     *  - its port comes from [AppPorts] and is never the stable one, and it is
     *    **not** remembered in [ports]: a temporary port is not this program's
     *    port (§G.7 keeps the stable port across deploys);
     *  - the candidate is not registered in [running], so `status()`, the
     *    supervisor and the gateway cannot see a program that is not live;
     *  - the second gate is the same [measure] the supervisor and [prove] use, on
     *    the port a caller will actually dial, and its verdict is recorded for
     *    `status()` / `GET /v1/apps/{id}/gate`;
     *  - [lock] is never held across a gate, so a 30-second deploy cannot stall
     *    the server it is deploying into.
     *
     * One deploy at a time per manager: [deployLock] serializes the transaction.
     * It does **not** serialize a control action that arrives mid-deploy
     * ([start]/[stop] have their own lock and their own meaning) — the same
     * property `rollback` already has, and the operator plane is one caller.
     */
    fun deploy(
        id: String,
        version: String,
        required: Int = HealthGate.DEFAULT_REQUIRED,
        graceMs: Long = HealthGate.DEFAULT_GRACE_MS,
        intervalMs: Long = HealthGate.DEFAULT_INTERVAL_MS
    ): Map<String, Any?> {
        val spec = registry.get(id) ?: return error("UNKNOWN_APP", id)
        if (runtime.missing() != null) return error(AppCodes.RUNTIME_MISSING, id)
        // D128: the candidate would start without its credential, and a deploy
        // that cannot deliver secrets is a deploy that fails later in a worse way.
        if (registry.unreadableSecrets(id).isNotEmpty()) {
            return error(AppCodes.SECRET_UNREADABLE, id)
        }

        val layout = AppLayout(rootDir, id)
        val pointers = ReleaseStore.pointers(layout)
        val staging = ReleaseStore.stagingDir(layout, version)
        val grace = graceMs.coerceIn(HealthGate.MIN_GRACE_MS, HealthGate.MAX_GRACE_MS)
        val needs = required.coerceIn(1, HealthGate.MAX_REQUIRED)

        var candidate: Process? = null

        fun killCandidate() {
            val process = candidate ?: return
            candidate = null
            runCatching { process.destroy() }
            val deadline = System.currentTimeMillis() + STOP_GRACE_MS
            while (process.isAlive && System.currentTimeMillis() < deadline) {
                runCatching { Thread.sleep(50) }
            }
            if (process.isAlive) runCatching { process.destroyForcibly() }
        }

        val effects = AppDeploy.Effects(
            preflight = {
                when {
                    !ReleaseStore.isValidVersion(version) -> ReleaseStore.Codes.BAD_VERSION
                    pointers.broken -> ReleaseStore.Codes.STATE_BROKEN
                    !staging.isDirectory -> AppDeploy.Codes.STAGING_MISSING
                    !File(staging, spec.entry).isFile -> AppCodes.ENTRY_MISSING
                    else -> null
                }
            },
            startCandidate = {
                val stable = synchronized(lock) { ports[id] }
                val bound = AppPorts.resolve(
                    requested = null,
                    preferred = null,
                    isFree = { port -> port != stable && isFree(port) }
                ) as? AppPorts.Choice.Bound
                if (bound == null) {
                    null
                } else {
                    candidate = spawn(spec, layout, bound.port, staging, "candidate: ")
                    if (candidate == null) null else bound.port
                }
            },
            gateCandidate = { port ->
                measure(
                    spec, port, needs, grace, intervalMs,
                    alive = { candidate?.isAlive == true }
                )
            },
            stopCandidate = { killCandidate() },
            stopProgram = { stop(id) },
            promote = {
                (ReleaseStore.promote(layout, version, clock()) as? ReleaseStore.Result.Refused)?.code
            },
            install = { target ->
                val result = ReleaseStore.install(layout, target, keepPrevious = true)
                (result as? ReleaseStore.Result.Refused)?.code
            },
            startProgram = {
                val result = start(id)
                if (result["ok"] == true) null else (result["code"] as? String
                    ?: AppDeploy.Codes.STABLE_START_FAILED)
            },
            gateProgram = {
                val port = synchronized(lock) {
                    val entry = running[id]
                    if (entry != null && entry.process.isAlive) ports[id] else null
                }
                val verdict = if (port == null) {
                    // The start answered `ok` but there is no live process to
                    // measure; saying "failed" is the only honest answer.
                    HealthGate(required = needs, graceMs = grace, clock = clock).let { gate ->
                        gate.open(clock())
                        gate.onExit(null, clock())
                    }
                } else {
                    measure(
                        spec, port, needs, grace, intervalMs,
                        alive = { synchronized(lock) { running[id]?.process?.isAlive == true } }
                    )
                }
                recordGate(id, verdict)
                verdict
            },
            publish = {
                (ReleaseStore.publish(layout, version, clock()) as? ReleaseStore.Result.Refused)?.code
            },
            restorePrevious = {
                (ReleaseStore.restorePrevious(layout) as? ReleaseStore.Result.Refused)?.code
            },
            discardCandidate = {
                killCandidate()
                if (staging.deleteRecursively()) {
                    synchronized(lock) { bufferFor(id).append("deploy: staging discarded") }
                }
            },
            finish = {
                ReleaseStore.discardPrevious(layout)
            }
        )

        val report = synchronized(deployLock) { AppDeploy.run(version, pointers.current, effects) }
        // A process that outlived its step (a refused gate that raced a start, a
        // transaction branch nobody planned for) is not left running.
        killCandidate()

        synchronized(lock) {
            bufferFor(id).append(
                "deploy: ${report.code} at ${report.step.name.lowercase()}" +
                    if (report.rolledBack) " (previous code is live again)" else ""
            )
        }
        logSink("apps: $id deploy ${report.code} (${report.step.name})")
        val after = ReleaseStore.pointers(layout)
        return linkedMapOf(
            "ok" to report.deployed,
            "id" to id,
            "version" to version,
            "code" to report.code,
            "step" to report.step.name,
            "deployed" to report.deployed,
            "rolledBack" to report.rolledBack,
            "current" to after.current,
            "previous" to after.previous,
            "candidate" to report.candidate?.let { gateAnswer(id, it) },
            "stable" to report.stable?.let { gateAnswer(id, it) },
            "restoreCode" to report.restoreCode,
            "detail" to report.detail
        )
    }

    /**
     * One gate run against one port, with the clock and the sleep injected.
     *
     * The single measurement path: [prove] and both gates of a deploy call it, so
     * "the gate passed" cannot mean two different things depending on who asked.
     */
    private fun measure(
        spec: AppSpec,
        port: Int,
        required: Int,
        graceMs: Long,
        intervalMs: Long,
        alive: () -> Boolean
    ): GateVerdict {
        val gate = HealthGate(
            required = required.coerceIn(1, HealthGate.MAX_REQUIRED),
            graceMs = graceMs,
            clock = clock
        )
        gate.open(clock())
        return HealthGateRunner.run(
            gate = gate,
            probe = { AppProbe.get(port, spec.healthPath, spec.restart.healthTimeoutMs) },
            alive = alive,
            nap = { delayMs -> runCatching { Thread.sleep(delayMs) } },
            intervalMs = intervalMs,
            clock = clock
        )
    }

    private fun recordGate(id: String, verdict: GateVerdict) {
        synchronized(lock) {
            gates[id] = verdict
            bufferFor(id).append("gate: ${verdict.code} (${verdict.detail})")
        }
        logSink("apps: $id gate ${verdict.code}")
    }

    private fun gateAnswer(id: String, verdict: GateVerdict): Map<String, Any?> = linkedMapOf(
        "ok" to verdict.proven,
        "id" to id,
        "outcome" to verdict.outcome.name,
        "code" to verdict.code,
        "proven" to verdict.proven,
        "probes" to verdict.probes,
        "successes" to verdict.successes,
        "elapsedMs" to verdict.elapsedMs,
        "detail" to verdict.detail
    )

    /**
     * Rolls one program back to its previous release (T-03).
     *
     * The program is stopped before the files are replaced and started again
     * afterwards, because the launcher runs from `app/` and a rollback rewrites
     * exactly that directory. When the start fails (a release whose entry point
     * is missing, say) the rollback is still reported as done and the failure is
     * reported beside it — the version did change, and pretending otherwise
     * would hide which one is on disk.
     */
    fun rollback(id: String): Map<String, Any?> {
        if (registry.get(id) == null) return error("UNKNOWN_APP", id)
        val wasRunning = isAlive(id)
        if (wasRunning) stop(id)
        val result = ReleaseStore.rollback(AppLayout(rootDir, id), clock())
        val started = if (wasRunning) start(id) else null
        return releaseResult(id, "rolled back to", result, started)
    }

    private fun isAlive(id: String): Boolean = synchronized(lock) {
        running[id]?.process?.isAlive == true
    }

    /**
     * One shape for every release action: a success names the new order, a
     * refusal is a stable code, and a restart that failed is attached rather
     * than folded into the answer.
     */
    private fun releaseResult(
        id: String,
        past: String,
        result: ReleaseStore.Result,
        started: Map<String, Any?>?
    ): Map<String, Any?> = when (result) {
        is ReleaseStore.Result.Ok -> {
            synchronized(lock) {
                bufferFor(id).append("release: $past ${result.version} (current=${result.current})")
            }
            val payload = linkedMapOf<String, Any?>(
                "ok" to true,
                "id" to id,
                "version" to result.version,
                "current" to result.current,
                "previous" to result.previous,
                "bytes" to result.bytes,
                "files" to result.files,
                "reclaimed" to result.reclaimed
            )
            if (started != null) payload["start"] = started
            payload
        }
        is ReleaseStore.Result.Refused -> {
            synchronized(lock) { bufferFor(id).append("release: ${result.code}") }
            error(result.code, id)
        }
    }

    fun uninstall(id: String): Boolean {
        stop(id)
        synchronized(lock) {
            supervisors.remove(id)
            buffers.remove(id)
            ports.remove(id)
        }
        val removed = registry.remove(id)
        if (removed) AppLayout(rootDir, id).wipe()
        return removed
    }

    /**
     * The loopback port of a program that is *actually running* (T-16).
     *
     * Deliberately not "the port this program was allocated": a program in
     * `BACKOFF` or `QUARANTINED` still remembers a port, and proxying to it
     * would wait on a socket nobody is listening on. Null means "no bridge".
     */
    fun runningPort(id: String): Int? = synchronized(lock) {
        val entry = running[id] ?: return@synchronized null
        if (!entry.process.isAlive) return@synchronized null
        ports[id]
    }

    /** How many programs are running right now (D130: the wake-lock reason). */
    fun activeCount(): Int = synchronized(lock) {
        running.values.count { it.process.isAlive }
    }

    /** Called on every supervisor tick; cheap when nothing needs attention. */
    fun tick(now: Long = clock()) {
        val work = ArrayList<Pair<AppSpec, AppSupervisor>>()
        synchronized(lock) {
            for ((id, entry) in running.entries.toList()) {
                if (!entry.process.isAlive) {
                    val supervisor = supervisors[id] ?: continue
                    val directive = supervisor.onExit(exitCodeOf(entry.process), now)
                    closeEntry(entry)
                    running.remove(id)
                    when (directive) {
                        is AppDirective.Relaunch -> {
                            bufferFor(id).append("supervisor: exited; retrying in ${directive.delayMs} ms")
                            scheduleRelaunch(id, now + directive.delayMs)
                        }
                        is AppDirective.Quarantine -> {
                            bufferFor(id).append("supervisor: quarantined after ${supervisor.crashCount()} crashes")
                            logSink("apps: $id quarantined")
                        }
                        is AppDirective.Halt, is AppDirective.None -> Unit
                        is AppDirective.Launch -> Unit
                    }
                }
            }
            for ((id, at) in relaunchDue()) {
                val spec = registry.get(id) ?: continue
                val supervisor = supervisors[id] ?: continue
                if (supervisor.state != AppState.BACKOFF) continue
                if (at > now) continue
                work.add(spec to supervisor)
            }
        }
        for ((spec, supervisor) in work) {
            synchronized(lock) {
                if (supervisor.state != AppState.BACKOFF) return@synchronized
                if (running.containsKey(spec.id)) return@synchronized
                val directive = supervisor.startRequested()
                if (directive is AppDirective.Launch) {
                    launchLocked(spec, AppLayout(rootDir, spec.id), supervisor)
                }
            }
        }
        scheduleHealthChecks(now)
    }

    fun shutdown() {
        stopped.set(true)
        synchronized(lock) {
            for ((id, entry) in running.entries.toList()) {
                terminate(entry)
                supervisors[id]?.onStopped()
            }
            running.clear()
            relaunch.clear()
        }
        runCatching { probe.shutdownNow() }
    }

    // --------------------------------------------------------------------- status

    fun status(): Map<String, Any?> {
        val apps = ArrayList<Map<String, Any?>>(registry.specs.size)
        synchronized(lock) {
            for (spec in registry.specs) {
                val supervisor = supervisors[spec.id]
                val entry = running[spec.id]
                apps.add(
                    linkedMapOf(
                        "id" to spec.id,
                        "title" to spec.title,
                        "entry" to spec.entry,
                        "enabled" to spec.enabled,
                        "state" to (supervisor?.state?.name ?: AppState.STOPPED.name),
                        "health" to (supervisor?.health?.name ?: AppHealth.UNKNOWN.name),
                        "port" to supervisor?.port,
                        "pid" to supervisor?.pid,
                        "restarts" to (supervisor?.restarts ?: 0),
                        "crashes" to (supervisor?.crashCount() ?: 0),
                        "lastExitCode" to supervisor?.lastExitCode,
                        "quarantineReason" to supervisor?.quarantineReason,
                        "backend" to when (spec.backend) {
                            is AppBackend.Sqlite -> "sqlite"
                            is AppBackend.Pglite -> "pglite"
                            is AppBackend.None -> "none"
                        },
                        "alive" to (entry?.process?.isAlive ?: false),
                        "logLines" to (buffers[spec.id]?.size() ?: 0),
                        "secretUnreadable" to registry.unreadableSecrets(spec.id),
                        "backups" to backups(spec.id).size,
                        // T-03: the version that is live, read from the pointer
                        // file rather than remembered, so a cold start reports
                        // what is actually on disk.
                        "current" to ReleaseStore.pointers(AppLayout(rootDir, spec.id)).current,
                        // T-04: the last measured gate, or null when none ran.
                        // It is never inferred from state or health: a program
                        // that restarted has not re-proven the release it is on.
                        "gate" to gates[spec.id]?.let { verdict ->
                            linkedMapOf(
                                "outcome" to verdict.outcome.name,
                                "code" to verdict.code,
                                "proven" to verdict.proven,
                                "elapsedMs" to verdict.elapsedMs
                            )
                        }
                    )
                )
            }
        }
        val loadError = registry.loadError
        return linkedMapOf(
            "count" to apps.size,
            "runtimePresent" to (runtime.missing() == null),
            "maxApps" to AppRegistry.MAX_APPS,
            "portRange" to "${AppPorts.AUTO_RANGE.first}-${AppPorts.AUTO_RANGE.last}",
            "loadError" to loadError,
            "apps" to apps
        )
    }

    fun logs(id: String, limit: Int): Map<String, Any?> = synchronized(lock) {
        if (registry.get(id) == null) return@synchronized error("UNKNOWN_APP", id)
        val entries = bufferFor(id).snapshot(limit.coerceIn(1, AppLogBuffer.DEFAULT_MAX_LINES))
        linkedMapOf(
            "id" to id,
            "lines" to entries.map { mapOf("at" to it.at, "text" to it.text) }
        )
    }

    // -------------------------------------------------------------------- internals

    private val relaunch = HashMap<String, Long>()

    private fun relaunchDue(): List<Pair<String, Long>> =
        relaunch.entries.toList().map { it.key to it.value }

    private fun scheduleRelaunch(id: String, at: Long) {
        relaunch[id] = at
    }

    private fun launchLocked(spec: AppSpec, layout: AppLayout, supervisor: AppSupervisor) {
        val port = ports[spec.id] ?: return
        relaunch.remove(spec.id)
        val launch = runCatching { AppLauncher.build(runtime, spec, layout, port) }.getOrElse { e ->
            bufferFor(spec.id).append("supervisor: cannot build launch (${e.javaClass.simpleName})")
            supervisor.onExit(-1, clock())
            return
        }
        val process = start(launch) ?: run {
            bufferFor(spec.id).append("supervisor: cannot start")
            val directive = supervisor.onExit(-1, clock())
            if (directive is AppDirective.Relaunch) scheduleRelaunch(spec.id, clock() + directive.delayMs)
            return
        }

        val buffer = bufferFor(spec.id)
        val writer = runCatching {
            OutputStreamWriter(java.io.FileOutputStream(layout.logFile(), true), Charsets.UTF_8)
        }.getOrNull()
        val reader = pump(process, spec.id, buffer, writer)
        supervisors[spec.id] = supervisor
        running[spec.id] = Running(process, listOf(reader), buffer, writer)
        supervisor.onLaunched(pid(process), clock())
        buffer.append("supervisor: started (${launch.argv.size - 1} arguments, port $port)")
        logSink("apps: ${spec.id} started on 127.0.0.1:$port")
    }

    /**
     * Launches one program from [codeDir] (T-11: `app/` or a staging tree).
     *
     * Deliberately **not** registered in [running]: a deploy candidate is not the
     * program, and the supervisor, the status document and the gateway must not
     * see it as one. The caller owns the process and kills it.
     */
    private fun spawn(spec: AppSpec, layout: AppLayout, port: Int, codeDir: File, label: String): Process? {
        val launch = runCatching { AppLauncher.build(runtime, spec, layout, port, codeDir) }
            .getOrElse { failure ->
                synchronized(lock) {
                    bufferFor(spec.id)
                        .append("deploy: cannot build the candidate (${failure.javaClass.simpleName})")
                }
                return null
            }
        val process = start(launch) ?: run {
            synchronized(lock) { bufferFor(spec.id).append("deploy: cannot start the candidate") }
            return null
        }
        val buffer = synchronized(lock) { bufferFor(spec.id) }
        pump(process, spec.id, buffer, null, label)
        return process
    }

    /** The one `ProcessBuilder` call, shared by a live start and a deploy candidate. */
    private fun start(launch: AppLauncher.Launch): Process? {
        val builder = ProcessBuilder(launch.argv)
        builder.directory(File(launch.workingDirectory))
        builder.environment().clear()
        builder.environment().putAll(launch.environment)
        builder.redirectErrorStream(true)
        return runCatching { builder.start() }.getOrNull()
    }

    private fun pump(
        process: Process,
        id: String,
        buffer: AppLogBuffer,
        writer: java.io.Writer?,
        label: String = ""
    ): Thread = Thread({
        try {
            BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    val clean = AppLogBuffer.normalise(line)
                    buffer.append(label + clean)
                    runCatching { writer?.write(clean + "\n") }
                    line = reader.readLine()
                }
            }
        } catch (_: Exception) {
            // pipe closed during shutdown
        }
    }, "grom-app-$id").apply {
        isDaemon = true
        start()
    }

    private fun terminate(entry: Running) {
        runCatching { entry.process.destroy() }
        val deadline = System.currentTimeMillis() + STOP_GRACE_MS
        while (entry.process.isAlive && System.currentTimeMillis() < deadline) {
            Thread.sleep(50)
        }
        if (entry.process.isAlive) runCatching { entry.process.destroyForcibly() }
        closeEntry(entry)
    }

    private fun closeEntry(entry: Running) {
        runCatching { entry.logWriter?.flush() }
        runCatching { entry.logWriter?.close() }
        entry.readers.forEach { it.interrupt() }
    }

    private fun bufferFor(id: String): AppLogBuffer =
        buffers.getOrPut(id) { AppLogBuffer() }

    private fun isFree(port: Int): Boolean = try {
        ServerSocket().use { socket ->
            socket.reuseAddress = false
            socket.bind(InetSocketAddress("127.0.0.1", port))
            true
        }
    } catch (_: Exception) {
        false
    }

    private fun pid(process: Process): Long? = runCatching {
        val field = process.javaClass.getMethod("pid")
        (field.invoke(process) as? Long)
    }.getOrNull()

    private fun exitCodeOf(process: Process): Int? =
        runCatching { process.exitValue() }.getOrNull()

    private fun newProbeExecutor(): ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "grom-apps-probe").apply { isDaemon = true }
        }

    /**
     * Health is probed off the supervisor thread: a program that accepts a
     * connection and never answers must not be able to stall every other
     * program's supervision.
     */
    private fun scheduleHealthChecks(now: Long) {
        val due = ArrayList<Pair<AppSpec, Int>>()
        synchronized(lock) {
            for ((id, entry) in running) {
                val spec = registry.get(id) ?: continue
                val supervisor = supervisors[id] ?: continue
                if (supervisor.state != AppState.RUNNING) continue
                if (now - entry.lastHealthAt < spec.restart.healthIntervalMs) continue
                entry.lastHealthAt = now
                due.add(spec to (ports[id] ?: continue))
            }
        }
        for ((spec, port) in due) {
            runCatching {
                probe.execute { probeOnce(spec, port) }
            }
        }
    }

    private fun probeOnce(spec: AppSpec, port: Int) {
        if (stopped.get()) return
        val up = AppProbe.get(port, spec.healthPath, spec.restart.healthTimeoutMs)
        val directive = synchronized(lock) {
            val supervisor = supervisors[spec.id] ?: return
            if (supervisor.state != AppState.RUNNING) return
            bufferFor(spec.id).append(
                if (up) "health: up" else "health: no answer on 127.0.0.1:$port${spec.healthPath}"
            )
            supervisor.onHealth(up, clock())
        }
        when (directive) {
            is AppDirective.Relaunch -> synchronized(lock) {
                running[spec.id]?.let { terminate(it) }
                running.remove(spec.id)
                scheduleRelaunch(spec.id, clock() + directive.delayMs)
            }
            is AppDirective.Quarantine -> synchronized(lock) {
                running[spec.id]?.let { terminate(it) }
                running.remove(spec.id)
                bufferFor(spec.id).append("supervisor: quarantined (health)")
            }
            is AppDirective.Halt -> synchronized(lock) {
                running[spec.id]?.let { terminate(it) }
                running.remove(spec.id)
            }
            else -> Unit
        }
    }

    private fun ok(id: String, state: String, port: Int? = null): Map<String, Any?> =
        linkedMapOf("ok" to true, "id" to id, "state" to state, "port" to port)

    private fun error(code: String, id: String): Map<String, Any?> =
        linkedMapOf("ok" to false, "id" to id, "code" to code)

    companion object {
        const val STOP_GRACE_MS: Long = 2_000
    }
}

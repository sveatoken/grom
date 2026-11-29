// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import java.io.File

/**
 * Where one application lives on disk, and what environment it sees (D126).
 *
 * Every application owns a directory tree and nothing else:
 *
 * ```
 * files/grom/apps/<id>/
 *   app/     the program and its node_modules (read by the runtime)
 *   data/    writable state, including the database
 *   logs/    the supervisor's own log file
 * ```
 *
 * The separation matters because the alternative — one shared directory with a
 * prefix per program — makes `..` the only isolation boundary.
 */
class AppLayout(val root: File, val id: String) {

    val home: File get() = File(root, id)
    val appDir: File get() = File(home, APP)
    val dataDir: File get() = File(home, DATA)
    val logsDir: File get() = File(home, LOGS)

    fun entryFile(spec: AppSpec): File = File(appDir, spec.entry)

    fun logFile(): File = File(logsDir, "app.log")

    /** Creates the tree; returns the first directory that could not be made. */
    fun ensure(): File? {
        for (dir in listOf(home, appDir, dataDir, logsDir)) {
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return dir
        }
        return null
    }

    /**
     * The environment a hosted program receives.
     *
     * Built from an **empty** base on purpose. Inheriting the server's
     * environment would hand every program the server's own `PATH`, its
     * `HOME`, and anything an operator exported into the app process — that is
     * not isolation, it is a shared shell.
     *
     * Only names the supervisor owns and the operator declared are present.
     */
    fun environment(spec: AppSpec, port: Int, backend: AppBackend): Map<String, String> {
        val env = LinkedHashMap<String, String>()
        env["PATH"] = "/system/bin:/system/xbin"
        env["HOME"] = dataDir.absolutePath
        env["TMPDIR"] = dataDir.absolutePath
        env[ENV_ID] = spec.id
        env[ENV_PORT] = port.toString()
        env[ENV_DATA] = dataDir.absolutePath
        env[ENV_LOG] = logFile().absolutePath
        when (backend) {
            is AppBackend.Sqlite -> {
                env[ENV_DB] = dbFile().absolutePath
                env[ENV_DB_URL] = "sqlite:$ENV_DB"
            }
            is AppBackend.Pglite -> {
                env[ENV_DB] = pgDir().absolutePath
                env[ENV_DB_URL] = "pglite:$ENV_DB"
            }
            is AppBackend.None -> Unit
        }
        // Declared values are applied last but cannot overwrite the reserved
        // names: the validator refuses those, so this is belt and braces.
        for ((name, value) in spec.env) {
            if (name.startsWith(ENV_PREFIX)) continue
            env[name] = value
        }
        return env
    }

    fun dbFile(): File = File(dataDir, "app.db")

    fun pgDir(): File = File(dataDir, "pg")

    /** Deletes the application's tree. Returns false when something survived. */
    fun wipe(): Boolean = !home.exists() || home.deleteRecursively()

    companion object {
        const val APP: String = "app"
        const val DATA: String = "data"
        const val LOGS: String = "logs"

        const val ENV_PREFIX: String = "GROM_APP_"
        const val ENV_ID: String = "GROM_APP_ID"
        const val ENV_PORT: String = "GROM_APP_PORT"
        const val ENV_DATA: String = "GROM_APP_DATA"
        const val ENV_DB: String = "GROM_APP_DB"
        const val ENV_DB_URL: String = "GROM_APP_DB_URL"
        const val ENV_LOG: String = "GROM_APP_LOG"
    }
}

/**
 * Why one backend and not another (D127).
 *
 * The decision is written down as a decision — not as an `if` inside a loader —
 * because the answer is a measured trade-off (RAM, boot time, SQL dialect), and
 * an operator deserves to know which side of it they are on.
 */
object AppBackendDecision {

    data class Verdict(
        val backend: AppBackend,
        val reason: String,
        val postgresWire: Boolean,
        val approxRssMb: Int,
        val approxBootMs: Int
    )

    fun verdict(wantsPostgresSql: Boolean, needsLowMemory: Boolean): Verdict = when {
        wantsPostgresSql && !needsLowMemory -> Verdict(
            AppBackend.Pglite,
            "PostgreSQL SQL, in-process, no daemon",
            postgresWire = true,
            approxRssMb = 310,
            approxBootMs = 14_000
        )
        wantsPostgresSql -> Verdict(
            AppBackend.Sqlite,
            "PostgreSQL SQL requested but memory budget is tight; SQLite keeps the process small",
            postgresWire = false,
            approxRssMb = 43,
            approxBootMs = 60
        )
        else -> Verdict(
            AppBackend.Sqlite,
            "the smallest durable store that needs no daemon",
            postgresWire = false,
            approxRssMb = 43,
            approxBootMs = 60
        )
    }
}

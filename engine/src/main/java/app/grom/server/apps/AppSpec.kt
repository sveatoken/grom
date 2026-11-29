// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

/**
 * The definition of one Node program Grom hosts (D126).
 *
 * Pure Kotlin: the Android layer only turns an accepted [AppSpec] into a
 * process, so everything that can be wrong with a definition is decided here
 * and tested on the JVM (D30).
 *
 * The entry point is a path inside the application's own directory, never an
 * absolute path and never a wildcard. Grom runs it with the Node runtime that
 * already ships in the APK native library — it does not exec files from
 * app-private storage, which Android denies for apps targeting API 29+.
 */
data class AppSpec(
    val id: String,
    val title: String,
    val entry: String,
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    /**
     * Environment names whose value is sealed at rest (D128).
     *
     * The value stays in [env] so a program still receives one map, but the
     * registry writes these ones through `SecretBox` and never as plaintext.
     * A name that is not in [env] is a definition error, not a no-op.
     */
    val secretEnv: Set<String> = emptySet(),
    val port: PortMode = PortMode.Auto,
    val healthPath: String = DEFAULT_HEALTH_PATH,
    val restart: RestartPolicy = RestartPolicy(),
    val backend: AppBackend = AppBackend.None,
    val enabled: Boolean = true
) {
    companion object {
        const val DEFAULT_HEALTH_PATH: String = "/"

        /** Long enough for a folder name, short enough to stay readable in a list. */
        const val ID_MIN: Int = 3
        const val ID_MAX: Int = 48
        const val TITLE_MAX: Int = 64
        const val ENTRY_MAX: Int = 128
        const val ARG_MAX: Int = 256
        const val MAX_ARGS: Int = 32
        const val MAX_ENV: Int = 64
        const val ENV_VALUE_MAX: Int = 1024

        val ID_PATTERN = Regex("^[a-z][a-z0-9-]{2,47}$")
        val ENV_NAME_PATTERN = Regex("^[A-Z][A-Z0-9_]{0,63}$")

        /**
         * Names an application may not set itself.
         *
         * `GROM_APP_*` is how the supervisor tells a program which port and
         * data directory it owns; letting a definition overwrite them would let
         * one application aim another application's data directory. The loader
         * variables are refused for the same reason a shared library path is
         * refused: they change what code runs, not what the program does.
         */
        val RESERVED_ENV: Set<String> = setOf(
            "GROM_APP_ID",
            "GROM_APP_PORT",
            "GROM_APP_DATA",
            "GROM_APP_DB",
            "GROM_APP_DB_URL",
            "GROM_APP_LOG",
            "PATH",
            "HOME",
            "LD_PRELOAD",
            "LD_LIBRARY_PATH",
            "NODE_OPTIONS"
        )
    }
}

/** Where the listening port comes from. */
sealed interface PortMode {
    /** Allocated from [AppPorts.AUTO_RANGE] and remembered across restarts. */
    data object Auto : PortMode

    /** An operator's explicit choice; a taken port is named, never replaced. */
    data class Fixed(val port: Int) : PortMode
}

/**
 * How hard the supervisor tries to keep a program alive (S3-R017 pattern).
 *
 * The values are deliberately conservative: a program that crashes three times
 * in ten minutes is broken, and restarting it every second only burns battery.
 */
data class RestartPolicy(
    val enabled: Boolean = true,
    val crashWindowMs: Long = 10 * 60_000,
    val crashThreshold: Int = 3,
    val backoffScheduleMs: List<Long> = listOf(1_000, 2_000, 4_000, 8_000, 15_000),
    val healthyResetMs: Long = 60_000,
    val healthIntervalMs: Long = 30_000,
    val healthTimeoutMs: Long = 2_000,
    val unhealthyThreshold: Int = 3
) {
    companion object {
        val VALIDATED: RestartPolicy = RestartPolicy()

        fun isValid(candidate: RestartPolicy): Boolean =
            candidate.crashWindowMs in 1_000..86_400_000 &&
                candidate.crashThreshold in 1..20 &&
                candidate.healthyResetMs in 1_000..86_400_000 &&
                candidate.healthIntervalMs in 1_000..3_600_000 &&
                candidate.healthTimeoutMs in 100..30_000 &&
                candidate.unhealthyThreshold in 1..20 &&
                candidate.backoffScheduleMs.isNotEmpty() &&
                candidate.backoffScheduleMs.size <= 10 &&
                candidate.backoffScheduleMs.all { it in 0..600_000 }
    }
}

/** Which database, if any, the supervisor prepares for the program (D127). */
sealed interface AppBackend {
    /** The program manages its own storage. */
    data object None : AppBackend

    /** A file per application under `data/app.db`, through `node:sqlite`. */
    data object Sqlite : AppBackend

    /** A managed PGlite cluster (PostgreSQL in WebAssembly) under `data/pg`. */
    data object Pglite : AppBackend
}

/** Stable validation codes (S2-R030 pattern: a code, never a sentence). */
object AppCodes {
    const val BAD_APP_ID = "BAD_APP_ID"
    const val BAD_TITLE = "BAD_TITLE"
    const val BAD_ENTRY = "BAD_ENTRY"
    const val BAD_ARGS = "BAD_ARGS"
    const val BAD_ENV_NAME = "BAD_ENV_NAME"
    const val BAD_ENV_VALUE = "BAD_ENV_VALUE"
    const val RESERVED_ENV = "RESERVED_ENV"
    const val BAD_SECRET_NAME = "BAD_SECRET_NAME"
    const val SECRET_UNREADABLE = "APP_SECRET_UNREADABLE"
    const val BAD_PORT = "BAD_APP_PORT"
    const val BAD_HEALTH_PATH = "BAD_HEALTH_PATH"
    const val BAD_RESTART_POLICY = "BAD_RESTART_POLICY"
    const val DUPLICATE_ID = "DUPLICATE_APP_ID"
    const val TOO_MANY_APPS = "TOO_MANY_APPS"
    const val PORT_RANGE_EXHAUSTED = "PORT_RANGE_EXHAUSTED"
    const val ENTRY_MISSING = "APP_ENTRY_MISSING"
    const val RUNTIME_MISSING = "APP_RUNTIME_MISSING"
    const val START_TIMEOUT = "APP_START_TIMEOUT"
    const val QUARANTINED = "APP_QUARANTINED"
    const val PORTS_BUSY = "APP_PORTS_BUSY"
}

/**
 * Result of validating a definition.
 *
 * A rejected definition carries the offending field so a UI can point at the
 * input instead of repeating "invalid".
 */
sealed interface SpecResult {
    data class Ok(val spec: AppSpec) : SpecResult

    data class Invalid(val code: String, val field: String) : SpecResult
}

/** Validation that runs before anything touches the filesystem (D126). */
object AppSpecValidator {

    fun validate(raw: AppSpec): SpecResult {
        val id = raw.id.trim()
        if (!AppSpec.ID_PATTERN.matches(id)) {
            return SpecResult.Invalid(AppCodes.BAD_APP_ID, "id")
        }

        val title = raw.title.trim()
        if (title.isEmpty() || title.length > AppSpec.TITLE_MAX || hasControl(title)) {
            return SpecResult.Invalid(AppCodes.BAD_TITLE, "title")
        }

        val entryError = entryError(raw.entry)
        if (entryError != null) return SpecResult.Invalid(AppCodes.BAD_ENTRY, "entry")

        if (raw.args.size > AppSpec.MAX_ARGS) {
            return SpecResult.Invalid(AppCodes.BAD_ARGS, "args")
        }
        for (arg in raw.args) {
            if (arg.length > AppSpec.ARG_MAX || hasControl(arg)) {
                return SpecResult.Invalid(AppCodes.BAD_ARGS, "args")
            }
        }

        if (raw.env.size > AppSpec.MAX_ENV) {
            return SpecResult.Invalid(AppCodes.BAD_ENV_NAME, "env")
        }
        for ((name, value) in raw.env) {
            if (!AppSpec.ENV_NAME_PATTERN.matches(name)) {
                return SpecResult.Invalid(AppCodes.BAD_ENV_NAME, "env.$name")
            }
            if (name in AppSpec.RESERVED_ENV) {
                return SpecResult.Invalid(AppCodes.RESERVED_ENV, "env.$name")
            }
            if (value.length > AppSpec.ENV_VALUE_MAX || hasControl(value)) {
                return SpecResult.Invalid(AppCodes.BAD_ENV_VALUE, "env.$name")
            }
        }

        for (name in raw.secretEnv) {
            if (!AppSpec.ENV_NAME_PATTERN.matches(name) || name !in raw.env) {
                return SpecResult.Invalid(AppCodes.BAD_SECRET_NAME, "secretEnv")
            }
            if (name in AppSpec.RESERVED_ENV) {
                return SpecResult.Invalid(AppCodes.RESERVED_ENV, "env.$name")
            }
        }

        when (val p = raw.port) {
            is PortMode.Auto -> Unit
            is PortMode.Fixed ->
                if (p.port !in 1024..65535) {
                    return SpecResult.Invalid(AppCodes.BAD_PORT, "port")
                }
        }

        val health = raw.healthPath
        if (health.isEmpty() || health.length > 256 || !health.startsWith("/") ||
            hasControl(health) || health.any { it.isWhitespace() }
        ) {
            return SpecResult.Invalid(AppCodes.BAD_HEALTH_PATH, "healthPath")
        }

        if (!RestartPolicy.isValid(raw.restart)) {
            return SpecResult.Invalid(AppCodes.BAD_RESTART_POLICY, "restart")
        }

        return SpecResult.Ok(raw.copy(id = id, title = title))
    }

    /**
     * The entry is relative, stays inside the application directory, and names
     * a script. `..`, an absolute path and a bare directory are all rejected:
     * the entry is the one place a definition can point at another one's files.
     */
    private fun entryError(entry: String): String? {
        if (entry.isEmpty() || entry.length > AppSpec.ENTRY_MAX) return "empty"
        if (hasControl(entry)) return "control"
        if (entry.any { it.isWhitespace() }) return "whitespace"
        if (entry.startsWith("/") || entry.startsWith("~")) return "absolute"
        if (entry.contains('\\')) return "separator"
        val segments = entry.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return "segment"
        if (!(entry.endsWith(".js") || entry.endsWith(".mjs") || entry.endsWith(".cjs"))) return "kind"
        return null
    }

    private fun hasControl(text: String): Boolean = text.any { it < ' ' || it == '\u007f' }
}

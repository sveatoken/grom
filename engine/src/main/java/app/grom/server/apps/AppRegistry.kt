// SPDX-License-Identifier: Apache-2.0
package app.grom.server.apps

import app.grom.server.http.Json
import app.grom.server.http.JsonParser
import app.grom.server.store.SecretBox
import java.io.File

/**
 * The installed applications (D126).
 *
 * Persisted as one JSON document, written atomically (temp file + rename), so a
 * process that dies mid-write leaves the previous registry intact instead of a
 * truncated list.
 *
 * A corrupt registry refuses to load and is reported; it is never replaced with
 * an empty list, because "the operator's applications vanished" and "the file
 * is unreadable" must not look the same (D121).
 *
 * Environment values listed in [AppSpec.secretEnv] are written through
 * `SecretBox` (D128), so the document that sits on disk never contains the
 * credential itself. A value that cannot be unsealed is **named** rather than
 * silently dropped: a program that starts with a missing API key would fail
 * later, in a place that looks like a program bug instead of a key problem.
 */
class AppRegistry(
    private val file: File,
    private val secretBox: SecretBox? = null
) {

    var specs: List<AppSpec> = emptyList()
        private set

    var loadError: String? = null
        private set

    private val unreadable = HashMap<String, List<String>>()

    /** Secret names whose sealed value could not be opened, for one program. */
    fun unreadableSecrets(id: String): List<String> = unreadable[id].orEmpty()

    fun load(): List<AppSpec> {
        unreadable.clear()
        if (!file.isFile) {
            specs = emptyList()
            loadError = null
            return specs
        }
        val text = runCatching { file.readText() }.getOrElse {
            loadError = "unreadable"
            specs = emptyList()
            return specs
        }
        val parsed = JsonParser.parseObjectOrNull(text)
        if (parsed == null) {
            loadError = "unreadable"
            specs = emptyList()
            return specs
        }
        val raw = parsed["apps"]
        if (raw !is List<*>) {
            loadError = "unreadable"
            specs = emptyList()
            return specs
        }
        val out = ArrayList<AppSpec>(raw.size)
        for (item in raw) {
            val id = (item as? Map<*, *>)?.get("id") as? String
            val failures = ArrayList<String>()
            val spec = decode(item, secretBox, failures) ?: continue
            if (failures.isNotEmpty() && id != null) unreadable[id] = failures.toList()
            // A secret that could not be opened is reported separately, so the
            // definition still validates and the operator can still see (and
            // repair) the program instead of it vanishing from the list.
            val result = AppSpecValidator.validate(
                spec.copy(secretEnv = spec.secretEnv.filter { it in spec.env }.toSet())
            )
            if (result is SpecResult.Ok) out.add(result.spec)
        }
        specs = out
        loadError = null
        return specs
    }

    /**
     * Adds or replaces one definition.
     *
     * Replacement is by id: two definitions cannot disagree about who owns a
     * port or a directory.
     */
    fun upsert(spec: AppSpec): SpecResult {
        val result = AppSpecValidator.validate(spec)
        if (result !is SpecResult.Ok) return result
        val accepted = result.spec
        val next = specs.filter { it.id != accepted.id } + accepted
        if (next.size > MAX_APPS) {
            return SpecResult.Invalid(AppCodes.TOO_MANY_APPS, "apps")
        }
        if (!write(next)) {
            return SpecResult.Invalid("APP_REGISTRY_WRITE_FAILED", "apps")
        }
        specs = next
        unreadable.remove(accepted.id)
        return SpecResult.Ok(accepted)
    }

    fun remove(id: String): Boolean {
        val next = specs.filter { it.id != id }
        if (next.size == specs.size) return false
        if (!write(next)) return false
        specs = next
        unreadable.remove(id)
        return true
    }

    fun get(id: String): AppSpec? = specs.firstOrNull { it.id == id }

    private fun write(list: List<AppSpec>): Boolean {
        val encoded = ArrayList<Map<String, Any?>>(list.size)
        for (spec in list) encoded.add(encode(spec, secretBox) ?: return false)
        val doc = mapOf("version" to 1, "apps" to encoded)
        val text = Json.encode(doc)
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) return false
        val temp = File(file.absolutePath + ".tmp")
        return runCatching {
            temp.writeText(text)
            if (file.exists()) file.delete()
            temp.renameTo(file)
        }.getOrDefault(false)
    }

    companion object {
        const val FILE_NAME: String = "apps.json"
        const val MAX_APPS: Int = 16

        /**
         * Encodes one definition; `null` means a declared secret could not be
         * sealed, and the caller must refuse the write rather than store it in
         * the clear.
         */
        fun encode(spec: AppSpec, secretBox: SecretBox?): Map<String, Any?>? {
            val env = LinkedHashMap<String, Any?>(spec.env.size)
            for ((name, value) in spec.env) {
                env[name] = if (name in spec.secretEnv) {
                    val sealed = runCatching { secretBox?.seal(value) }.getOrNull()
                    sealed?.takeIf { it.isNotEmpty() }?.let { mapOf("sealed" to it) } ?: return null
                } else {
                    value
                }
            }
            return mapOf(
                "id" to spec.id,
                "title" to spec.title,
                "entry" to spec.entry,
                "args" to spec.args,
                "env" to env,
                "secretEnv" to spec.secretEnv.sorted(),
                "port" to when (val p = spec.port) {
                    is PortMode.Auto -> "auto"
                    is PortMode.Fixed -> p.port.toString()
                },
                "healthPath" to spec.healthPath,
                "backend" to when (spec.backend) {
                    is AppBackend.Sqlite -> "sqlite"
                    is AppBackend.Pglite -> "pglite"
                    is AppBackend.None -> "none"
                },
                "enabled" to spec.enabled,
                "restart" to mapOf(
                    "enabled" to spec.restart.enabled,
                    "crashWindowMs" to spec.restart.crashWindowMs,
                    "crashThreshold" to spec.restart.crashThreshold,
                    "backoffScheduleMs" to spec.restart.backoffScheduleMs,
                    "healthyResetMs" to spec.restart.healthyResetMs,
                    "healthIntervalMs" to spec.restart.healthIntervalMs,
                    "healthTimeoutMs" to spec.restart.healthTimeoutMs,
                    "unhealthyThreshold" to spec.restart.unhealthyThreshold
                )
            )
        }

        @Suppress("UNCHECKED_CAST")
        fun decode(raw: Any?): AppSpec? = decode(raw, null, null)

        @Suppress("UNCHECKED_CAST")
        fun decode(
            raw: Any?,
            secretBox: SecretBox?,
            failures: MutableList<String>?
        ): AppSpec? {
            val map = raw as? Map<String, Any?> ?: return null
            val id = map["id"] as? String ?: return null
            val title = map["title"] as? String ?: return null
            val entry = map["entry"] as? String ?: return null
            val args = (map["args"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
            val envRaw = map["env"] as? Map<*, *> ?: emptyMap<String, Any?>()
            val env = LinkedHashMap<String, String>()
            for ((k, v) in envRaw) {
                if (k !is String) continue
                when (v) {
                    is String -> env[k] = v
                    is Map<*, *> -> {
                        val sealed = v["sealed"] as? String
                        val opened = sealed?.let { runCatching { secretBox?.open(it) }.getOrNull() }
                        if (opened != null) {
                            env[k] = opened
                        } else {
                            failures?.add(k)
                        }
                    }
                }
            }
            val secretEnv = (map["secretEnv"] as? List<*>)
                ?.mapNotNull { it as? String }
                ?.toSet()
                ?: emptySet()
            // A declared secret with no value (and no recorded failure) is a
            // definition that lost its key: it is a failure too.
            for (name in secretEnv) {
                if (name !in env && failures?.contains(name) != true) failures?.add(name)
            }
            val port = when (val p = map["port"]) {
                is String -> if (p == "auto") PortMode.Auto else (p.toIntOrNull()?.let { PortMode.Fixed(it) } ?: PortMode.Auto)
                is Number -> PortMode.Fixed(p.toInt())
                else -> PortMode.Auto
            }
            val healthPath = map["healthPath"] as? String ?: AppSpec.DEFAULT_HEALTH_PATH
            val backend = when (map["backend"] as? String) {
                "sqlite" -> AppBackend.Sqlite as AppBackend
                "pglite" -> AppBackend.Pglite as AppBackend
                else -> AppBackend.None as AppBackend
            }
            val enabled = map["enabled"] as? Boolean ?: true
            val restartMap = map["restart"] as? Map<*, *>
            val restart = if (restartMap == null) {
                RestartPolicy()
            } else {
                RestartPolicy(
                    enabled = restartMap["enabled"] as? Boolean ?: true,
                    crashWindowMs = (restartMap["crashWindowMs"] as? Number)?.toLong() ?: 600_000,
                    crashThreshold = (restartMap["crashThreshold"] as? Number)?.toInt() ?: 3,
                    backoffScheduleMs = (restartMap["backoffScheduleMs"] as? List<*>)
                        ?.mapNotNull { (it as? Number)?.toLong() }
                        ?: listOf(1_000, 2_000, 4_000, 8_000, 15_000),
                    healthyResetMs = (restartMap["healthyResetMs"] as? Number)?.toLong() ?: 60_000,
                    healthIntervalMs = (restartMap["healthIntervalMs"] as? Number)?.toLong() ?: 30_000,
                    healthTimeoutMs = (restartMap["healthTimeoutMs"] as? Number)?.toLong() ?: 2_000,
                    unhealthyThreshold = (restartMap["unhealthyThreshold"] as? Number)?.toInt() ?: 3
                )
            }
            return AppSpec(
                id = id,
                title = title,
                entry = entry,
                args = args,
                env = env,
                secretEnv = secretEnv,
                port = port,
                healthPath = healthPath,
                restart = restart,
                backend = backend,
                enabled = enabled
            )
        }
    }
}

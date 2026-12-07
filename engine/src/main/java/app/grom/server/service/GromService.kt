// SPDX-License-Identifier: Apache-2.0
package app.grom.server.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log
import app.grom.engine.R
import app.grom.server.ServerRuntime
import app.grom.server.apps.source.LocalSource
import app.grom.server.embed.EmbedNotification
import app.grom.server.embed.NotificationAction
import app.grom.server.http.ApiException
import app.grom.server.http.Json
import app.grom.server.http.JsonParser
import app.grom.sdk.ipc.IGromServer

/**
 * The server role's foreground service (D21, S4-R004…S4-R014).
 *
 * onBind applies the signature gate before handing out a Binder; a caller with
 * a different certificate gets `null` and never sees the interface.
 *
 * The service lives in :engine (D55) and is declared twice: privately by the
 * engine for embedded hosts, and publicly by the standalone server29 flavour.
 * The per-transaction signature check below is what actually protects the
 * Binder in both cases.
 */
class GromService : Service() {

    private lateinit var runtime: ServerRuntime
    private var foregroundStarted = false

    /**
     * The notification wording currently drawn (D116).
     *
     * Resolved once per start (and again after a control action), from the
     * host's request layered over the engine defaults. Never derived from
     * runtime state: a token, a port or an error message has no path into the
     * notification text.
     */
    @Volatile
    private var notificationSettings: EmbedNotification.Settings? = null

    /**
     * Set when a `Restart` from the notification did not bring the server back.
     *
     * The host's own text is replaced by one engine sentence then, because
     * leaving "your app is running" above a runtime that is not running is the
     * same class of lie the Doctor rules exist to prevent. It carries no
     * exception text: the app screen has the detail.
     */
    @Volatile
    private var lastActionFailed = false

    override fun onCreate() {
        super.onCreate()
        instance = this
        runtime = ServerRuntime(applicationContext, logSink = { line -> Log.i(TAG, line) })
        // The run marker (D83). Written before the service becomes foreground so
        // a process that dies during startup is still counted: this is one file
        // write, not a timer, and it is the only fact Doctor has to remember.
        runCatching { runtime.beginRunSession() }
            .onFailure { Log.w(TAG, "doctor marker could not be written") }
        // D116: the durable copy, because `onCreate` has no intent — a sticky
        // restart arrives with none and must still show the host's wording.
        applyNotificationSettings(null)
        startForegroundSafely()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // D116: a start delivered to a running service replaces the wording, so
        // a host that changed its notification sees it without a restart.
        applyNotificationSettings(intent)
        startForegroundSafely()
        refreshNotification()
        // D113: the host resolved the data plane port before asking for the
        // service, so the choice arrives with the start. It is applied *before*
        // `runtime.start()`: a fresh start then binds the chosen port once, and
        // a start delivered to a service that is already running moves the data
        // plane on its own (the control listener is not affected).
        //
        // A refusal here is not fatal to the server: the control plane is still
        // useful, and the port never moves silently. The data plane then fails
        // to bind on the old port, which the Doctor names as
        // DATA_PLANE_BIND_FAILED rather than a generic "not running".
        val requestedDataPlanePort = intent?.getIntExtra(EXTRA_DATA_PLANE_PORT, 0) ?: 0
        if (requestedDataPlanePort > 0) {
            runCatching { runtime.applyDataPlanePort(requestedDataPlanePort) }
                .onFailure {
                    Log.w(TAG, "data plane port refused: ${it.javaClass.simpleName}")
                }
        }
        return try {
            runtime.start()
            servingPort = runtime.port
            START_STICKY
        } catch (failure: Throwable) {
            // D85: name a port conflict instead of letting it look like a
            // signature or network problem. The code is already in lastError.
            Log.e(
                TAG,
                "server start refused: ${failure.javaClass.simpleName}" +
                    (runtime.lastError()?.let { " ($it)" } ?: "")
            )
            stopSelf()
            START_NOT_STICKY
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        // The caller identity is not reliable on the main thread, so the
        // signature check happens per transaction in the Stub below. The
        // signature-level permission on the standalone service declaration is
        // the first gate; this is the second.
        if (!runtime.isRunning()) {
            try {
                runtime.start()
                servingPort = runtime.port
            } catch (failure: Throwable) {
                Log.e(
                    TAG,
                    "server start refused during bind" +
                        (runtime.lastError()?.let { ": $it" } ?: "")
                )
                return null
            }
        }
        return binder
    }

    override fun onDestroy() {
        instance = null
        runtime.stop()
        servingPort = -1
        // A clean stop is recorded before the notification flush so the marker is
        // durable even if the flush runs out of window (D66, D83).
        runCatching { runtime.endRunSession() }
            .onFailure { Log.w(TAG, "doctor marker could not be closed") }
        // "Server stopped" is the one message that must beat process death: the
        // supervisor records it, the worker flushes here, and the wait is
        // bounded so Android's destroy window is respected (D66).
        runtime.flushNotifications(NOTIFY_FLUSH_MS)
        // After the flush, not before: the worker has finished sending, and it
        // must not outlive the service it belongs to (D66).
        runtime.closeNotifications()
        super.onDestroy()
    }

    private val binder: IGromServer.Stub = object : IGromServer.Stub() {
        override fun apiVersion(): Int {
            requireSameSigner()
            return runtime.apiVersion()
        }

        override fun healthJson(): String {
            requireSameSigner()
            return Json.encode(runtime.health())
        }

        override fun statusJson(): String {
            requireSameSigner()
            return Json.encode(runtime.status())
        }

        override fun auditTail(maxEntries: Int): String {
            requireSameSigner()
            return Json.encode(runtime.auditTail(maxEntries.coerceIn(1, 200)))
        }

        override fun restartAgent() = guard {
            requireSameSigner()
            runtime.restartAgent()
        }

        override fun resetAgent() = guard {
            requireSameSigner()
            runtime.resetAgent()
        }

        override fun rotateToken() = guard {
            requireSameSigner()
            runtime.rotateToken()
        }

        override fun reloadSuperServer() = guard {
            requireSameSigner()
            runtime.reloadSuperServer()
        }

        override fun superSaveConfig(json: String?): String {
            requireSameSigner()
            return try {
                Json.encode(runtime.saveSuperConfig(json))
            } catch (failure: ApiException) {
                // The screen's own code crosses the Binder, so a host can act on
                // PORT_CONFLICT or CREDENTIAL_REQUIRED instead of "it failed"
                // (D86, S4-R016).
                throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
            }
        }

        // ---------------------------------------------- API 10 (D94-D96)

        // ---------------------------------------------- API 16 (D148)

        override fun superProbeJson(): String {
            requireSameSigner()
            return Json.encode(runtime.probeDataPlane())
        }

        override fun aiStatusJson(): String {
            requireSameSigner()
            return runtime.aiStatusJson()
        }

        override fun aiSaveProviderJson(json: String?): String {
            requireSameSigner()
            return aiGuard { runtime.aiSaveProviderJson(json) }
        }

        override fun aiRemoveProvider(id: String?): String {
            requireSameSigner()
            return aiGuard { runtime.aiRemoveProvider(id.orEmpty()) }
        }

        override fun aiSaveModelJson(json: String?): String {
            requireSameSigner()
            return aiGuard { runtime.aiSaveModelJson(json) }
        }

        override fun aiRemoveModel(id: String?): String {
            requireSameSigner()
            return aiGuard { runtime.aiRemoveModel(id.orEmpty()) }
        }

        override fun aiConfigureJson(json: String?): String {
            requireSameSigner()
            return aiGuard { runtime.aiConfigureJson(json) }
        }

        override fun aiProbeProviderJson(providerId: String?): String {
            requireSameSigner()
            return aiGuard { runtime.aiProbeProviderJson(providerId.orEmpty()) }
        }

        // ------------------------------------ API 11 (D99-D101, server network)

        override fun meshStatusJson(): String {
            requireSameSigner()
            return runtime.meshStatusJson()
        }

        override fun meshConfigureJson(json: String?): String {
            requireSameSigner()
            return try {
                runtime.meshConfigureJson(json.orEmpty())
            } catch (failure: ApiException) {
                throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
            }
        }

        override fun meshScanJson(): String {
            requireSameSigner()
            return try {
                runtime.meshScanJson()
            } catch (failure: ApiException) {
                throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
            }
        }

        override fun meshRefreshJson(): String {
            requireSameSigner()
            return runtime.meshRefreshJson()
        }

        override fun meshSetSharesJson(json: String?): String {
            requireSameSigner()
            return try {
                runtime.meshSetSharesJson(json.orEmpty())
            } catch (failure: ApiException) {
                throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
            }
        }

        override fun meshCallJson(json: String?): String {
            requireSameSigner()
            return runtime.meshCallJson(json.orEmpty())
        }

        override fun appsStatusJson(): String {
            requireSameSigner()
            return Json.encode(runtime.appsStatus())
        }

        override fun appsActionJson(json: String?): String {
            requireSameSigner()
            val parsed = JsonParser.parseObjectOrNull(json.orEmpty())
            val id = parsed?.get("id") as? String
            val action = parsed?.get("action") as? String
            if (id == null || action == null) {
                throw IllegalStateException("GROM_E_BAD_REQUEST: id and action are required")
            }
            return try {
                Json.encode(runtime.appAction(id, action))
            } catch (failure: ApiException) {
                throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
            }
        }

        override fun appsInstallJson(json: String?): String {
            requireSameSigner()
            return Json.encode(runtime.appInstall(json.orEmpty()))
        }

        override fun appsLogsJson(json: String?): String {
            requireSameSigner()
            val parsed = JsonParser.parseObjectOrNull(json.orEmpty())
            val id = parsed?.get("id") as? String
                ?: throw IllegalStateException("GROM_E_BAD_REQUEST: id is required")
            val limit = (parsed["limit"] as? Number)?.toInt() ?: 200
            return Json.encode(runtime.appLogs(id, limit))
        }

        override fun appsBackupJson(json: String?): String {
            requireSameSigner()
            return Json.encode(runtime.appBackup(json.orEmpty()))
        }

        override fun appsBackupsJson(json: String?): String {
            requireSameSigner()
            val parsed = JsonParser.parseObjectOrNull(json.orEmpty())
            val id = parsed?.get("id") as? String
                ?: throw IllegalStateException("GROM_E_BAD_REQUEST: id is required")
            return Json.encode(runtime.appBackups(id))
        }

        override fun appsRestoreJson(json: String?): String {
            requireSameSigner()
            return Json.encode(runtime.appRestore(json.orEmpty()))
        }

        /**
         * API 14 (D145): stages a release from a file the operator picked.
         *
         * The body is `{id, version, uri, name?}`. [uri] must be a `content://`
         * document from the system picker: the stream is opened here, in the
         * service, because this is the only layer with a `ContentResolver`, and
         * it is handed to the same staging path the drop-box uses. A `file://`
         * or a bare path is refused with `STAGE_PICK_INVALID` rather than
         * guessed at — an operator who picked a file gets a `content://` URI, and
         * anything else did not come from the picker.
         *
         * The stream is closed by `LocalSource.stage` on every path, including
         * the refusals that are decided before a byte is read.
         */
        override fun appsStageJson(json: String?): String {
            requireSameSigner()
            val body = JsonParser.parseObjectOrNull(json.orEmpty())
                ?: throw IllegalStateException("GROM_E_BAD_REQUEST: a body is required")
            val id = body["id"] as? String
            val version = body["version"] as? String
            val uri = body["uri"] as? String
            if (id.isNullOrEmpty() || version.isNullOrEmpty() || uri.isNullOrEmpty()) {
                throw IllegalStateException("GROM_E_BAD_REQUEST: id, version and uri are required")
            }
            val name = body["name"] as? String ?: ""
            val stream = openPicked(uri)
                ?: throw IllegalStateException(
                    "GROM_E_${LocalSource.Codes.PICK_INVALID}: the picked file is not a content:// document"
                )
            return try {
                Json.encode(runtime.appStageStream(id, version, name, stream))
            } catch (failure: ApiException) {
                throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
            }
        }

        /**
         * API 14 (D145): deploys a staged version, so the picker flow can finish
         * on the phone.
         *
         * The body is `{id, version}`; the optional health-gate bounds are passed
         * through unchanged. The transaction is the same one the loopback route
         * runs, and it is operator-only for the same reason.
         */
        override fun appsDeployJson(json: String?): String {
            requireSameSigner()
            val parsed = JsonParser.parseObjectOrNull(json.orEmpty())
            val id = parsed?.get("id") as? String
            val version = parsed?.get("version") as? String
            if (id.isNullOrEmpty() || version.isNullOrEmpty()) {
                throw IllegalStateException("GROM_E_BAD_REQUEST: id and version are required")
            }
            return Json.encode(runtime.appDeploy(json.orEmpty()))
        }

        /** API 14 (D145): the stored releases of one program. */
        override fun appsReleasesJson(json: String?): String {
            requireSameSigner()
            val parsed = JsonParser.parseObjectOrNull(json.orEmpty())
            val id = parsed?.get("id") as? String
                ?: throw IllegalStateException("GROM_E_BAD_REQUEST: id is required")
            return Json.encode(runtime.appReleases(id))
        }

        /**
         * API 15 (D146): stages a candidate from an HTTPS URL the operator
         * supplied.
         *
         * The only fields are `{id, version, url}`. The URL is handed to the
         * engine unchanged: the scheme, redirect and download-cap rules live in
         * `HttpSource` and are asserted there, so the screen and the loopback
         * route cannot disagree with the Binder about what is acceptable.
         */
        override fun appsStageUrlJson(json: String?): String {
            requireSameSigner()
            val parsed = JsonParser.parseObjectOrNull(json.orEmpty())
                ?: throw IllegalStateException("GROM_E_BAD_REQUEST: a body is required")
            val id = parsed["id"] as? String
            val version = parsed["version"] as? String
            val url = parsed["url"] as? String
            if (id.isNullOrEmpty() || version.isNullOrEmpty() || url.isNullOrEmpty()) {
                throw IllegalStateException("GROM_E_BAD_REQUEST: id, version and url are required")
            }
            return Json.encode(runtime.appStageUrl(json.orEmpty()))
        }

        /**
         * API 15 (D147): rolls a program back to its `previous` release.
         *
         * The same action the loopback route runs, so the screen can offer the
         * one operation a release list exists for without a shell.
         */
        override fun appsRollbackJson(json: String?): String {
            requireSameSigner()
            val parsed = JsonParser.parseObjectOrNull(json.orEmpty())
            val id = parsed?.get("id") as? String
            if (id.isNullOrEmpty()) {
                throw IllegalStateException("GROM_E_BAD_REQUEST: id is required")
            }
            return Json.encode(runtime.appRollback(json.orEmpty()))
        }

        /**
         * API 15 (D147): runs the deploy health gate on a running program.
         *
         * It can hold the program's health endpoint open for the whole grace
         * window, which is why the screen runs it on its own thread and why the
         * answer carries the verdict rather than a bare "ok".
         */
        override fun appsGateJson(json: String?): String {
            requireSameSigner()
            val parsed = JsonParser.parseObjectOrNull(json.orEmpty())
            val id = parsed?.get("id") as? String
            if (id.isNullOrEmpty()) {
                throw IllegalStateException("GROM_E_BAD_REQUEST: id is required")
            }
            return Json.encode(runtime.appGate(json.orEmpty()))
        }

        /**
         * Opens a picker result, or answers null.
         *
         * Only `content://` is accepted. A `file://` URI from a stray intent, a
         * bare path, or a document provider that refuses the read all answer
         * null, and the caller turns that into one stable code instead of a
         * stack trace. The transient read grant the picker gave the activity
         * belongs to this app's uid, so it covers the service too.
         */
        private fun openPicked(raw: String): java.io.InputStream? {
            val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return null
            if (uri.scheme != "content") return null
            return runCatching { contentResolver.openInputStream(uri) }.getOrNull()
        }

        /**
         * The gateway's own codes cross the Binder, so the screen can say
         * "the API key was rejected" instead of "it failed" (S4-R016).
         */
        private inline fun aiGuard(block: () -> String): String = try {
            block()
        } catch (failure: ApiException) {
            throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
        }

        // ------------------------------------------------ API 3 (D55, S4 §8)

        override fun projectsJson(): String {
            requireSameSigner()
            return Json.encode(mapOf("projects" to runtime.projects()))
        }

        override fun announceProject(json: String?): String {
            requireSameSigner()
            val parsed = JsonParser.parseObjectOrNull(json ?: "")
                ?: throw IllegalStateException("GROM_E_BAD_PROJECT: body must be a JSON object")
            return try {
                runtime.announceProject(parsed)
            } catch (failure: ApiException) {
                throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
            }
        }

        override fun removeProject(id: String?) {
            requireSameSigner()
            guard { runtime.removeProject(id.orEmpty()) }
        }

        override fun configExportJson(): String {
            requireSameSigner()
            return runtime.configExportJson()
        }

        override fun agentExec(op: String?, argsJson: String?): String {
            requireSameSigner()
            val result = runtime.exec(op.orEmpty(), argsJson)
            // Errors stay data here: the agent's own status and body are
            // returned verbatim so a caller can tell 502 from 200 (S4-R016).
            return Json.encode(mapOf("status" to result.status, "body" to result.body))
        }

        // ------------------------------------------------- API 4 (D61)

        override fun projectExec(
            projectId: String?,
            op: String?,
            argsJson: String?
        ): String {
            requireSameSigner()
            return try {
                val result = runtime.projectExec(
                    projectId.orEmpty(),
                    op.orEmpty(),
                    argsJson
                )
                Json.encode(mapOf("status" to result.first, "body" to result.second))
            } catch (failure: ApiException) {
                throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
            }
        }

        // ------------------------------------------------------- SSH bridge

        override fun sshStatusJson(): String {
            requireSameSigner()
            return runtime.sshStatusJson()
        }

        override fun sshGenerateKeyJson(): String {
            requireSameSigner()
            return runtime.sshGenerateKeyJson()
        }

        override fun sshSaveTarget(draftJson: String?): String {
            requireSameSigner()
            return try {
                runtime.sshSaveTargetJson(draftJson.orEmpty())
            } catch (failure: ApiException) {
                throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
            }
        }

        override fun sshDeleteTarget(id: String?) {
            requireSameSigner()
            guard { runtime.sshDeleteTarget(id.orEmpty()) }
        }

        override fun sshConnect(id: String?, trustFingerprint: String?): String {
            requireSameSigner()
            // An API refusal thrown over Binder reaches the UI as a dead call:
            // the reply is null, and the screen can only say "failed". The
            // sibling methods already turn that into a code the operator can
            // read, and a connect is the last place that should be silent.
            return try {
                runtime.sshConnectJson(id.orEmpty(), trustFingerprint)
            } catch (failure: ApiException) {
                throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
            }
        }

        override fun sshDisconnect(id: String?) {
            requireSameSigner()
            guard { runtime.sshDisconnect(id.orEmpty()) }
        }

        override fun sshClearPin(id: String?) {
            requireSameSigner()
            guard { runtime.sshClearPin(id.orEmpty()) }
        }

        // --------------------------------------------------- API 12 (D105-D107)

        override fun sshVerify(id: String?, trustFingerprint: String?): String {
            requireSameSigner()
            return try {
                runtime.sshVerifyJson(id.orEmpty(), trustFingerprint)
            } catch (failure: ApiException) {
                throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
            }
        }

        override fun sshSetActiveJson(id: String?): String {
            requireSameSigner()
            return try {
                runtime.sshSetActiveJson(id)
            } catch (failure: ApiException) {
                throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
            }
        }

        override fun lightningProbeJson(): String {
            requireSameSigner()
            return runtime.lightningProbeJson()
        }

        // -------------------------------------------------- API 5 (D65-D67)

        override fun notifySettingsJson(): String {
            requireSameSigner()
            return runtime.notifySettingsJson()
        }

        override fun notifySaveSettings(json: String?): String {
            requireSameSigner()
            return try {
                runtime.notifySaveSettingsJson(json.orEmpty())
            } catch (failure: ApiException) {
                throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
            }
        }

        override fun notifyTestJson(): String {
            requireSameSigner()
            return runtime.notifyTestJson()
        }

        // ------------------------------------------ API 6 (D70-D75, fleet)

        override fun nodeIdentityJson(): String {
            requireSameSigner()
            return try {
                runtime.nodeIdentityJson()
            } catch (failure: ApiException) {
                throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
            }
        }

        override fun nodeResetIdentityJson(confirmation: String?): String {
            requireSameSigner()
            return try {
                runtime.nodeResetIdentityJson(confirmation.orEmpty())
            } catch (failure: ApiException) {
                throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
            }
        }

        override fun peersJson(): String {
            requireSameSigner()
            return runtime.peersJson()
        }

        override fun peerPairStartJson(): String {
            requireSameSigner()
            return try {
                runtime.peerPairStartJson()
            } catch (failure: ApiException) {
                throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
            }
        }

        override fun peerPairPendingJson(): String {
            requireSameSigner()
            return runtime.peerPairPendingJson()
        }

        override fun peerPairCompleteJson(decisionJson: String?): String {
            requireSameSigner()
            return try {
                runtime.peerPairCompleteJson(decisionJson.orEmpty())
            } catch (failure: ApiException) {
                throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
            }
        }

        override fun peerJoinJson(requestJson: String?): String {
            requireSameSigner()
            return try {
                runtime.peerJoinJson(requestJson.orEmpty())
            } catch (failure: ApiException) {
                throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
            }
        }

        override fun peerConfirmJson(confirmJson: String?): String {
            requireSameSigner()
            return try {
                runtime.peerConfirmJson(confirmJson.orEmpty())
            } catch (failure: ApiException) {
                throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
            }
        }

        override fun peerRemove(nodeId: String?) {
            requireSameSigner()
            guard { runtime.peerRemove(nodeId.orEmpty()) }
        }

        override fun peerRefreshJson(): String {
            requireSameSigner()
            return runtime.peerRefreshJson()
        }

        // ------------------------------------------ API 7 (D76-D78, inbound)

        override fun peerGrantJson(json: String?): String {
            requireSameSigner()
            return try {
                runtime.peerGrantJson(json.orEmpty())
            } catch (failure: ApiException) {
                throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
            }
        }

        // --------------------------------------------- API 8 (D80-D84, Doctor)

        override fun doctorJson(): String {
            requireSameSigner()
            return runtime.doctorJson()
        }
    }

    /**
     * Runs on a binder thread, where Binder.getCallingUid() is authoritative.
     * A foreign signature never reaches the server state.
     */
    private fun requireSameSigner() {
        val callingUid = Binder.getCallingUid()
        if (!SignatureGate.isSameSigner(packageManager, Process.myUid(), callingUid)) {
            Log.w(TAG, "rejected IPC transaction from uid=$callingUid")
            throw SecurityException("GROM_E_FORBIDDEN: caller signature mismatch")
        }
    }

    /** Maps server failures to the stable client-visible exception (S4-R016). */
    private fun guard(block: () -> Unit) {
        try {
            block()
        } catch (failure: ApiException) {
            throw IllegalStateException("GROM_E_${failure.code}: ${failure.message}")
        }
    }

    // ------------------------------------------------- notification (D116)

    /** The engine's own defaults, read once per call so a resource change is seen. */
    private fun notificationDefaults(): EmbedNotification.Defaults =
        EmbedNotification.Defaults(
            channelTitle = getString(R.string.grom_engine_notification_channel),
            title = getString(R.string.grom_engine_notification_title),
            text = getString(R.string.grom_engine_notification_text)
        )

    /**
     * Merges the start's extras over what was stored, then resolves the wording.
     *
     * The extras are authoritative for *this* start (an explicit host request),
     * and the preferences are the durable copy for the next one — which is why
     * both exist. Only fields the host actually supplied are persisted; `null`
     * keeps whatever was stored (D116), the same convention as the control port.
     */
    private fun applyNotificationSettings(intent: Intent?) {
        val supplied = EmbedNotification.HostValues(
            channelTitle = intent?.getStringExtra(EXTRA_NOTIFICATION_CHANNEL),
            title = intent?.getStringExtra(EXTRA_NOTIFICATION_TITLE),
            text = intent?.getStringExtra(EXTRA_NOTIFICATION_TEXT),
            controls = if (intent != null && intent.hasExtra(EXTRA_NOTIFICATION_CONTROLS)) {
                intent.getBooleanExtra(EXTRA_NOTIFICATION_CONTROLS, false)
            } else {
                null
            }
        )
        val stored = GromPrefs.notification(this)
        val merged = supplied.over(stored)
        if (supplied.hasAny()) GromPrefs.saveNotification(this, merged)
        // `null` fields are "not supplied"; resolve() fills them from the engine
        // defaults, so the stored value and the default are never in conflict.
        notificationSettings = EmbedNotification.resolve(merged, notificationDefaults())
    }

    private fun currentSettings(): EmbedNotification.Settings {
        notificationSettings?.let { return it }
        val resolved = EmbedNotification.resolve(
            GromPrefs.notification(this),
            notificationDefaults()
        )
        notificationSettings = resolved
        return resolved
    }

    /**
     * Builds the notification from the resolved wording and nothing else.
     *
     * Every string below is either the host's (cleaned by
     * [EmbedNotification.clean]) or one of the engine's constants. No runtime
     * value — token, port, path, error — is interpolated, so there is no code
     * path by which the notification can leak one.
     */
    private fun buildNotification(): Notification {
        val settings = currentSettings()
        val manager = getSystemService(NotificationManager::class.java)
        // Re-creating with the same id updates the channel's visible name; it
        // cannot change importance, which is the operator's setting, not ours.
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, settings.channelTitle, NotificationManager.IMPORTANCE_LOW)
        )
        // The engine must not know the host's activity class. The launcher
        // intent of whichever package is running this code is the correct
        // target for both the standalone app and an embedding host.
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(settings.title)
            .setContentText(
                if (lastActionFailed) {
                    getString(R.string.grom_engine_notification_restart_failed)
                } else {
                    settings.text
                }
            )
            .setSmallIcon(R.drawable.ic_grom_engine_notification)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (launch != null) {
            builder.setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    launch,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
        }
        if (settings.controls) {
            builder.addAction(
                action(
                    R.string.grom_engine_notification_stop,
                    NotificationAction.ACTION_STOP,
                    android.R.drawable.ic_menu_close_clear_cancel,
                    1
                )
            )
            builder.addAction(
                action(
                    R.string.grom_engine_notification_restart,
                    NotificationAction.ACTION_RESTART,
                    android.R.drawable.ic_menu_rotate,
                    2
                )
            )
        }
        return builder.build()
    }

    /**
     * One action button, backed by an explicit same-package broadcast.
     *
     * `FLAG_IMMUTABLE` means a holder of the notification cannot rewrite the
     * action; the receiver is `exported="false"`, so nothing outside this
     * package can deliver one either (D116).
     */
    private fun action(
        label: Int,
        actionName: String,
        icon: Int,
        requestCode: Int
    ): Notification.Action {
        val intent = Intent(this, GromNotificationActions::class.java).setAction(actionName)
        val pending = PendingIntent.getBroadcast(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        // The `Icon` overload: the `int` one is deprecated since API 23.
        return Notification.Action.Builder(
            Icon.createWithResource(this, icon),
            getString(label),
            pending
        ).build()
    }

    /** Re-posts the notification after the wording or the runtime changed. */
    private fun refreshNotification() {
        if (!foregroundStarted) return
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
        }.onFailure { Log.w(TAG, "notification refresh failed: ${it.javaClass.simpleName}") }
    }

    /**
     * Rebuilds the runtime in place, off the main thread (D116).
     *
     * Deliberately not "stop the service and start it again": on Android 12+ a
     * foreground-service start from the background is refused, so that version
     * of Restart could never bring the server back. Rebuilding the runtime keeps
     * the service, its foreground state and the notification, and needs no
     * exemption. The notification is refreshed when the attempt settles, with
     * the failure line when it did not come back.
     */
    private fun restartRuntimeInPlace(): Boolean {
        val thread = Thread({
            val started = try {
                runtime.stop()
                runtime.start()
                servingPort = runtime.port
                true
            } catch (failure: Throwable) {
                Log.w(TAG, "restart from notification failed: ${failure.javaClass.simpleName}")
                false
            }
            lastActionFailed = !started
            mainHandler.post { refreshNotification() }
        }, "grom-notification-restart")
        thread.isDaemon = true
        thread.start()
        return true
    }

    private fun startForegroundSafely() {
        if (foregroundStarted) return
        val notification = buildNotification()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        foregroundStarted = true
    }

    companion object {
        private const val TAG = "GromService"
        private const val CHANNEL_ID = "grom-server"
        private const val NOTIFICATION_ID = 47001
        private const val NOTIFY_FLUSH_MS = 2_500L

        private val mainHandler = Handler(Looper.getMainLooper())

        /**
         * The live service, for the notification's own control buttons (D116).
         *
         * A service instance is a process singleton and the receiver runs in the
         * same process, so this is not shared state between servers: it is how
         * `Restart` reaches the runtime it must rebuild. `null` means no server
         * is running, and then a restart is correctly ignored rather than
         * started from the background.
         */
        @Volatile
        private var instance: GromService? = null

        /** Asks the running service to rebuild itself. False when none is running. */
        fun requestRestartFromNotification(): Boolean = instance?.restartRuntimeInPlace() ?: false

        /**
         * The notification wording on the start intent (D116).
         *
         * They travel with the start *and* are persisted: an explicit start
         * applies them immediately, and a sticky restart — which arrives with no
         * intent — keeps them from [GromPrefs.notification].
         */
        const val EXTRA_NOTIFICATION_CHANNEL: String = "app.grom.server.extra.NOTIFICATION_CHANNEL"
        const val EXTRA_NOTIFICATION_TITLE: String = "app.grom.server.extra.NOTIFICATION_TITLE"
        const val EXTRA_NOTIFICATION_TEXT: String = "app.grom.server.extra.NOTIFICATION_TEXT"
        const val EXTRA_NOTIFICATION_CONTROLS: String = "app.grom.server.extra.NOTIFICATION_CONTROLS"

        /**
         * The data plane port the host chose, on the start intent (D113).
         *
         * It travels with the start instead of being read from the
         * configuration file, because a start delivered to a service that is
         * already running must still move the plane — writing the file alone
         * would leave a live listener on the old port while the file described
         * the new one, which is exactly the silent divergence this avoids.
         */
        const val EXTRA_DATA_PLANE_PORT: String = "app.grom.server.extra.DATA_PLANE_PORT"

        /**
         * The control port this process is serving, or `-1` (D85).
         *
         * A service instance is a process singleton, so this is not shared
         * state between servers: it is how [app.grom.server.embed.GromEmbed]
         * asks "is the port I am about to probe my own listener?" before it
         * reports a conflict that is not one.
         */
        @Volatile
        private var servingPort: Int = -1

        fun currentServingPort(): Int = servingPort

        fun isServing(port: Int): Boolean = servingPort == port
    }
}

// SPDX-License-Identifier: Apache-2.0
package app.grom.server

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import app.grom.server.core.BindMode
import app.grom.server.http.Json
import app.grom.server.http.JsonParser
import app.grom.server.notify.NotifySettingsRules
import app.grom.server.referral.ReferralStore
import app.grom.server.service.GromPrefs
import app.grom.server.ssh.SshTarget
import app.grom.server.store.AndroidKeystoreSecretBox
import app.grom.server.superserver.ApiKeyConfig
import app.grom.server.superserver.AuthMode
import app.grom.server.superserver.BearerKeyConfig
import app.grom.server.superserver.ConfigExport
import app.grom.server.superserver.LightningKind
import app.grom.server.superserver.LightningSettings
import app.grom.server.superserver.SuperServerConfig
import app.grom.server.superserver.SuperServerConfigStore
import app.grom.server.superserver.auth.Ed25519
import app.grom.server.superserver.auth.PasswordHash
import app.grom.server.superserver.net.OperatorPublicUrl
import app.grom.server.superserver.nostr.Nip19
import app.grom.server.superserver.nostr.RelayUrl
import app.grom.server.superserver.nostr.RemoteBridgeHint
import app.grom.server.superserver.plugins.ai.AiProviderKind
import app.grom.server.superserver.plugins.lightning.ExternalNodeKind
import app.grom.server.superserver.plugins.lightning.ExternalNodeRef
import app.grom.server.ui.AppsModel
import app.grom.server.ui.BearerKeyModel
import app.grom.server.ui.ConnectModel
import app.grom.server.ui.ConnectState
import app.grom.server.ui.Endpoint
import app.grom.server.ui.EndpointKind
import app.grom.server.ui.DashboardModel
import app.grom.server.ui.DoctorModel
import app.grom.server.ui.FactsRow
import app.grom.server.ui.FleetModel
import app.grom.server.ui.GromTheme
import app.grom.server.ui.GuideModel
import app.grom.server.ui.HelpModel
import app.grom.server.ui.KeyRow
import app.grom.server.ui.Lamp
import app.grom.server.ui.MenuEntry
import app.grom.server.ui.MenuModel
import app.grom.server.ui.MeshModel
import app.grom.server.ui.MeshNearbyRow
import app.grom.server.ui.MeshRadioRow
import app.grom.server.ui.MeshScreen
import app.grom.server.ui.MeshServerRow
import app.grom.server.ui.NotifyModel
import app.grom.server.ui.Palette
import app.grom.server.ui.actionRow
import app.grom.server.ui.actionRowState
import app.grom.server.ui.card
import app.grom.server.ui.divider
import app.grom.server.ui.dp
import app.grom.server.ui.gap
import app.grom.server.ui.label
import app.grom.server.ui.lampView
import app.grom.server.ui.pill
import app.grom.server.ui.ReleaseModel
import app.grom.server.ui.repaintLamp
import app.grom.server.ui.StagePick
import app.grom.server.ui.servingRow
import app.grom.server.ui.shape
import app.grom.server.ui.text
import app.grom.server.update.UpdateChecker
import app.grom.sdk.GromClient
import app.grom.sdk.ipc.IGromServer
import java.io.File
import java.util.Base64

/**
 * The operator surface (D56).
 *
 * One screen, one measured status, one primary action. Everything below the
 * "Now serving" card is a collapsible section, so the dashboard stays quiet
 * while the server is running. Every lamp is driven by
 * [DashboardModel][app.grom.server.ui.DashboardModel]: configuration alone can
 * never turn it green.
 *
 * The screen is optional — the server is fully usable over HTTP and Binder —
 * but it is the honest face of the app. It says MISSING_RUNTIME when the agent
 * cannot start, "not probed" for Lightning until a probe has really run, and
 * "not connected" for a tunnel that is only configured.
 */
class GromActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var client: GromClient
    private lateinit var palette: Palette

    private var connected = false
    private var disconnectReason: String? = null
    private var stoppedByOperator = false
    private var status: Map<String, Any?>? = null

    private lateinit var stateView: TextView
    private lateinit var detailView: TextView
    private lateinit var primaryAction: TextView

    /** "Now serving" rows: id -> (lamp, value). */
    private val servingViews = LinkedHashMap<String, Pair<View, TextView>>()

    /**
     * Menu sections, built once and kept detached (D68). A section is
     * reparented into a dialog when it is opened, so every renderer below keeps
     * a live view and a section can never show stale or uninitialised content.
     */
    private val sectionPanels = LinkedHashMap<String, LinearLayout>()

    // AI gateway (D94). The section reads one Binder document and re-renders
    // only when its signature changes; every action replaces the document.
    private var aiStatusDoc: Map<String, Any?>? = null
    private var aiLoaded = false
    private var lastAiSignature: String? = null
    private lateinit var aiProviderList: LinearLayout
    private lateinit var aiModelList: LinearLayout
    private lateinit var aiToggleRow: Pair<LinearLayout, TextView>
    private lateinit var aiDefaultLine: TextView
    private lateinit var aiDetail: TextView

    private lateinit var runtimeTitle: TextView
    private lateinit var runtimeDetail: TextView
    private lateinit var bootValue: TextView

    // Hosted programs (D126-D130). The section re-renders only when the
    // published document changes, so a running program cannot flicker.
    private lateinit var appsSummary: TextView
    private lateinit var appsRuntime: TextView
    private lateinit var appsList: LinearLayout
    private var lastAppsSignature: String? = null

    private val superStore by lazy { SuperServerConfigStore(File(filesDir, "grom")) }
    private val secretBox by lazy { AndroidKeystoreSecretBox() }
    private var superConfig: SuperServerConfig = SuperServerConfig.defaults()
    private lateinit var superDetail: TextView
    private lateinit var connectAddress: TextView
    private lateinit var connectAuth: TextView
    private lateinit var connectScopes: TextView
    private lateinit var connectCurl: TextView
    private lateinit var connectProbeRow: Pair<LinearLayout, TextView>
    private lateinit var connectLocalRow: Pair<LinearLayout, TextView>
    private lateinit var connectLanRow: Pair<LinearLayout, TextView>
    private lateinit var connectRemoteRow: Pair<LinearLayout, TextView>
    private lateinit var connectPublishedRow: Pair<LinearLayout, TextView>
    private lateinit var connectSetPublishedRow: Pair<LinearLayout, TextView>
    private lateinit var connectCopyRow: Pair<LinearLayout, TextView>
    /** Guards against a second probe thread while one is dialling (D148). */
    private var probing = false
    private lateinit var superEnableRow: Pair<LinearLayout, TextView>
    private lateinit var superBindRow: Pair<LinearLayout, TextView>
    private lateinit var superAuthRow: Pair<LinearLayout, TextView>
    private lateinit var superPasswordRow: Pair<LinearLayout, TextView>
    private lateinit var superKeysRow: Pair<LinearLayout, TextView>
    private lateinit var superBearerRow: Pair<LinearLayout, TextView>
    private lateinit var superLightningRow: Pair<LinearLayout, TextView>
    private lateinit var superNpubRow: Pair<LinearLayout, TextView>
    private lateinit var superRelaysRow: Pair<LinearLayout, TextView>
    private lateinit var superBridgeRow: Pair<LinearLayout, TextView>
    private lateinit var superCopyConfigRow: Pair<LinearLayout, TextView>
    private lateinit var lightningHealthRow: Pair<LinearLayout, TextView>
    private lateinit var superExternalNodeRow: Pair<LinearLayout, TextView>

    private lateinit var sshList: LinearLayout
    private var sshAvailable = false
    private var sshTargets: List<Map<String, Any?>> = emptyList()
    private var sshPublicUrl: String? = null
    private var lastSshSignature: String? = null

    private lateinit var projectsList: LinearLayout
    private var lastProjectsSignature: String? = null

    /** Fleet: this device's identity and the devices paired with it (D70-D75). */
    private lateinit var fleetList: LinearLayout
    private lateinit var fleetIdentityLabel: TextView
    private lateinit var fleetIdentityDetail: TextView
    private lateinit var fleetIdentityNote: TextView
    private lateinit var fleetDetail: TextView
    private var fleetIdentityDoc: Map<*, *>? = null
    private var fleetPeers: List<Map<String, Any?>> = emptyList()
    private var fleetLoaded = false
    private var fleetRefreshing = false
    private var lastFleetSignature: String? = null

    /** Server network (D99-D102): roster, nearby hints and radio readiness. */
    private lateinit var meshNearbyList: LinearLayout
    private lateinit var meshServerList: LinearLayout
    private lateinit var meshToggleButton: TextView
    private lateinit var meshStateText: TextView
    private lateinit var meshRadiosText: TextView
    private lateinit var meshBluetoothText: TextView
    private lateinit var meshBluetoothButton: TextView
    private lateinit var meshBluetoothSettingsButton: TextView
    private lateinit var meshDetail: TextView
    private var meshScreen: MeshScreen? = null
    private var meshRefreshing = false
    private var lastMeshSignature: String? = null

    /** Set while a permission dialog answers a toggle or a scan (D104). */
    private var pendingMeshEnable = false
    private var pendingMeshScan = false
    private var pendingMeshBluetooth = false

    // Doctor (D80-D84). The document is the engine's measurement; this screen
    // only paints it, so nothing here can make a lamp greener than the engine
    // allowed.
    private lateinit var doctorVerdict: TextView
    private lateinit var doctorVerdictLamp: View
    private lateinit var doctorSubtitle: TextView
    private lateinit var doctorChecks: LinearLayout
    private lateinit var doctorFacts: LinearLayout
    private lateinit var doctorDetail: TextView
    private var doctorDocument: Map<*, *>? = null
    private var doctorMeasuredAtMs = 0L
    private var lastDoctorSignature: String? = null

    /** Telegram alerts (D65). The token is never displayed, only "set". */
    private lateinit var alertsEnableRow: Pair<LinearLayout, TextView>
    private lateinit var alertsChatRow: Pair<LinearLayout, TextView>
    private lateinit var alertsTokenRow: Pair<LinearLayout, TextView>
    private lateinit var alertsTestRow: Pair<LinearLayout, TextView>
    private lateinit var alertsStateRow: Pair<LinearLayout, TextView>
    private var alertsLamp: View? = null
    private lateinit var alertsDetail: TextView
    private var alertsChatId: String = ""
    private var alertsTokenSet: Boolean = false
    private var alertsEnabled: Boolean = false
    private var lastAlertsSignature: String? = null

    private lateinit var updateTitle: TextView
    private lateinit var updateDetail: TextView
    private lateinit var updateAction: TextView

    private lateinit var inviteCodeView: TextView
    private lateinit var inviteSharesView: TextView
    private lateinit var inviteRedeemRow: Pair<LinearLayout, TextView>

    private var updateState: UpdateState = UpdateState.Idle

    private sealed interface UpdateState {
        data object Idle : UpdateState
        data object Checking : UpdateState
        data object Current : UpdateState
        data class Available(val release: UpdateChecker.ReleaseInfo) : UpdateState
        data class Failed(val reason: String) : UpdateState
    }

    private val refresher = object : Runnable {
        override fun run() {
            if (connected) refreshNow()
            handler.postDelayed(this, REFRESH_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        GromTheme.applyWindow(this)
        palette = GromTheme.palette(this)
        client = GromClient(this)
        if (BuildConfig.GROMSERVER) superConfig = superStore.load()
        setContentView(buildUi())
        renderUpdate()
        renderInvite()
        requestNotificationPermission()
    }

    override fun onStart() {
        super.onStart()
        if (BuildConfig.GROMSERVER && !stoppedByOperator) bind()
        handler.post(refresher)
    }

    override fun onStop() {
        handler.removeCallbacks(refresher)
        client.unbind()
        connected = false
        super.onStop()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        render()
    }

    // ------------------------------------------------------------------ layout

    private fun buildUi(): View {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(palette.background)
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(28))
        }
        scroll.addView(
            column,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        column.addView(header())
        column.addView(gap(20))
        column.addView(heroCard())

        // Only the server role serves anything: peripheral26 never binds a
        // socket, so an all-grey "Now serving" card would be noise, not status.
        if (BuildConfig.GROMSERVER) {
            column.addView(gap(14))
            column.addView(servingCard())
        }

        // Everything else lives in the header menu (D68). The panels are built
        // here, detached, so every renderer below keeps a live view from the
        // first refresh and an opened section is never stale.
        //
        // The invite card and the explanation are informational, so they open
        // from the menu too (D69): the page itself holds only the server, never
        // something that has to be scrolled past to reach the server state.
        buildSectionPanels()

        column.addView(gap(24))
        column.addView(
            text(
                getString(R.string.ui_footer, BuildConfig.VERSION_NAME),
                12f,
                palette.muted,
                gravity = Gravity.CENTER
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
        )

        scroll.setOnApplyWindowInsetsListener { view, insets ->
            @Suppress("DEPRECATION")
            val top = insets.systemWindowInsetTop
            @Suppress("DEPRECATION")
            val bottom = insets.systemWindowInsetBottom
            view.setPadding(0, top, 0, bottom)
            insets
        }
        return scroll
    }

    private fun header(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val mark = text("G", 16f, palette.onAccent, Typeface.BOLD, gravity = Gravity.CENTER).apply {
            background = shape(palette.accent, 9)
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32))
            includeFontPadding = false
        }
        row.addView(mark)
        row.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(12), 1) })

        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(
            text(
                getString(R.string.ui_wordmark),
                21f,
                palette.onSurface,
                Typeface.BOLD,
                letterSpacing = 0.16f
            )
        )
        titles.addView(text(getString(R.string.ui_subtitle), 10f, palette.muted, letterSpacing = 0.12f))
        row.addView(
            titles,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )

        // Menu sits next to the theme switch in the top-right corner (D68).
        val menuAction = pill(
            value = getString(R.string.ui_menu),
            textColor = palette.onSurface,
            fill = palette.background,
            rippleColor = palette.ripple,
            stroke = palette.border,
            onClick = { showMenu() }
        ).apply {
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        row.addView(menuAction)
        row.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })

        val themeAction = pill(
            value = GromTheme.mode(this).label,
            textColor = palette.onSurface,
            fill = palette.background,
            rippleColor = palette.ripple,
            stroke = palette.border,
            onClick = {
                GromTheme.setMode(this, GromTheme.mode(this).next())
                recreate()
            }
        ).apply {
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        row.addView(themeAction)
        return row
    }

    private fun heroCard(): View {
        val card = card(palette, radiusDp = 24)
        card.addView(label(getString(R.string.ui_status), palette))
        card.addView(gap(8))
        stateView = text(
            getString(R.string.ui_dash),
            34f,
            palette.onSurface,
            Typeface.BOLD,
            letterSpacing = -0.02f
        )
        card.addView(stateView)
        card.addView(gap(6))
        detailView = text("", 14f, palette.muted)
        detailView.maxLines = 3
        detailView.ellipsize = TextUtils.TruncateAt.END
        card.addView(detailView)

        if (BuildConfig.GROMSERVER) {
            card.addView(gap(18))
            primaryAction = pill(
                value = getString(R.string.action_start),
                textColor = palette.onAccent,
                fill = palette.accent,
                rippleColor = palette.ripple,
                onClick = {
                    val running = connected && state() != null && state() != "STOPPED"
                    if (running) stopServer() else startServer()
                }
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            card.addView(primaryAction)
        } else {
            primaryAction = text("", 1f, palette.muted)
        }
        return card
    }

    private fun servingCard(): View {
        val card = card(palette)
        card.addView(label(getString(R.string.ui_serving), palette))
        card.addView(gap(2))
        val rows = listOf(
            "control" to R.string.serve_control,
            "data" to R.string.serve_data,
            "clients" to R.string.serve_clients,
            "bridge" to R.string.serve_bridge,
            "project" to R.string.serve_project
        )
        for ((id, titleRes) in rows) {
            val (row, dot, value) = servingRow(getString(titleRes), null, Lamp.UNKNOWN, palette)
            servingViews[id] = dot to value
            card.addView(row)
        }
        return card
    }

    // ------------------------------------------------------- menu (D68)

    /**
     * Builds every menu section once, detached from the page. Building eagerly
     * costs the same as before this change (the cards were always built) and
     * keeps `render*` pointing at real views, which is why opening a section is
     * instant and never shows a placeholder.
     */
    private fun buildSectionPanels() {
        panel(MenuModel.KEY_UPDATE) { buildUpdateSection(it) }
        panel(MenuModel.KEY_INVITE) { buildInviteSection(it) }
        panel(MenuModel.KEY_HELP) { buildHelpSection(it) }
        panel(MenuModel.KEY_GUIDE) { buildGuideSection(it) }
        if (!BuildConfig.GROMSERVER) return
        panel(MenuModel.KEY_APPS) { buildAppsSection(it) }
        panel(MenuModel.KEY_RUNTIME) { buildRuntimeSection(it) }
        panel(MenuModel.KEY_DOCTOR) { buildDoctorSection(it) }
        panel(MenuModel.KEY_SSH) { buildSshSection(it) }
        panel(MenuModel.KEY_FLEET) { buildFleetSection(it) }
        panel(MenuModel.KEY_MESH) { buildMeshSection(it) }
        panel(MenuModel.KEY_NOSTR) { buildNostrSection(it) }
        panel(MenuModel.KEY_AI) { buildAiSection(it) }
        panel(MenuModel.KEY_PROJECTS) { buildProjectsSection(it) }
        panel(MenuModel.KEY_ALERTS) { buildAlertsSection(it) }
        panel(MenuModel.KEY_ACCESS) { buildAccessSection(it) }
    }

    private fun panel(key: String, build: (LinearLayout) -> Unit) {
        val cardView = card(palette)
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        cardView.addView(body)
        build(body)
        sectionPanels[key] = cardView
    }

    /** The dropdown behind the header button: sections, in importance order. */
    private fun showMenu() {
        val entries = MenuModel.entries(BuildConfig.GROMSERVER)
        val dialog = Dialog(this)

        val cardView = card(palette, radiusDp = 22).apply {
            setPadding(dp(10), dp(16), dp(10), dp(10))
        }
        cardView.addView(
            label(getString(R.string.ui_menu_sections), palette).apply {
                setPadding(dp(10), 0, dp(10), dp(6))
            }
        )
        for (entry in entries) {
            cardView.addView(
                menuRow(entry) {
                    dialog.dismiss()
                    showSection(entry.key)
                }
            )
        }
        cardView.addView(gap(6))
        cardView.addView(
            pill(
                value = getString(R.string.ui_close),
                textColor = palette.onSurface,
                fill = palette.background,
                rippleColor = palette.ripple,
                stroke = palette.border,
                onClick = { dialog.dismiss() }
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
        )

        // The menu is now taller than many phone screens (D132). A plain
        // LinearLayout in a WRAP_CONTENT dialog is clipped by the window, so the
        // rows at the bottom — updates, the invite card, the two explanations —
        // become unreachable without any visual hint. Scroll, and cap the height
        // at 86% of the screen, so every row can always be reached.
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(
                cardView,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
            addView(
                scroll,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        dialog.setContentView(root)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
        // Measure the full menu once, then give the window the smaller of that
        // and the cap. Below the cap the ScrollView never scrolls; above it the
        // bottom rows are reached by scrolling instead of being cut off.
        val availableWidth = resources.displayMetrics.widthPixels - dp(40)
        cardView.measure(
            View.MeasureSpec.makeMeasureSpec(availableWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val maxHeight = (resources.displayMetrics.heightPixels * 0.86f).toInt()
        val contentHeight = cardView.measuredHeight + dp(48)
        dialog.window?.setLayout(
            WindowManager.LayoutParams.MATCH_PARENT,
            minOf(contentHeight, maxHeight)
        )
    }

    /** Title plus one short line, with the same ripple and chevron as a row. */
    private fun menuRow(entry: MenuEntry, onClick: () -> Unit): View {
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(getString(entry.titleRes), 15f, palette.onSurface))
            addView(gap(2))
            addView(text(getString(entry.subtitleRes), 11f, palette.muted))
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(12), dp(10), dp(12))
            isClickable = true
            isFocusable = true
            background = RippleDrawable(ColorStateList.valueOf(palette.ripple), null, null)
            setOnClickListener { onClick() }
            addView(
                titles,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(text("\u203A", 20f, palette.muted, gravity = Gravity.END))
        }
    }

    /**
     * Opens one section in a dialog. The panel is moved out of any previous
     * parent first, and moved back out on dismiss, so a section can be opened
     * as many times as the operator likes without being rebuilt or duplicated.
     */
    private fun showSection(key: String) {
        val titleRes = MenuModel.titleFor(key) ?: return
        val panel = sectionPanels[key] ?: return
        (panel.parent as? ViewGroup)?.removeView(panel)

        val dialog = Dialog(this)
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val inner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        inner.addView(panel)
        scroll.addView(inner)

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), 0, dp(6), dp(6))
        }
        headerRow.addView(
            label(getString(titleRes), palette),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        headerRow.addView(
            pill(
                value = getString(R.string.ui_close),
                textColor = palette.onSurface,
                fill = palette.background,
                rippleColor = palette.ripple,
                stroke = palette.border,
                onClick = { dialog.dismiss() }
            ).apply {
                setPadding(dp(14), dp(6), dp(14), dp(6))
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
            }
        )

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(28), dp(16), dp(28))
        }
        root.addView(headerRow)
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        dialog.setContentView(root)
        dialog.setOnDismissListener {
            (panel.parent as? ViewGroup)?.removeView(panel)
        }
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.show()
        val height = (resources.displayMetrics.heightPixels * 0.86f).toInt()
        dialog.window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, height)
        // Paint the freshly opened section from the last status immediately
        // instead of waiting up to a second for the refresher tick.
        render()
        // Probes run when the operator asks, never in the background (D74).
        if (key == MenuModel.KEY_FLEET && !fleetLoaded) refreshFleet()
        if (key == MenuModel.KEY_MESH && meshScreen == null) refreshMesh()
        // A measurement, on demand, when the operator opens the screen (D74, D80).
        if (key == MenuModel.KEY_DOCTOR) refreshDoctor()
        // The gateway document is read when the section opens, never in a loop.
        if (key == MenuModel.KEY_AI && !aiLoaded) loadAi()
        // D148: opening the card measures the addresses it is about to print, so
        // "answers" is never older than the screen. The action is the same one
        // the row offers; it runs off the UI thread.
        if (key == MenuModel.KEY_ACCESS) probeReachability()
    }

    // ---------------------------------------------------------- section bodies

    /**
     * The plain-language explanation (D62). Every string lives in strings.xml,
     * the order is fixed by [HelpModel], and nothing here reports state.
     */
    private fun buildHelpSection(body: LinearLayout) {
        for ((index, block) in HelpModel.blocks(BuildConfig.GROMSERVER).withIndex()) {
            if (index > 0) body.addView(gap(14))
            body.addView(
                text(getString(block.headingRes), 14f, palette.onSurface, Typeface.BOLD)
            )
            body.addView(gap(4))
            body.addView(text(getString(block.bodyRes), 12f, palette.muted))
        }
        body.addView(gap(14))
        body.addView(text(getString(HelpModel.footnoteRes()), 11f, palette.muted))
    }

    /**
     * The menu legend (D131): one card per row of the dropdown, in menu order.
     *
     * The order and the set come from [GuideModel], which derives them from the
     * menu itself — so this renderer never has to know how many sections exist.
     * Each card answers the same three questions in the same order, which is what
     * makes it readable: what it is, when to reach for it, what you get.
     */
    private fun buildGuideSection(body: LinearLayout) {
        for ((index, entry) in GuideModel.entries(BuildConfig.GROMSERVER).withIndex()) {
            if (index > 0) {
                body.addView(gap(14))
                body.addView(divider(palette))
                body.addView(gap(14))
            }
            body.addView(
                text(getString(entry.headingRes), 14f, palette.onSurface, Typeface.BOLD)
            )
            guidePart(body, GuideModel.whatLabelRes(), entry.whatRes)
            guidePart(body, GuideModel.whenLabelRes(), entry.whenRes)
            guidePart(body, GuideModel.gainLabelRes(), entry.gainRes)
        }
        body.addView(gap(16))
        body.addView(text(getString(GuideModel.footnoteRes()), 11f, palette.muted))
    }

    /** One labelled paragraph of a guide card. */
    private fun guidePart(body: LinearLayout, labelRes: Int, valueRes: Int) {
        body.addView(gap(8))
        body.addView(text(getString(labelRes), 11f, palette.muted, Typeface.BOLD))
        body.addView(gap(2))
        body.addView(text(getString(valueRes), 12f, palette.onSurface))
    }

    private fun buildRuntimeSection(body: LinearLayout) {
        runtimeTitle = text(getString(R.string.ui_dash), 20f, palette.onSurface, Typeface.BOLD)
        body.addView(runtimeTitle)
        body.addView(gap(4))
        runtimeDetail = text("", 13f, palette.muted)
        runtimeDetail.maxLines = 4
        runtimeDetail.ellipsize = TextUtils.TruncateAt.END
        body.addView(runtimeDetail)
        body.addView(divider(palette))
        body.addView(
            actionRow(getString(R.string.ui_restart_agent), getString(R.string.ui_agent), palette) {
                invoke("restart") { it.restartAgent() }
            }
        )
        body.addView(divider(palette))
        body.addView(
            actionRow(getString(R.string.ui_reset_quarantine), getString(R.string.ui_policy), palette) {
                invoke("reset") { it.resetAgent() }
            }
        )
        body.addView(divider(palette))
        body.addView(
            actionRow(getString(R.string.ui_rotate_token), getString(R.string.ui_rotate), palette) {
                invoke("rotate") { it.rotateToken() }
                toast(getString(R.string.toast_token_rotated))
            }
        )
        body.addView(divider(palette))

        bootValue = text(
            if (GromPrefs.startOnBoot(this)) getString(R.string.ui_on) else getString(R.string.ui_off),
            13f,
            palette.muted,
            gravity = Gravity.END
        )
        val bootRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(13), 0, dp(13))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                GromPrefs.setStartOnBoot(this@GromActivity, !GromPrefs.startOnBoot(this@GromActivity))
                bootValue.text = if (GromPrefs.startOnBoot(this@GromActivity)) {
                    getString(R.string.ui_on)
                } else {
                    getString(R.string.ui_off)
                }
            }
            addView(
                text(getString(R.string.ui_start_on_boot), 15f, palette.onSurface),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(bootValue)
        }
        body.addView(bootRow)
    }

    /**
     * The Doctor section (D80).
     *
     * Three groups, and the separation is the point: the **verdict** and the
     * checks carry lamps because they are measurements; "Right now" has no lamps
     * because a hot phone is context, not a diagnosis; and the limits block says
     * out loud what an app cannot see, so a grey row is never mistaken for a
     * missing feature.
     */
    private fun buildDoctorSection(body: LinearLayout) {
        if (!BuildConfig.GROMSERVER) {
            body.addView(text(getString(R.string.doctor_unavailable), 12f, palette.muted))
            return
        }
        body.addView(text(getString(R.string.doctor_hint), 12f, palette.muted))
        body.addView(gap(12))

        // --- verdict -------------------------------------------------------
        val verdictRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        doctorVerdictLamp = lampView(Lamp.UNKNOWN, palette)
        verdictRow.addView(doctorVerdictLamp)
        verdictRow.addView(gap(8))
        doctorVerdict = text("", 16f, palette.onSurface, Typeface.BOLD)
        verdictRow.addView(doctorVerdict)
        body.addView(verdictRow)
        doctorSubtitle = text("", 11f, palette.muted)
        body.addView(gap(3))
        body.addView(doctorSubtitle)

        // --- checks --------------------------------------------------------
        body.addView(divider(palette))
        body.addView(label(getString(R.string.doctor_section_checks), palette))
        doctorChecks = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(doctorChecks)

        // --- right now -----------------------------------------------------
        body.addView(divider(palette))
        body.addView(label(getString(R.string.doctor_section_now), palette))
        doctorFacts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(doctorFacts)

        // --- limits --------------------------------------------------------
        body.addView(divider(palette))
        body.addView(label(getString(R.string.doctor_section_limits), palette))
        body.addView(gap(4))
        body.addView(text(getString(R.string.doctor_limits_body), 11f, palette.muted))
        body.addView(gap(8))
        body.addView(
            text(
                getString(R.string.doctor_adb_commands, packageName),
                10f,
                palette.muted
            ).apply { typeface = Typeface.MONOSPACE }
        )
        body.addView(gap(8))
        body.addView(docButton(R.string.doctor_copy_adb) { copyText(getString(R.string.doctor_adb_commands, packageName), R.string.doctor_adb_copied) })

        // --- actions -------------------------------------------------------
        body.addView(divider(palette))
        body.addView(label(getString(R.string.doctor_section_actions), palette))
        body.addView(
            docButton(R.string.doctor_refresh) { refreshDoctor() }
        )
        body.addView(gap(6))
        body.addView(
            docButton(R.string.doctor_copy) { copyText(Json.encode(doctorDocument ?: emptyMap<String, Any?>()), R.string.doctor_copied) }
        )
        body.addView(gap(6))
        body.addView(
            docButton(R.string.doctor_open_battery_exempt) { confirmBatteryExemption() }
        )
        body.addView(gap(6))
        body.addView(
            docButton(R.string.doctor_open_battery) {
                openSystemSettings(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            }
        )
        body.addView(gap(6))
        body.addView(
            docButton(R.string.doctor_open_notifications) {
                openSystemSettings(
                    android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS,
                    android.provider.Settings.EXTRA_APP_PACKAGE to packageName
                )
            }
        )
        body.addView(gap(6))
        body.addView(
            docButton(R.string.doctor_open_app) {
                openSystemSettings(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    null,
                    "package:$packageName"
                )
            }
        )
        doctorDetail = text("", 11f, palette.muted)
        body.addView(gap(8))
        body.addView(doctorDetail)
    }

    private fun docButton(res: Int, onClick: () -> Unit): TextView = pill(
        value = getString(res),
        textColor = palette.onSurface,
        fill = palette.background,
        rippleColor = palette.ripple,
        stroke = palette.border,
        onClick = onClick
    ).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }

    // -------------------------------------------------------- AI gateway (D94)

    /**
     * Providers and models, as one card (D94).
     *
     * The screen never holds a key in a field it later reads back: the key is
     * typed once, sent, sealed by the engine and replaced by "key stored". A
     * refusal from the engine (a bad URL, a duplicate id) is shown with its own
     * code instead of "it failed".
     */
    private fun buildAiSection(body: LinearLayout) {
        if (!BuildConfig.GROMSERVER) {
            body.addView(text(getString(R.string.ai_unavailable), 12f, palette.muted))
            return
        }
        body.addView(text(getString(R.string.ai_hint), 12f, palette.muted))
        body.addView(gap(10))

        aiToggleRow = actionRowState(getString(R.string.ai_toggle), palette) { toggleAiEnabled() }
        body.addView(aiToggleRow.first)
        body.addView(divider(palette))

        body.addView(label(getString(R.string.ai_section_providers), palette))
        aiProviderList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(aiProviderList)
        body.addView(gap(8))
        body.addView(
            docButton(R.string.ai_add_provider) { showAddProviderDialog() }
        )

        body.addView(divider(palette))
        body.addView(label(getString(R.string.ai_section_models), palette))
        aiModelList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(aiModelList)
        body.addView(gap(8))
        body.addView(
            docButton(R.string.ai_add_model) { showAddModelDialog() }
        )

        body.addView(divider(palette))
        aiDefaultLine = text("", 12f, palette.muted)
        body.addView(aiDefaultLine)
        aiDetail = text("", 11f, palette.muted)
        body.addView(gap(4))
        body.addView(aiDetail)
    }

    /** Reads the gateway document from the engine, off the main thread. */
    private fun loadAi() {
        if (!BuildConfig.GROMSERVER) return
        Thread {
            val document = runCatching { aiCall { it.aiStatusJson() } }.getOrNull()
            handler.post {
                if (document != null) {
                    aiLoaded = true
                    aiStatusDoc = document
                    renderAi()
                } else if (::aiDetail.isInitialized) {
                    aiDetail.text = getString(R.string.state_offline)
                }
            }
        }.start()
    }

    /**
     * Runs one mutating call and adopts the status document it returns. The
     * engine's own code is what reaches the operator: `AI_UNKNOWN_MODEL` and
     * `BAD_PROVIDER_URL` are actionable, "failed" is not.
     */
    private fun applyAi(block: (IGromServer) -> String, successRes: Int) {
        if (!connected) {
            toast(getString(R.string.toast_not_bound, getString(R.string.ui_ai)))
            return
        }
        Thread {
            val result = runCatching { aiCall { block(it) } }
            handler.post {
                result.fold(
                    onSuccess = { document ->
                        aiStatusDoc = document
                        aiLoaded = true
                        lastAiSignature = null
                        toast(getString(successRes))
                        renderAi()
                    },
                    onFailure = { failure ->
                        toast(failure.message ?: getString(R.string.ai_saved))
                        loadAi()
                    }
                )
            }
        }.start()
    }

    /** The measured test is the only way a provider lamp turns green (D96). */
    private fun probeAiProvider(id: String) {
        if (!connected) {
            toast(getString(R.string.toast_not_bound, getString(R.string.ui_ai)))
            return
        }
        toast(getString(R.string.ai_test_running))
        Thread {
            val result = runCatching {
                val server = client.server
                    ?: throw IllegalStateException(getString(R.string.state_offline))
                JsonParser.parseObjectOrNull(server.aiProbeProviderJson(id))
                    ?: throw IllegalStateException("the engine returned no document")
            }
            handler.post {
                val probe = result.getOrNull()
                if (probe == null) {
                    toast(result.exceptionOrNull()?.message ?: getString(R.string.ai_saved))
                } else if (probe["ok"] == true) {
                    toast(
                        getString(
                            R.string.ai_test_ok,
                            (probe["latencyMs"] as? Number)?.toLong() ?: 0L
                        )
                    )
                } else {
                    val reason = (probe["detail"] as? String)
                        ?: (probe["code"] as? String)
                        ?: getString(R.string.ai_saved)
                    toast(getString(R.string.ai_test_failed, reason))
                }
                loadAi()
            }
        }.start()
    }

    private fun aiCall(block: (IGromServer) -> String): Map<String, Any?> {
        val server = client.server
            ?: throw IllegalStateException(getString(R.string.state_offline))
        return JsonParser.parseObjectOrNull(block(server))
            ?: throw IllegalStateException("the engine returned no document")
    }

    private fun renderAi() {
        if (!BuildConfig.GROMSERVER || !::aiProviderList.isInitialized) return
        val doc = aiStatusDoc ?: return
        val providers = (doc["providers"] as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }
        val models = (doc["models"] as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }

        val signature = buildString {
            append(doc["enabled"])
            append('|').append(doc["defaultModel"])
            append('|').append(doc["error"])
            for (provider in providers) {
                append('|').append(provider["id"]).append(':').append(provider["enabled"])
                append(':').append(provider["keySet"])
                append(':').append((provider["probe"] as? Map<*, *>)?.get("ok"))
            }
            for (model in models) {
                append('|').append(model["id"]).append(':').append(model["enabled"])
            }
        }
        if (signature == lastAiSignature) return
        lastAiSignature = signature

        aiToggleRow.second.text = if (doc["enabled"] == true) {
            getString(R.string.ai_state_on)
        } else {
            getString(R.string.ai_state_off)
        }

        aiProviderList.removeAllViews()
        if (providers.isEmpty()) {
            aiProviderList.addView(text(getString(R.string.ai_none_providers), 12f, palette.muted))
        } else {
            for (provider in providers) aiProviderList.addView(aiProviderRow(provider))
        }

        aiModelList.removeAllViews()
        if (models.isEmpty()) {
            aiModelList.addView(text(getString(R.string.ai_none_models), 12f, palette.muted))
        } else {
            for (model in models) aiModelList.addView(aiModelRow(model))
        }

        val default = doc["defaultModel"] as? String
        aiDefaultLine.text = if (default.isNullOrEmpty()) {
            getString(R.string.ai_no_default)
        } else {
            getString(R.string.ai_default_model, default)
        }
        val error = doc["error"] as? String
        aiDetail.text = when {
            error != null -> getString(R.string.ai_error_line, error)
            doc["enabled"] != true -> getString(R.string.ai_off_note)
            else -> ""
        }
    }

    private fun aiProviderRow(provider: Map<*, *>): View {
        val id = provider["id"] as? String ?: ""
        val keySet = provider["keySet"] == true
        val enabled = provider["enabled"] == true
        val probe = provider["probe"] as? Map<*, *>
        val lamp = when {
            !enabled -> Lamp.UNKNOWN
            !keySet -> Lamp.OFF
            probe == null -> Lamp.UNKNOWN
            probe["ok"] == true -> Lamp.ON
            else -> Lamp.OFF
        }
        val modelCount = (provider["modelCount"] as? Number)?.toInt() ?: 0
        val modelText = if (modelCount == 0) {
            getString(R.string.ai_no_models)
        } else {
            resources.getQuantityString(R.plurals.ai_model_count, modelCount, modelCount)
        }
        val detail = getString(
            R.string.ai_provider_detail,
            provider["protocol"]?.toString() ?: "",
            if (keySet) getString(R.string.ai_key_set) else getString(R.string.ai_key_missing),
            modelText
        )
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener { showProviderDialog(id) }
            addView(lampView(lamp, palette))
            addView(
                LinearLayout(this@GromActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(text(provider["title"]?.toString() ?: id, 14f, palette.onSurface))
                    addView(gap(2))
                    addView(text(detail, 11f, palette.muted))
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(text("\u203A", 20f, palette.muted))
        }
    }

    private fun aiModelRow(model: Map<*, *>): View {
        val id = model["id"] as? String ?: ""
        val enabled = model["enabled"] == true
        val available = model["available"] == true
        val lamp = when {
            !enabled -> Lamp.UNKNOWN
            available -> Lamp.ON
            else -> Lamp.OFF
        }
        val detail = getString(
            R.string.ai_model_detail,
            model["providerTitle"]?.toString() ?: "",
            if (available) getString(R.string.ai_state_on) else getString(R.string.ai_not_available)
        )
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener { showModelDialog(id) }
            addView(lampView(lamp, palette))
            addView(
                LinearLayout(this@GromActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(text(id, 14f, palette.onSurface))
                    addView(gap(2))
                    addView(text(detail, 11f, palette.muted))
                },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(text("\u203A", 20f, palette.muted))
        }
    }

    private fun toggleAiEnabled() {
        val next = aiStatusDoc?.get("enabled") != true
        applyAi({ it.aiConfigureJson(Json.encode(mapOf("enabled" to next))) }, R.string.ai_saved)
    }

    private fun showAddProviderDialog() {
        var kind = AiProviderKind.OPENAI
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
        }
        val idInput = EditText(this).apply {
            hint = getString(R.string.ai_field_id)
            setSingleLine()
        }
        val titleInput = EditText(this).apply {
            hint = getString(R.string.ai_field_title)
            setSingleLine()
        }
        val baseInput = EditText(this).apply {
            hint = kind.defaultBaseUrl.ifEmpty { getString(R.string.ai_field_base_url) }
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val kindRow = text(getString(R.string.ai_field_kind, kind.wireName), 13f, palette.onSurface)
            .apply {
                setPadding(0, dp(12), 0, dp(12))
                isClickable = true
                setOnClickListener {
                    val kinds = AiProviderKind.entries.map { it.wireName }
                    AlertDialog.Builder(this@GromActivity)
                        .setTitle(R.string.ai_kind_pick)
                        .setItems(kinds.toTypedArray()) { _, which ->
                            kind = AiProviderKind.entries[which]
                            text = getString(R.string.ai_field_kind, kind.wireName)
                            // The placeholder follows the kind, so an operator
                            // who never types a URL still sees where it goes.
                            baseInput.hint = kind.defaultBaseUrl.ifEmpty {
                                getString(R.string.ai_field_base_url)
                            }
                        }
                        .show()
                }
            }
        val keyInput = EditText(this).apply {
            hint = getString(R.string.ai_field_api_key)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val enabledBox = CheckBox(this).apply {
            setText(R.string.ai_field_enabled)
            isChecked = true
        }
        column.addView(idInput)
        column.addView(titleInput)
        column.addView(kindRow)
        column.addView(baseInput)
        column.addView(keyInput)
        column.addView(enabledBox)
        column.addView(
            text(getString(R.string.ai_dialog_provider_body), 11f, palette.muted)
        )

        AlertDialog.Builder(this)
            .setTitle(R.string.ai_dialog_add_provider)
            .setView(column)
            .setPositiveButton(R.string.ai_action_save) { _, _ ->
                val id = idInput.text.toString().trim()
                if (id.isEmpty()) {
                    toast(getString(R.string.ai_id_required))
                    return@setPositiveButton
                }
                applyAi({
                    it.aiSaveProviderJson(
                        Json.encode(
                            mapOf(
                                "id" to id,
                                "kind" to kind.wireName,
                                "title" to titleInput.text.toString().trim(),
                                "baseUrl" to baseInput.text.toString().trim(),
                                "apiKey" to keyInput.text.toString().trim()
                                    .takeIf { value -> value.isNotEmpty() },
                                "enabled" to enabledBox.isChecked
                            )
                        )
                    )
                }, R.string.ai_saved)
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun showProviderDialog(id: String) {
        val provider = (aiStatusDoc?.get("providers") as? List<*>)
            .orEmpty()
            .mapNotNull { it as? Map<*, *> }
            .firstOrNull { it["id"] == id } ?: return

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
        }
        val kind = AiProviderKind.fromWire(provider["kind"] as? String)
        val baseInput = EditText(this).apply {
            setText(provider["baseUrl"] as? String ?: "")
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            hint = kind?.defaultBaseUrl ?: getString(R.string.ai_field_base_url)
        }
        val keyInput = EditText(this).apply {
            hint = getString(R.string.ai_field_api_key_keep)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val clearBox = CheckBox(this).apply {
            setText(R.string.ai_action_clear_key)
            // An explicit action, never a default: a checked box here used to
            // discard a key that had just been pasted.
            isChecked = false
        }
        val titleInput = EditText(this).apply {
            setText(provider["title"] as? String ?: id)
            setSingleLine()
        }
        val enabledBox = CheckBox(this).apply {
            setText(R.string.ai_field_enabled)
            isChecked = provider["enabled"] == true
        }
        column.addView(titleInput)
        column.addView(baseInput)
        column.addView(keyInput)
        column.addView(clearBox)
        column.addView(enabledBox)
        column.addView(
            text(
                getString(R.string.ai_key_note, if (provider["keySet"] == true) {
                    getString(R.string.ai_key_set)
                } else {
                    getString(R.string.ai_key_missing)
                }),
                11f,
                palette.muted
            )
        )

        val canTest = provider["keySet"] == true

        AlertDialog.Builder(this)
            .setTitle(provider["title"]?.toString() ?: id)
            .setView(column)
            .setPositiveButton(R.string.ai_action_save) { _, _ ->
                applyAi({
                    it.aiSaveProviderJson(
                        Json.encode(
                            mapOf(
                                "id" to id,
                                "title" to titleInput.text.toString().trim(),
                                "baseUrl" to baseInput.text.toString().trim(),
                                "apiKey" to keyInput.text.toString().trim()
                                    .takeIf { value -> value.isNotEmpty() },
                                "clearKey" to clearBox.isChecked,
                                "enabled" to enabledBox.isChecked
                            )
                        )
                    )
                }, R.string.ai_saved)
            }
            .setNeutralButton(R.string.ai_action_test, null)
            .setNegativeButton(R.string.ai_action_remove, null)
            .create()
            .apply {
                setOnShowListener {
                    getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                        if (!canTest) {
                            toast(getString(R.string.ai_test_failed, getString(R.string.ai_key_missing)))
                            return@setOnClickListener
                        }
                        dismiss()
                        probeAiProvider(id)
                    }
                    getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                        dismiss()
                        confirmRemoveProvider(id, provider["title"]?.toString() ?: id)
                    }
                }
                show()
            }
    }

    private fun showAddModelDialog() {
        val providers = (aiStatusDoc?.get("providers") as? List<*>)
            .orEmpty()
            .mapNotNull { it as? Map<*, *> }
        if (providers.isEmpty()) {
            toast(getString(R.string.ai_provider_required))
            return
        }
        var providerId = providers.first()["id"] as? String ?: ""
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
        }
        val idInput = EditText(this).apply {
            hint = getString(R.string.ai_field_id)
            setSingleLine()
        }
        val providerRow = text(getString(R.string.ai_field_provider, providerId), 13f, palette.onSurface)
            .apply {
                setPadding(0, dp(12), 0, dp(12))
                isClickable = true
                setOnClickListener {
                    val ids = providers.mapNotNull { it["id"] as? String }
                    AlertDialog.Builder(this@GromActivity)
                        .setTitle(R.string.ai_provider_pick)
                        .setItems(ids.toTypedArray()) { _, which ->
                            providerId = ids[which]
                            text = getString(R.string.ai_field_provider, providerId)
                        }
                        .show()
                }
            }
        val upstreamInput = EditText(this).apply {
            hint = getString(R.string.ai_field_upstream)
            setSingleLine()
        }
        val titleInput = EditText(this).apply {
            hint = getString(R.string.ai_field_title)
            setSingleLine()
        }
        val enabledBox = CheckBox(this).apply {
            setText(R.string.ai_field_enabled)
            isChecked = true
        }
        column.addView(idInput)
        column.addView(providerRow)
        column.addView(upstreamInput)
        column.addView(titleInput)
        column.addView(enabledBox)

        AlertDialog.Builder(this)
            .setTitle(R.string.ai_dialog_add_model)
            .setView(column)
            .setPositiveButton(R.string.ai_action_save) { _, _ ->
                val id = idInput.text.toString().trim()
                if (id.isEmpty()) {
                    toast(getString(R.string.ai_id_required))
                    return@setPositiveButton
                }
                applyAi({
                    it.aiSaveModelJson(
                        Json.encode(
                            mapOf(
                                "id" to id,
                                "provider" to providerId,
                                "upstream" to upstreamInput.text.toString().trim()
                                    .takeIf { value -> value.isNotEmpty() },
                                "title" to titleInput.text.toString().trim(),
                                "enabled" to enabledBox.isChecked
                            )
                        )
                    )
                }, R.string.ai_saved)
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun showModelDialog(id: String) {
        val model = (aiStatusDoc?.get("models") as? List<*>)
            .orEmpty()
            .mapNotNull { it as? Map<*, *> }
            .firstOrNull { it["id"] == id } ?: return

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
        }
        val upstreamInput = EditText(this).apply {
            setText(model["upstream"] as? String ?: id)
            setSingleLine()
            hint = getString(R.string.ai_field_upstream)
        }
        val titleInput = EditText(this).apply {
            setText(model["title"] as? String ?: id)
            setSingleLine()
        }
        val enabledBox = CheckBox(this).apply {
            setText(R.string.ai_field_enabled)
            isChecked = model["enabled"] == true
        }
        val tokensInput = EditText(this).apply {
            hint = getString(R.string.ai_field_max_tokens)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_NUMBER
            (model["maxOutputTokens"] as? Number)?.let { setText(it.toString()) }
        }
        column.addView(upstreamInput)
        column.addView(titleInput)
        column.addView(tokensInput)
        column.addView(enabledBox)

        AlertDialog.Builder(this)
            .setTitle(id)
            .setView(column)
            .setPositiveButton(R.string.ai_action_save) { _, _ ->
                val tokens = tokensInput.text.toString().trim().toIntOrNull()
                applyAi({
                    it.aiSaveModelJson(
                        Json.encode(
                            mapOf(
                                "id" to id,
                                "provider" to (model["provider"] as? String),
                                "upstream" to upstreamInput.text.toString().trim()
                                    .takeIf { value -> value.isNotEmpty() },
                                "title" to titleInput.text.toString().trim(),
                                "enabled" to enabledBox.isChecked,
                                "maxOutputTokens" to tokens
                            )
                        )
                    )
                }, R.string.ai_saved)
            }
            .setNeutralButton(R.string.ai_action_set_default, null)
            .setNegativeButton(R.string.ai_action_remove, null)
            .create()
            .apply {
                setOnShowListener {
                    getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                        dismiss()
                        applyAiRefreshing(R.string.ai_default_saved) {
                            it.aiConfigureJson(Json.encode(mapOf("defaultModel" to id)))
                        }
                    }
                    getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                        dismiss()
                        confirmRemoveModel(id)
                    }
                }
                show()
            }
    }

    /**
     * A mutation whose success message is set by the caller (the default
     * picker). It reports success only after the engine accepted the change —
     * the answer decides what is shown, not the tap.
     */
    private fun applyAiRefreshing(successRes: Int, block: (IGromServer) -> String) {
        Thread {
            val result = runCatching { aiCall { block(it) } }
            handler.post {
                result.onSuccess {
                    aiStatusDoc = it
                    lastAiSignature = null
                    renderAi()
                    toast(getString(successRes))
                }.onFailure { failure ->
                    toast(failure.message ?: getString(R.string.ai_saved))
                }
            }
        }.start()
    }

    private fun confirmRemoveProvider(id: String, title: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.ai_remove_provider_title)
            .setMessage(getString(R.string.ai_remove_provider_body, title))
            .setPositiveButton(R.string.ai_action_remove) { _, _ ->
                applyAi({ it.aiRemoveProvider(id) }, R.string.ai_removed)
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun confirmRemoveModel(id: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.ai_action_remove)
            .setMessage(getString(R.string.ai_remove_model_body, id))
            .setPositiveButton(R.string.ai_action_remove) { _, _ ->
                applyAi({ it.aiRemoveModel(id) }, R.string.ai_removed)
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun buildSshSection(body: LinearLayout) {
        body.addView(text(getString(R.string.ssh_hint), 12f, palette.muted))
        body.addView(gap(8))
        sshList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(sshList)
        body.addView(gap(10))
        body.addView(
            pill(
                value = getString(R.string.ssh_add),
                textColor = palette.onSurface,
                fill = palette.background,
                rippleColor = palette.ripple,
                stroke = palette.border,
                onClick = { showTargetEditor(null) }
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
        )
    }


    /**
     * Devices (D70-D75).
     *
     * The identity block is what the operator compares on two screens; the peer
     * rows carry measured lamps only. Nothing here polls: the section loads once
     * when opened (and on Refresh), because a phone that pretends to watch other
     * phones around the clock would be the exact lie the lamps avoid.
     */
    private fun buildFleetSection(body: LinearLayout) {
        if (!BuildConfig.GROMSERVER) {
            body.addView(text(getString(R.string.fleet_unavailable), 12f, palette.muted))
            return
        }
        body.addView(text(getString(R.string.fleet_hint), 12f, palette.muted))
        body.addView(gap(12))

        body.addView(label(getString(R.string.fleet_this_device), palette))
        fleetIdentityLabel = text("", 15f, palette.onSurface, Typeface.BOLD)
        fleetIdentityDetail = text("", 11f, palette.muted)
        fleetIdentityNote = text("", 11f, palette.negative)
        body.addView(gap(4))
        body.addView(fleetIdentityLabel)
        body.addView(gap(2))
        body.addView(fleetIdentityDetail)
        body.addView(gap(2))
        body.addView(fleetIdentityNote)
        body.addView(gap(8))
        body.addView(
            fleetButton(R.string.fleet_copy_identity) { copyFleetIdentity() }
        )
        body.addView(gap(6))
        body.addView(
            fleetButton(R.string.fleet_reset_identity) { confirmResetIdentity() }
        )

        body.addView(divider(palette))
        body.addView(label(getString(R.string.fleet_paired_devices), palette))
        fleetList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(fleetList)
        body.addView(gap(12))
        body.addView(fleetButton(R.string.fleet_pair) { showPairPicker() })
        body.addView(gap(6))
        body.addView(fleetButton(R.string.fleet_grant) { showGrantDialog() })
        body.addView(gap(6))
        body.addView(fleetButton(R.string.fleet_refresh) { refreshFleet() })
        fleetDetail = text("", 11f, palette.muted)
        body.addView(gap(6))
        body.addView(fleetDetail)
        body.addView(gap(12))
        body.addView(text(getString(R.string.fleet_pair_warning), 11f, palette.muted))
    }

    private fun fleetButton(res: Int, onClick: () -> Unit): TextView = pill(
        value = getString(res),
        textColor = palette.onSurface,
        fill = palette.background,
        rippleColor = palette.ripple,
        stroke = palette.border,
        onClick = onClick
    ).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }

    // ------------------------------------------------------- Server network (D99)

    private fun buildMeshSection(body: LinearLayout) {
        if (!BuildConfig.GROMSERVER) {
            body.addView(text(getString(R.string.mesh_unavailable), 12f, palette.muted))
            return
        }
        body.addView(text(getString(R.string.mesh_hint), 12f, palette.muted))
        body.addView(gap(10))
        meshStateText = text("", 13f, palette.onSurface)
        meshRadiosText = text("", 11f, palette.muted)
        body.addView(meshStateText)
        body.addView(gap(10))
        body.addView(label(getString(R.string.mesh_radios), palette))
        body.addView(gap(4))
        body.addView(meshRadiosText)

        body.addView(divider(palette))
        body.addView(label(getString(R.string.mesh_bluetooth), palette))
        body.addView(text(getString(R.string.mesh_bluetooth_hint), 11f, palette.muted))
        body.addView(gap(6))
        // The switch decides whether Grom uses Bluetooth. It is deliberately
        // *not* the system radio switch: Android 13+ refuses enable()/disable()
        // for apps, so when the radio is off the screen offers the settings
        // page instead of pretending it can flip it.
        meshBluetoothText = text("", 13f, palette.onSurface)
        body.addView(meshBluetoothText)
        body.addView(gap(6))
        meshBluetoothButton = fleetButton(R.string.mesh_bluetooth_disable) { toggleMeshBluetooth() }
        body.addView(meshBluetoothButton)
        meshBluetoothSettingsButton = fleetButton(R.string.mesh_open_bluetooth_settings) {
            // Android's own page. Never ACTION_REQUEST_ENABLE: Grom may not ask
            // to switch the radio behind the operator's back (D109).
            openSystemSettings(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)
        }
        meshBluetoothSettingsButton.visibility = View.GONE
        body.addView(gap(6))
        body.addView(meshBluetoothSettingsButton)

        body.addView(divider(palette))
        meshToggleButton = fleetButton(R.string.mesh_enable) { toggleMesh() }
        body.addView(meshToggleButton)
        body.addView(gap(6))
        body.addView(fleetButton(R.string.mesh_scan) { scanMesh() })
        body.addView(gap(6))
        body.addView(fleetButton(R.string.mesh_refresh) { refreshMeshServices() })

        body.addView(divider(palette))
        body.addView(label(getString(R.string.mesh_nearby), palette))
        meshNearbyList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(meshNearbyList)

        body.addView(divider(palette))
        body.addView(label(getString(R.string.mesh_servers), palette))
        meshServerList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(meshServerList)
        meshDetail = text("", 11f, palette.muted)
        body.addView(gap(6))
        body.addView(meshDetail)
    }

    /**
     * Reads the engine's measurement now. There is no poll: this runs when the
     * section opens, when the operator taps Refresh, and after an action.
     */
    private fun refreshMesh() {
        if (!connected) {
            toast(getString(R.string.toast_not_bound, getString(R.string.ui_mesh)))
            return
        }
        if (meshRefreshing) return
        meshRefreshing = true
        Thread {
            val document = runCatching { fleetDoc { it.meshStatusJson() } }.getOrNull()
            handler.post {
                meshRefreshing = false
                if (document != null) {
                    meshScreen = MeshModel.parse(document)
                    lastMeshSignature = null
                    renderMesh()
                }
            }
        }.start()
    }

    /** Re-reads each paired server's published services, then repaints. */
    private fun refreshMeshServices() {
        if (!connected) {
            toast(getString(R.string.toast_not_bound, getString(R.string.ui_mesh)))
            return
        }
        if (meshRefreshing) return
        meshRefreshing = true
        if (::meshDetail.isInitialized) meshDetail.text = getString(R.string.mesh_scanning)
        Thread {
            runCatching { fleetDoc { it.meshRefreshJson() } }
            val document = runCatching { fleetDoc { it.meshStatusJson() } }.getOrNull()
            handler.post {
                meshRefreshing = false
                if (document != null) {
                    meshScreen = MeshModel.parse(document)
                    lastMeshSignature = null
                    renderMesh()
                    if (::meshDetail.isInitialized) meshDetail.text = ""
                }
            }
        }.start()
    }

    private fun scanMesh() {
        if (!connected) return
        // Scan is also the first thing an operator taps after enabling
        // discovery, so it asks for the radios' runtime permissions rather than
        // scanning into a `MESH_PERMISSION_REQUIRED` refusal.
        val missing = missingMeshPermissions()
        if (missing.isNotEmpty()) {
            pendingMeshScan = true
            requestPermissions(missing.toTypedArray(), REQUEST_MESH_PERMISSIONS)
            return
        }
        if (::meshDetail.isInitialized) meshDetail.text = getString(R.string.mesh_scanning)
        Thread {
            val result = runCatching { fleetDoc { it.meshScanJson() } }
            handler.post {
                result.getOrNull()?.let {
                    meshScreen = MeshModel.parse(it)
                    lastMeshSignature = null
                    renderMesh()
                }
                if (::meshDetail.isInitialized) meshDetail.text = ""
                result.exceptionOrNull()?.let { toast(meshFailure(it)) }
            }
        }.start()
    }

    private fun toggleMesh() {
        if (!connected) return
        val next = !(meshScreen?.enabled ?: false)
        // Turning discovery on needs its runtime permissions first: the engine
        // reports which are missing, and asking only after the radios have
        // failed would leave the operator with an error they cannot fix here.
        if (next) {
            val missing = missingMeshPermissions()
            if (missing.isNotEmpty()) {
                pendingMeshEnable = true
                requestPermissions(missing.toTypedArray(), REQUEST_MESH_PERMISSIONS)
                return
            }
        }
        applyMeshEnabled(next)
    }

    private fun applyMeshEnabled(enabled: Boolean) = applyMeshSettings(mapOf("enabled" to enabled))

    /**
     * Writes one or more mesh switches through the single `meshConfigureJson`
     * call. Absent fields keep their value in the engine, so the Bluetooth
     * toggle cannot accidentally turn discovery off.
     */
    private fun applyMeshSettings(fields: Map<String, Any?>) {
        Thread {
            val result = runCatching {
                fleetDoc { it.meshConfigureJson(Json.encode(fields)) }
            }
            handler.post {
                val document = result.getOrNull()
                if (document != null) {
                    meshScreen = MeshModel.parse(document)
                    lastMeshSignature = null
                    renderMesh()
                } else {
                    toast(meshFailure(result.exceptionOrNull()))
                }
            }
        }.start()
    }

    /**
     * Bluetooth on/off for the mesh (D109).
     *
     * Turning it on asks for the Bluetooth runtime permissions first — the same
     * way discovery does — because a radio that starts without them only
     * produces `MESH_PERMISSION_REQUIRED`. Turning it off never needs anything.
     */
    private fun toggleMeshBluetooth() {
        if (!connected) return
        val next = !(meshScreen?.bluetooth ?: true)
        if (next) {
            val missing = bluetoothPermissions()
            if (missing.isNotEmpty()) {
                pendingMeshBluetooth = true
                requestPermissions(missing.toTypedArray(), REQUEST_MESH_PERMISSIONS)
                return
            }
        }
        applyMeshSettings(mapOf("bluetooth" to next))
    }

    /** The runtime permissions this phone's radios still need, if any. */
    private fun missingMeshPermissions(): List<String> =
        meshScreen?.radios.orEmpty()
            .flatMap { it.missingPermissions }
            .distinct()

    /** Only the Bluetooth radios' missing permissions, for the Bluetooth switch. */
    private fun bluetoothPermissions(): List<String> =
        meshScreen?.radios.orEmpty()
            .filter { it.transport == "bluetooth_classic" || it.transport == "bluetooth_le" }
            .flatMap { it.missingPermissions }
            .distinct()

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_MESH_PERMISSIONS) return
        val enable = pendingMeshEnable
        val scan = pendingMeshScan
        val bluetooth = pendingMeshBluetooth
        pendingMeshEnable = false
        pendingMeshScan = false
        pendingMeshBluetooth = false
        // Re-measure first: the rows then say what is still missing instead of
        // assuming the grant covered everything that was asked for.
        refreshMesh()
        if (bluetooth) applyMeshSettings(mapOf("bluetooth" to true))
        if (enable) applyMeshEnabled(true)
        if (scan) scanMesh()
    }

    /**
     * A radio's code in words. A code with a platform detail
     * (`BLE_ADVERTISE_FAILED:1`) keeps the raw text in parentheses: the sentence
     * says what happened, the code is what a bug report needs.
     */
    private fun meshRadioDetail(radio: MeshRadioRow): String {
        val raw = radio.error ?: return getString(R.string.mesh_radio_not_supported)
        val res = MeshModel.radioErrorRes(raw) ?: return raw
        val sentence = getString(res)
        return if (raw.contains(':')) "$sentence ($raw)" else sentence
    }

    private fun meshFailure(failure: Throwable?): String {
        val message = failure?.message.orEmpty()
        return when {
            message.contains("MESH_DISABLED") -> getString(R.string.mesh_state_off)
            message.contains("MESH_PERMISSION_REQUIRED") -> getString(R.string.mesh_radio_missing, "nearby devices")
            else -> message.ifEmpty { getString(R.string.mesh_state_off) }
        }
    }

    private fun renderMesh() {
        val screen = meshScreen ?: return
        if (!::meshStateText.isInitialized) return

        val signature = buildString {
            append(screen.enabled).append('|')
            append(screen.bluetooth).append('|').append(screen.bluetoothOn).append('|')
            append(screen.nearby.size).append('|')
            for (radio in screen.radios) {
                append(radio.transport).append(':').append(radio.inUse).append(':')
                append(radio.available).append(':').append(radio.platformOn).append(':')
                append(radio.error).append(':')
                append(radio.missingPermissions.size).append('|')
                // D115: part of the signature, so a build that loses a radio
                // redraws the row instead of keeping a stale "ready".
                append(radio.notInBuild.size).append('|')
            }
            for (server in screen.servers) {
                append(server.nodeId).append(':').append(server.state).append(':')
                append(server.services.size).append(':').append(server.sharedServices.size).append('|')
            }
        }
        if (signature == lastMeshSignature) return
        lastMeshSignature = signature

        meshStateText.text = if (screen.enabled) {
            getString(R.string.mesh_state_on) + " · " + getString(
                R.string.mesh_summary,
                MeshModel.summary(screen.servers)
            )
        } else {
            getString(R.string.mesh_state_off)
        }
        if (::meshToggleButton.isInitialized) {
            meshToggleButton.text = getString(
                if (screen.enabled) R.string.mesh_disable else R.string.mesh_enable
            )
        }

        // Bluetooth: the switch Grom owns, and the fact about the switch it does
        // not (D109). A radio the operator switched off is stated as a fact, not
        // as a failure, and the system page is offered rather than opened.
        if (::meshBluetoothText.isInitialized) {
            // D115: in a core-profile build the Bluetooth switch controls
            // nothing, because no Bluetooth permission is declared. Stating the
            // fact beats a switch that flips a setting with no radio behind it.
            val absent = screen.bluetoothAbsent()
            val systemOff = !absent && screen.bluetooth && screen.bluetoothOn == false
            meshBluetoothText.text = if (absent) {
                getString(R.string.mesh_bluetooth_not_in_build)
            } else {
                buildString {
                    append(
                        getString(
                            if (screen.bluetooth) R.string.mesh_bluetooth_on
                            else R.string.mesh_bluetooth_off
                        )
                    )
                    if (systemOff) {
                        append("\n").append(getString(R.string.mesh_bluetooth_system_off))
                    }
                }
            }
            meshBluetoothButton.text = getString(
                if (screen.bluetooth) R.string.mesh_bluetooth_disable
                else R.string.mesh_bluetooth_enable
            )
            meshBluetoothButton.visibility = if (absent) View.GONE else View.VISIBLE
            if (::meshBluetoothSettingsButton.isInitialized) {
                meshBluetoothSettingsButton.visibility =
                    if (systemOff) View.VISIBLE else View.GONE
            }
        }

        meshRadiosText.text = buildString {
            if (screen.needsDataPlane()) {
                append(getString(R.string.mesh_data_plane_off)).append("\n")
            }
            // D115: the headline for a build with no radios at all. It goes first
            // because it explains every row below it.
            if (screen.profile == "core") {
                append(getString(R.string.mesh_profile_core)).append("\n")
            }
            for (radio in screen.radios) {
                if (isNotEmpty()) append("\n")
                append(getString(MeshModel.transportRes(radio.transport))).append(": ")
                append(
                    when {
                        // D115: a radio this build never declared outranks every
                        // other state. Our own switch, the system radio and a
                        // permission dialog are all irrelevant to a radio that
                        // is not in the app.
                        radio.notInBuild.isNotEmpty() -> getString(
                            R.string.mesh_radio_not_in_build
                        )
                        // Left out by the Bluetooth switch: not an error, and
                        // not "ready" either.
                        !radio.inUse -> getString(R.string.mesh_radio_off_for_mesh)
                        // The system radio is off. Grom cannot flip it, so the
                        // row names the switch the operator has to use.
                        radio.platformOn == false -> getString(MeshModel.platformOffRes(radio.transport))
                        radio.missingPermissions.isNotEmpty() -> getString(
                            R.string.mesh_radio_missing,
                            radio.missingPermissions.joinToString(", ")
                        )
                        // `available` is only a capability: the adapter can still
                        // refuse to start (advertisement too large, stack busy),
                        // and that refusal used to read "ready" while nothing was
                        // sent. Any recorded failure wins over the capability.
                        radio.error != null -> getString(
                            R.string.mesh_radio_error,
                            meshRadioDetail(radio)
                        )
                        !radio.available -> getString(
                            R.string.mesh_radio_error,
                            getString(R.string.mesh_radio_not_supported)
                        )
                        else -> getString(R.string.mesh_radio_ok)
                    }
                )
            }
            append("\n")
            append(
                if (screen.localServices.isEmpty()) {
                    getString(R.string.mesh_no_local_services)
                } else {
                    getString(
                        R.string.mesh_local_services,
                        screen.localServices.joinToString(", ")
                    )
                }
            )
        }

        meshNearbyList.removeAllViews()
        if (screen.nearby.isEmpty()) {
            meshNearbyList.addView(text(getString(R.string.mesh_none_nearby), 12f, palette.muted))
        } else {
            for (candidate in screen.nearby) {
                meshNearbyList.addView(meshNearbyRowView(candidate))
                meshNearbyList.addView(divider(palette))
            }
        }

        meshServerList.removeAllViews()
        if (screen.servers.isEmpty()) {
            meshServerList.addView(text(getString(R.string.mesh_none_servers), 12f, palette.muted))
        } else {
            for (server in screen.servers) {
                meshServerList.addView(meshServerRowView(server))
                meshServerList.addView(divider(palette))
            }
        }
    }

    private fun meshNearbyRowView(candidate: MeshNearbyRow): View {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(
            text(MeshModel.nearbyLabel(candidate), 14f, palette.onSurface, Typeface.BOLD)
        )
        val trust = getString(
            if (candidate.signedBeacon) R.string.mesh_signed else R.string.mesh_unsigned
        )
        val detail = if (candidate.address.isNotEmpty()) {
            getString(
                R.string.mesh_candidate_detail,
                getString(MeshModel.transportRes(candidate.transport)),
                candidate.address
            ) + " · " + trust
        } else {
            getString(MeshModel.transportRes(candidate.transport)) + " · " + trust
        }
        column.addView(text(detail, 11f, palette.muted))
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener { showMeshCandidateDialog(candidate) }
            addView(lampView(Lamp.UNKNOWN, palette))
            addView(
                column,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(text("\u203A", 20f, palette.muted))
        }
    }

    private fun meshServerRowView(server: MeshServerRow): View {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(text(server.label, 15f, palette.onSurface, Typeface.BOLD))
        column.addView(text(server.fingerprint, 11f, palette.muted))
        column.addView(text(getString(MeshModel.stateRes(server)), 11f, stateColour(server.state)))
        if (server.services.isNotEmpty()) {
            column.addView(
                text(
                    getString(
                        R.string.mesh_server_services,
                        server.services.joinToString(", ") { it.id }
                    ),
                    11f,
                    palette.muted
                )
            )
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener { showMeshServerDialog(server) }
            addView(lampView(MeshModel.lampOf(server), palette))
            addView(
                column,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(text("\u203A", 20f, palette.muted))
        }
    }

    private fun showMeshCandidateDialog(candidate: MeshNearbyRow) {
        if (!candidate.canPair()) {
            toast(getString(R.string.mesh_candidate_no_address))
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.mesh_pair_title)
            .setMessage(
                getString(R.string.mesh_pair_body) + "\n\n" + candidate.address
            )
            .setPositiveButton(R.string.fleet_pair_join) { _, _ ->
                showMeshScopeDialog(candidate.address)
            }
            .setNegativeButton(R.string.fleet_cancel, null)
            .show()
    }

    /**
     * The scopes a mesh pairing asks the other server for (D104).
     *
     * The Devices flow has always asked for `status.read` and `config.read`
     * only. The server network needs `services.read` to see what the other
     * phone runs and `services.call` to use one of those services, so this
     * dialog adds exactly those two — unticked, the user is back to the plain
     * Devices pairing. Both operators see the same list before anything is
     * stored, and a service still has to be shared afterwards (D101).
     */
    private fun showMeshScopeDialog(address: String) {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        column.addView(text(getString(R.string.mesh_pair_scopes_note), 12f, palette.muted))
        val listBox = CheckBox(this).apply {
            setText(R.string.mesh_pair_scope_list)
            isChecked = true
        }
        val callBox = CheckBox(this).apply {
            setText(R.string.mesh_pair_scope_call)
            isChecked = true
        }
        column.addView(listBox)
        column.addView(callBox)
        AlertDialog.Builder(this)
            .setTitle(R.string.mesh_pair_scope_title)
            .setView(column)
            .setPositiveButton(R.string.mesh_pair_scope_continue) { _, _ ->
                showJoinDialog(
                    address,
                    MeshModel.pairScopes(listBox.isChecked, callBox.isChecked)
                )
            }
            .setNegativeButton(R.string.fleet_cancel, null)
            .show()
    }

    private fun showMeshServerDialog(server: MeshServerRow) {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        if (server.services.isEmpty()) {
            column.addView(text(getString(R.string.mesh_server_no_services), 12f, palette.muted))
        } else {
            column.addView(
                text(
                    getString(
                        R.string.mesh_server_services,
                        server.services.joinToString(", ") { it.id }
                    ),
                    12f,
                    palette.muted
                )
            )
        }
        column.addView(gap(8))
        val local = meshScreen?.localServices.orEmpty()
        // What this phone already opens to that server, in words: an empty
        // allow-list is the compatibility default, so "nothing ticked" and
        // "everything allowed" must not look the same in the dialog.
        val shares = if (server.sharedServices.isEmpty()) {
            getString(R.string.mesh_server_share_all)
        } else {
            MeshModel.sharesText(server)
        }
        column.addView(
            text(
                getString(R.string.mesh_server_shares, shares),
                11f,
                palette.muted
            )
        )
        val boxes = LinkedHashMap<String, CheckBox>()
        val allChecked = server.sharedServices.isEmpty()
        for (id in local) {
            val box = CheckBox(this).apply {
                text = id
                isChecked = allChecked || server.sharedServices.contains(id)
            }
            boxes[id] = box
            column.addView(box)
        }
        if (local.isNotEmpty()) {
            column.addView(gap(4))
            column.addView(text(getString(R.string.mesh_shares_note), 11f, palette.muted))
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.mesh_shares_title, server.label))
            .setView(column)
            .setPositiveButton(R.string.mesh_shares_save, null)
            .setNeutralButton(R.string.mesh_call_echo, null)
            .setNegativeButton(R.string.mesh_remove, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val chosen = boxes.filterValues { it.isChecked }.keys.toList()
                // Every service ticked is the same as the compatibility
                // default: an empty list (D101).
                val services = if (chosen.size == local.size) emptyList() else chosen
                saveMeshShares(server, services)
                dialog.dismiss()
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                callMeshEcho(server)
            }
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                dialog.dismiss()
                confirmRemoveMeshServer(server)
            }
        }
        dialog.show()
    }

    private fun saveMeshShares(server: MeshServerRow, services: List<String>) {
        Thread {
            val result = runCatching {
                fleetDoc {
                    it.meshSetSharesJson(
                        Json.encode(mapOf("nodeId" to server.nodeId, "services" to services))
                    )
                }
            }
            handler.post {
                val document = result.getOrNull()
                if (document == null) {
                    toast(meshFailure(result.exceptionOrNull()))
                    return@post
                }
                toast(getString(R.string.mesh_shares_saved))
                refreshMesh()
            }
        }.start()
    }

    private fun callMeshEcho(server: MeshServerRow) {
        if (::meshDetail.isInitialized) meshDetail.text = getString(R.string.mesh_call_running)
        Thread {
            val result = runCatching {
                fleetDoc {
                    it.meshCallJson(
                        Json.encode(
                            mapOf(
                                "server" to server.nodeId,
                                "service" to "agent",
                                "op" to "ping"
                            )
                        )
                    )
                }
            }
            handler.post {
                if (::meshDetail.isInitialized) meshDetail.text = ""
                val document = result.getOrNull()
                if (document == null) {
                    toast(
                        getString(
                            R.string.mesh_call_failed,
                            meshFailure(result.exceptionOrNull())
                        )
                    )
                    return@post
                }
                val status = (document["status"] as? Number)?.toInt() ?: 0
                if (document["ok"] == true) {
                    toast(getString(R.string.mesh_call_ok, status))
                } else {
                    val error = document["error"] as? Map<*, *>
                    val code = error?.get("code") as? String ?: "MESH_REFUSED"
                    toast(getString(R.string.mesh_call_failed, code))
                }
            }
        }.start()
    }

    private fun confirmRemoveMeshServer(server: MeshServerRow) {
        AlertDialog.Builder(this)
            .setTitle(R.string.mesh_remove_title)
            .setMessage(getString(R.string.mesh_remove_body) + "\n\n" + server.fingerprint)
            .setPositiveButton(R.string.mesh_remove) { _, _ ->
                Thread {
                    val result = runCatching {
                        val api = client.server
                            ?: throw IllegalStateException(
                                getString(R.string.toast_not_bound, getString(R.string.ui_mesh))
                            )
                        api.peerRemove(server.nodeId)
                    }
                    handler.post {
                        if (result.isSuccess) {
                            toast(getString(R.string.mesh_removed))
                            refreshMesh()
                        } else {
                            toast(meshFailure(result.exceptionOrNull()))
                        }
                    }
                }.start()
            }
            .setNegativeButton(R.string.fleet_cancel, null)
            .show()
    }

    private fun buildNostrSection(body: LinearLayout) {
        superNpubRow = actionRowState(getString(R.string.access_npub), palette) { showNpubDialog() }
        body.addView(superNpubRow.first)
        body.addView(divider(palette))
        superRelaysRow = actionRowState(getString(R.string.access_relays), palette) { showRelaysDialog() }
        body.addView(superRelaysRow.first)
        body.addView(divider(palette))
        superBridgeRow = actionRowState(getString(R.string.access_bridge), palette) { showBridgeDialog() }
        body.addView(superBridgeRow.first)
        body.addView(divider(palette))
        superLightningRow = actionRowState(getString(R.string.access_lightning), palette) {
            showLightningDialog()
        }
        body.addView(superLightningRow.first)
        body.addView(divider(palette))
        superExternalNodeRow = actionRowState(getString(R.string.access_external_node), palette) {
            showExternalNodeDialog()
        }
        body.addView(superExternalNodeRow.first)
        body.addView(divider(palette))
        lightningHealthRow = actionRowState(getString(R.string.lightning_health), palette) {
            probeLightning()
        }
        body.addView(lightningHealthRow.first)
    }

    private fun buildProjectsSection(body: LinearLayout) {
        body.addView(text(getString(R.string.projects_hint), 12f, palette.muted))
        body.addView(gap(8))
        projectsList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(projectsList)
    }

    /**
     * Telegram alerts (D65-D67).
     *
     * The token is write-only from the screen's point of view: the row says
     * "set" or "not set" and the dialog starts empty, because the sealed value
     * is never handed back to the UI.
     */
    private fun buildAlertsSection(body: LinearLayout) {
        body.addView(text(getString(R.string.alerts_hint), 12f, palette.muted))
        body.addView(gap(8))
        alertsEnableRow = actionRowState(getString(R.string.alerts_enable), palette) {
            toggleAlerts()
        }
        body.addView(alertsEnableRow.first)
        body.addView(divider(palette))
        alertsChatRow = actionRowState(getString(R.string.alerts_chat_id), palette) {
            showChatIdDialog()
        }
        body.addView(alertsChatRow.first)
        body.addView(divider(palette))
        alertsTokenRow = actionRowState(getString(R.string.alerts_token), palette) {
            showTokenDialog()
        }
        body.addView(alertsTokenRow.first)
        body.addView(divider(palette))
        alertsTestRow = actionRowState(getString(R.string.alerts_test), palette) {
            sendTestAlert()
        }
        body.addView(alertsTestRow.first)
        body.addView(divider(palette))
        // The last delivery is the only line with a lamp: it is the only one
        // that can be measured (D67). Configuration alone stays grey.
        val state = servingRow(
            getString(R.string.alerts_last_delivery),
            getString(R.string.alerts_state_ready),
            Lamp.UNKNOWN,
            palette
        )
        alertsStateRow = state.first to state.third
        alertsLamp = state.second
        body.addView(state.first)
        body.addView(gap(6))
        alertsDetail = text("", 11f, palette.muted)
        body.addView(alertsDetail)
    }

    // ------------------------------------------------------- Telegram alerts

    private fun toggleAlerts() {
        val enabled = !alertsEnabled
        if (enabled && (!alertsTokenSet || alertsChatId.isBlank())) {
            toast(getString(R.string.toast_alerts_not_configured))
            return
        }
        saveAlerts(mapOf("enabled" to enabled, "chatId" to alertsChatId))
    }

    private fun showChatIdDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_SIGNED
            hint = getString(R.string.dialog_chat_hint)
            setSingleLine()
            setText(alertsChatId)
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_chat_title)
            .setMessage(R.string.dialog_chat_body)
            .setView(input)
            .setPositiveButton(R.string.dialog_save) { _, _ ->
                val raw = input.text.toString().trim()
                // The engine's own pattern: validation cannot drift between
                // the screen and the store.
                if (raw.isNotEmpty() && !NotifySettingsRules.CHAT_ID_PATTERN.matches(raw)) {
                    toast(getString(R.string.toast_chat_invalid))
                    return@setPositiveButton
                }
                saveAlerts(mapOf("enabled" to alertsEnabled, "chatId" to raw))
            }
            .setNeutralButton(R.string.dialog_clear) { _, _ ->
                saveAlerts(mapOf("enabled" to false, "chatId" to ""))
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    /**
     * The token is never shown: the field starts empty and an empty Save keeps
     * the stored one, so the operator can edit the chat id without retyping a
     * secret the engine will not hand back.
     */
    private fun showTokenDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = getString(R.string.dialog_token_hint)
            setSingleLine()
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_token_title)
            .setMessage(R.string.dialog_token_body)
            .setView(input)
            .setPositiveButton(R.string.dialog_save) { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.isEmpty()) {
                    saveAlerts(mapOf("enabled" to alertsEnabled, "chatId" to alertsChatId))
                    return@setPositiveButton
                }
                if (!NotifySettingsRules.TOKEN_PATTERN.matches(raw)) {
                    toast(getString(R.string.toast_token_invalid))
                    return@setPositiveButton
                }
                saveAlerts(
                    mapOf("enabled" to alertsEnabled, "chatId" to alertsChatId, "token" to raw)
                )
            }
            .setNeutralButton(R.string.dialog_clear) { _, _ ->
                saveAlerts(
                    mapOf(
                        "enabled" to false,
                        "chatId" to alertsChatId,
                        "clearToken" to true
                    )
                )
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun saveAlerts(body: Map<String, Any?>) {
        val server = client.server
        if (server == null) {
            toast(getString(R.string.toast_not_bound, getString(R.string.ui_alerts)))
            return
        }
        val result = runCatching { server.notifySaveSettings(Json.encode(body)) }
        val failure = result.exceptionOrNull()
        if (failure != null) {
            val message = (failure as? IllegalStateException)?.message ?: failure.javaClass.simpleName
            toast(getString(R.string.toast_alerts_save_failed, message))
            return
        }
        toast(getString(R.string.toast_alerts_saved))
        refreshNow()
    }

    /** Blocking send: never on the main thread, and the answer is reported. */
    private fun sendTestAlert() {
        val server = client.server
        if (server == null) {
            toast(getString(R.string.toast_not_bound, getString(R.string.alerts_test)))
            return
        }
        Thread({
            val raw = runCatching { server.notifyTestJson() }.getOrNull()
            val parsed = raw?.let { JsonParser.parseObjectOrNull(it) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (parsed?.get("ok") == true) {
                    toast(getString(R.string.toast_alerts_delivered))
                } else {
                    val code = parsed?.get("code") as? String
                        ?: getString(R.string.alerts_state_failed)
                    toast(getString(R.string.toast_alerts_failed, code))
                }
                refreshNow()
            }
        }, "grom-alert-test").start()
    }

    private fun buildAccessSection(body: LinearLayout) {
        superDetail = text("", 13f, palette.muted)
        superDetail.maxLines = 4
        superDetail.ellipsize = TextUtils.TruncateAt.END
        body.addView(superDetail)
        body.addView(gap(12))

        // "How a client connects": the one thing an app needs, in one place
        // (D142). Every value below comes from a measured status; the card shows
        // nothing when the chain is not up, and never a secret.
        body.addView(
            text(
                getString(R.string.access_connect_label).uppercase(java.util.Locale.ROOT),
                10f,
                palette.muted,
                Typeface.BOLD,
                letterSpacing = 0.16f
            )
        )
        body.addView(gap(6))
        connectAddress = text("", 15f, palette.onSurface, Typeface.BOLD)
        connectAddress.setTextIsSelectable(true)
        connectAddress.maxLines = 3
        connectAddress.ellipsize = TextUtils.TruncateAt.END
        body.addView(connectAddress)
        body.addView(gap(4))
        connectAuth = text("", 12f, palette.muted)
        connectAuth.setTextIsSelectable(true)
        connectAuth.maxLines = 2
        body.addView(connectAuth)
        connectScopes = text("", 11f, palette.muted)
        connectScopes.maxLines = 3
        connectScopes.ellipsize = TextUtils.TruncateAt.END
        body.addView(connectScopes)
        body.addView(gap(4))
        connectCurl = text("", 11f, palette.muted)
        connectCurl.setTextIsSelectable(true)
        connectCurl.maxLines = 2
        connectCurl.ellipsize = TextUtils.TruncateAt.END
        body.addView(connectCurl)
        body.addView(gap(4))
        body.addView(text(getString(R.string.access_connect_hint), 11f, palette.muted))
        body.addView(gap(2))
        // D148: the three roads to this server, each with its own measured
        // answer and its own Copy. A row that has no usable address says why
        // instead of offering a URL that would not answer.
        connectLocalRow = actionRowState(getString(R.string.access_local_url), palette) {
            copyEndpoint(EndpointKind.LOCAL)
        }
        body.addView(connectLocalRow.first)
        body.addView(divider(palette))
        connectLanRow = actionRowState(getString(R.string.access_lan_url), palette) {
            copyEndpoint(EndpointKind.LAN)
        }
        body.addView(connectLanRow.first)
        body.addView(divider(palette))
        connectRemoteRow = actionRowState(getString(R.string.access_remote_url), palette) {
            copyEndpoint(EndpointKind.REMOTE)
        }
        body.addView(connectRemoteRow.first)
        body.addView(divider(palette))
        // D150: the address an operator published for a tunnel Grom does not
        // run. It is printed as operator-provided and never as measured; the
        // row below sets, changes or clears it.
        connectPublishedRow = actionRowState(getString(R.string.access_published_url), palette) {
            copyEndpoint(EndpointKind.PUBLISHED)
        }
        body.addView(connectPublishedRow.first)
        body.addView(divider(palette))
        connectSetPublishedRow = actionRowState(getString(R.string.access_set_published), palette) {
            showPublishedUrlDialog()
        }
        body.addView(connectSetPublishedRow.first)
        body.addView(divider(palette))
        connectCopyRow = actionRowState(getString(R.string.access_copy_url), palette) {
            copyConnectUrl()
        }
        body.addView(connectCopyRow.first)
        body.addView(divider(palette))
        connectProbeRow = actionRowState(getString(R.string.access_check_reach), palette) {
            probeReachability()
        }
        body.addView(connectProbeRow.first)
        body.addView(divider(palette))
        body.addView(gap(6))

        superEnableRow = actionRowState(getString(R.string.access_enable), palette) { toggleSuperEnabled() }
        body.addView(superEnableRow.first)
        body.addView(divider(palette))
        superBindRow = actionRowState(getString(R.string.access_bind), palette) { cycleBindMode() }
        body.addView(superBindRow.first)
        body.addView(divider(palette))
        superAuthRow = actionRowState(getString(R.string.access_auth), palette) { cycleAuthMode() }
        body.addView(superAuthRow.first)
        body.addView(divider(palette))
        superPasswordRow = actionRowState(getString(R.string.access_password), palette) { showPasswordDialog() }
        body.addView(superPasswordRow.first)
        body.addView(divider(palette))
        superKeysRow = actionRowState(getString(R.string.access_keys), palette) { showKeysDialog() }
        body.addView(superKeysRow.first)
        body.addView(divider(palette))
        // A bearer key is what an app that can only send one header uses (D138).
        superBearerRow = actionRowState(getString(R.string.access_bearer_keys), palette) {
            showBearerKeysDialog()
        }
        body.addView(superBearerRow.first)
        body.addView(divider(palette))
        superCopyConfigRow = actionRowState(getString(R.string.access_copy_config), palette) {
            copyConfigToClipboard()
        }
        body.addView(superCopyConfigRow.first)
    }

    private fun buildUpdateSection(body: LinearLayout) {
        updateTitle = text(
            getString(R.string.update_updates),
            20f,
            palette.onSurface,
            Typeface.BOLD
        )
        body.addView(updateTitle)
        body.addView(gap(4))
        updateDetail = text(getString(R.string.update_installed, BuildConfig.VERSION_NAME), 13f, palette.muted)
        updateDetail.maxLines = 4
        updateDetail.ellipsize = TextUtils.TruncateAt.END
        body.addView(updateDetail)
        body.addView(gap(14))
        updateAction = pill(
            value = getString(R.string.update_check_now),
            textColor = palette.onSurface,
            fill = palette.background,
            rippleColor = palette.ripple,
            stroke = palette.border,
            onClick = {
                val current = updateState
                if (current is UpdateState.Available) {
                    openUrl(current.release.apkUrl ?: current.release.htmlUrl)
                } else {
                    checkForUpdates()
                }
            }
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        body.addView(updateAction)
    }

    private fun buildInviteSection(body: LinearLayout) {
        body.addView(
            text(getString(R.string.invite_detail), 13f, palette.muted).apply {
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        body.addView(gap(12))

        val codePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = shape(palette.background, 14, palette.border)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        codePanel.addView(
            text(
                getString(R.string.invite_your_code).uppercase(java.util.Locale.ROOT),
                10f,
                palette.muted,
                Typeface.BOLD,
                letterSpacing = 0.16f
            )
        )
        codePanel.addView(gap(4))
        inviteCodeView = text(
            getString(R.string.ui_dash),
            26f,
            palette.onSurface,
            Typeface.BOLD,
            letterSpacing = 0.28f
        )
        codePanel.addView(inviteCodeView)
        codePanel.addView(gap(2))
        inviteSharesView = text("", 11f, palette.muted)
        codePanel.addView(inviteSharesView)
        body.addView(codePanel)
        body.addView(gap(12))

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val copy = pill(
            value = getString(R.string.invite_copy_link),
            textColor = palette.onAccent,
            fill = palette.accent,
            rippleColor = palette.ripple
        ) { copyInviteLink() }
        val share = pill(
            value = getString(R.string.invite_share),
            textColor = palette.onSurface,
            fill = palette.background,
            rippleColor = palette.ripple,
            stroke = palette.border
        ) { shareInvite() }
        actions.addView(
            copy,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { setMargins(0, 0, dp(5), 0) }
        )
        actions.addView(
            share,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { setMargins(dp(5), 0, 0, 0) }
        )
        body.addView(actions)
        body.addView(gap(12))
        body.addView(
            text(
                getString(R.string.invite_rewards).uppercase(java.util.Locale.ROOT),
                11f,
                palette.muted,
                Typeface.BOLD,
                letterSpacing = 0.14f
            ).apply {
                background = shape(palette.background, 999, palette.border)
                setPadding(dp(12), dp(7), dp(12), dp(7))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
        )
        body.addView(gap(6))
        body.addView(text(getString(R.string.invite_rewards_detail), 12f, palette.muted))
        body.addView(gap(6))
        body.addView(divider(palette))
        inviteRedeemRow = actionRowState(getString(R.string.invite_redeem), palette) {
            showRedeemDialog()
        }
        body.addView(inviteRedeemRow.first)
    }

    // ------------------------------------------------------------ super config

    private fun renderSuper() {
        val superStatus = status?.get("super") as? Map<*, *>
        val error = superStatus?.get("error") as? String
        val running = superStatus?.get("running") == true
        val address = superStatus?.get("address") as? String ?: getString(R.string.ui_dash)

        superDetail.text = when {
            error != null -> error
            !superConfig.enabled -> getString(R.string.access_off)
            running -> getString(R.string.access_listening, address)
            else -> getString(R.string.access_off)
        }
        superDetail.setTextColor(if (error != null) palette.negative else palette.muted)

        renderConnectCard(superStatus)

        superEnableRow.second.text =
            if (superConfig.enabled) getString(R.string.super_on) else getString(R.string.super_off)
        superBindRow.second.text = when (superConfig.bind) {
            BindMode.LOOPBACK -> getString(R.string.access_bind_loopback)
            BindMode.LAN -> getString(R.string.access_bind_lan)
            BindMode.PUBLIC -> getString(R.string.access_bind_public)
        }
        superAuthRow.second.text = when (superConfig.auth) {
            AuthMode.PASSWORD -> getString(R.string.access_auth_password)
            AuthMode.KEY -> getString(R.string.access_auth_key)
            AuthMode.BOTH -> getString(R.string.access_auth_both)
        }
        superPasswordRow.second.text = if (superConfig.passwordHash != null) {
            getString(R.string.access_password_set)
        } else {
            getString(R.string.access_password_unset)
        }
        superKeysRow.second.text = if (superConfig.keys.isEmpty()) {
            getString(R.string.access_keys_none)
        } else {
            superConfig.keys.size.toString()
        }
        superBearerRow.second.text = if (superConfig.bearerKeys.isEmpty()) {
            getString(R.string.access_bearer_none)
        } else {
            superConfig.bearerKeys.size.toString()
        }
        superLightningRow.second.text = if (superConfig.lightning.kind == LightningKind.NONE) {
            getString(R.string.access_lightning_none)
        } else {
            superConfig.lightning.kind.wireName
        }
        superNpubRow.second.text = superConfig.npub
            ?.let { Nip19.normalizeNpub(it) ?: it }
            ?.let { "${it.take(9)}\u2026${it.takeLast(5)}" }
            ?: getString(R.string.access_npub_none)
        superRelaysRow.second.text = if (superConfig.relays.isEmpty()) {
            getString(R.string.access_relays_none)
        } else {
            resources.getQuantityString(
                R.plurals.access_relays_count,
                superConfig.relays.size,
                superConfig.relays.size
            )
        }
        superBridgeRow.second.text = superConfig.remoteBridge
            ?.label
            ?.takeIf { it.isNotBlank() }
            ?: getString(R.string.access_bridge_none)
        superExternalNodeRow.second.text = superConfig.lightning.externalNode
            .takeUnless { it.isEmpty() }
            ?.let { node ->
                val kind = node.kind.wireName.uppercase()
                if (node.label.isBlank()) kind else "$kind \u00b7 ${node.label}"
            }
            ?: getString(R.string.access_external_node_none)
        superCopyConfigRow.second.text = ""

        val health = superStatus?.get("lightningHealth") as? Map<*, *>
        val reachable = health?.get("reachable") as? Boolean
        lightningHealthRow.second.text = when (reachable) {
            true -> getString(R.string.lightning_reachable)
            false -> getString(R.string.lightning_unreachable)
            null -> getString(R.string.lightning_not_probed)
        }
    }

    /**
     * Paints the "how a client connects" card from the same measured documents
     * the rest of the screen uses (D142).
     *
     * The model decides whether an address exists; this only chooses the words
     * for the state and never composes a URL of its own. A key's scopes are read
     * from the stored records — including their `enabled` flag — so the card
     * cannot advertise a grant a revoked key no longer holds.
     */
    private fun renderConnectCard(superStatus: Map<*, *>?) {
        if (!::connectAddress.isInitialized) return
        val card = connectCard(superStatus)
        connectAddress.text = when (card.state) {
            ConnectState.ERROR -> getString(
                R.string.access_connect_error,
                (superStatus?.get("error") as? String) ?: getString(R.string.ui_dash)
            )
            ConnectState.OFF -> getString(R.string.access_connect_off)
            ConnectState.STALE -> getString(R.string.access_connect_stale)
            ConnectState.TUNNEL -> getString(
                R.string.access_connect_tunnel,
                card.url ?: getString(R.string.ui_dash)
            )
            ConnectState.LOOPBACK -> getString(
                R.string.access_connect_local,
                card.url ?: getString(R.string.ui_dash)
            )
            ConnectState.LAN -> getString(
                R.string.access_connect_lan,
                card.url ?: getString(R.string.ui_dash)
            )
            ConnectState.PUBLIC -> getString(R.string.access_connect_all, card.port)
            ConnectState.PUBLISHED -> getString(
                R.string.access_connect_published,
                card.url ?: getString(R.string.ui_dash)
            )
        }
        connectAddress.setTextColor(
            if (card.state == ConnectState.ERROR) palette.negative else palette.onSurface
        )

        connectAuth.text = getString(R.string.access_connect_auth, ConnectModel.BEARER_HEADER)
        connectScopes.text = when {
            card.keyCount == 0 -> getString(R.string.access_connect_no_key)
            card.scopesUnreadable -> getString(R.string.access_connect_scopes_none)
            card.scopesVary -> getString(R.string.access_connect_scopes_vary)
            card.scopes.isEmpty() -> getString(R.string.access_connect_scopes_empty)
            else -> getString(R.string.access_connect_scopes, card.scopes.joinToString(", "))
        }
        connectCurl.text = card.curl.orEmpty()
        connectCurl.visibility = if (card.curl == null) View.GONE else View.VISIBLE

        renderEndpointRow(
            connectLocalRow,
            card.endpoint(EndpointKind.LOCAL),
            getString(R.string.access_url_none_local)
        )
        renderEndpointRow(
            connectLanRow,
            card.endpoint(EndpointKind.LAN),
            getString(R.string.access_url_none_lan)
        )
        renderEndpointRow(
            connectRemoteRow,
            card.endpoint(EndpointKind.REMOTE),
            getString(R.string.access_url_none_remote)
        )
        renderEndpointRow(
            connectPublishedRow,
            card.endpoint(EndpointKind.PUBLISHED),
            getString(R.string.access_url_none_published)
        )
        connectSetPublishedRow.second.text = card.publishedUrl
            ?: getString(R.string.access_published_none)
        connectSetPublishedRow.second.setTextColor(
            if (card.publishedUrl == null) palette.muted else palette.onSurface
        )
        connectCopyRow.first.isEnabled = card.copyable
        connectCopyRow.first.alpha = if (card.copyable) 1f else 0.5f
        connectCopyRow.second.text = card.url ?: getString(R.string.ui_dash)
        connectCopyRow.second.setTextColor(
            if (card.copyable) palette.onSurface else palette.muted
        )
        val canProbe = card.endpoints.any { it.kind != EndpointKind.PUBLISHED }
        connectProbeRow.first.isEnabled = canProbe
        connectProbeRow.first.alpha = if (canProbe) 1f else 0.5f
        // "Measured" is claimed only when an answer exists for a road on screen;
        // a probe that ran but measured nothing (no usable road) is not a
        // measurement, and saying so would be the green lamp D148 removes.
        connectProbeRow.second.text = if (card.hasMeasuredAnswer) {
            getString(R.string.access_probe_done)
        } else {
            getString(R.string.access_probe_never)
        }
    }

    /**
     * One road to the server: the URL and what was measured about it (D148).
     *
     * A row with no usable address is disabled and says why; a row with one is
     * tappable and copies that URL and nothing else.
     */
    private fun renderEndpointRow(
        row: Pair<LinearLayout, TextView>,
        endpoint: Endpoint?,
        missing: String
    ) {
        val view = row.first
        val value = row.second
        if (endpoint == null) {
            value.text = missing
            value.setTextColor(palette.muted)
            view.isEnabled = false
            view.alpha = 0.5f
            return
        }
        // D150: the published address is the one road that is never measured.
        // Saying "not checked" would imply a probe could answer; the row says
        // where the value came from instead.
        if (endpoint.kind == EndpointKind.PUBLISHED) {
            value.text = getString(R.string.access_published_row, endpoint.url)
            value.setTextColor(palette.onSurface)
            view.isEnabled = true
            view.alpha = 1f
            return
        }
        val answer = when (endpoint.reachable) {
            true -> getString(R.string.access_probe_answers, endpoint.latencyMs ?: 0L)
            false -> getString(R.string.access_probe_failed)
            null -> getString(R.string.access_probe_unmeasured)
        }
        value.text = getString(R.string.access_endpoint_row, endpoint.url, answer)
        value.setTextColor(if (endpoint.reachable == false) palette.negative else palette.onSurface)
        view.isEnabled = true
        view.alpha = 1f
    }

    /**
     * Copies one road's URL and nothing else (D148). The URL comes from the same
     * card the screen drew, so the value copied is by construction the one shown.
     */
    private fun copyEndpoint(kind: EndpointKind) {
        val card = connectCard(status?.get("super") as? Map<*, *>)
        val url = card.endpoint(kind)?.url
        if (url == null) {
            toast(getString(R.string.toast_url_unavailable))
            return
        }
        copyText(url, R.string.toast_url_copied)
    }

    /**
     * Asks the engine to prove the data plane answers, off the UI thread (D148).
     *
     * The probe dials a socket and can take up to a timeout per address, so the
     * Binder call runs on a worker and the screen refreshes when it returns. The
     * answer is stored by the engine and read back from the status document, so
     * nothing about it lives only in this screen.
     */
    private fun probeReachability() {
        if (probing || !connected) return
        probing = true
        connectProbeRow.second.text = getString(R.string.lightning_probing)
        Thread {
            runCatching { client.call("{}") { it.superProbeJson() } }
            runOnUiThread {
                probing = false
                if (connected) refreshNow() else render()
            }
        }.start()
    }

    /**
     * The card's one construction point. Both the painter and the Copy action
     * go through it, so the address that is copied is by construction the
     * address that was shown.
     */
    private fun connectCard(superStatus: Map<*, *>?) = ConnectModel.build(
        superBlock = superStatus,
        publicUrl = sshPublicUrl,
        appKeyScopes = superConfig.bearerKeys
            .filter { it.enabled }
            .map { key -> key.decodedScopes()?.map { it.wireName } }
    )

    /**
     * Copies the URL and nothing else. The card is on screen on every refresh,
     * and a secret shown once at creation must never be reproduced here.
     */
    private fun copyConnectUrl() {
        val url = connectCard(status?.get("super") as? Map<*, *>).url
        if (url == null) {
            toast(getString(R.string.toast_url_unavailable))
            return
        }
        copyText(url, R.string.toast_url_copied)
    }

    private fun toggleSuperEnabled() {
        if (!superConfig.enabled) {
            if (!superConfig.hasCredential()) {
                toast(getString(R.string.access_credentials_required))
                showPasswordDialog()
                return
            }
            persistSuperConfig(superConfig.copy(enabled = true))
        } else {
            persistSuperConfig(superConfig.copy(enabled = false))
        }
    }

    private fun cycleBindMode() {
        val next = when (superConfig.bind) {
            BindMode.LOOPBACK -> BindMode.LAN
            BindMode.LAN -> BindMode.PUBLIC
            BindMode.PUBLIC -> BindMode.LOOPBACK
        }
        if (next != BindMode.LOOPBACK && !superConfig.hasCredential()) {
            toast(getString(R.string.access_credentials_required))
            return
        }
        if (next == BindMode.PUBLIC) toast(getString(R.string.access_public_warning))
        persistSuperConfig(
            superConfig.copy(bind = next, acknowledgePublicBind = next == BindMode.PUBLIC)
        )
    }

    private fun cycleAuthMode() {
        val next = when (superConfig.auth) {
            AuthMode.PASSWORD -> AuthMode.KEY
            AuthMode.KEY -> AuthMode.BOTH
            AuthMode.BOTH -> AuthMode.PASSWORD
        }
        if (next == AuthMode.PASSWORD && superConfig.passwordHash == null) {
            toast(getString(R.string.access_credentials_required))
            return
        }
        if (next == AuthMode.KEY && superConfig.keys.isEmpty()) {
            toast(getString(R.string.access_credentials_required))
            return
        }
        persistSuperConfig(superConfig.copy(auth = next))
    }

    /**
     * Saves and applies a data-plane configuration.
     *
     * Returns true when the file was written. That is deliberately separate
     * from whether the running server accepted it: a reload failure still
     * leaves the new configuration on disk for the next start, so a credential
     * that was just created is real even then — but a failed *save* is not, and
     * the caller must not show a secret that was never stored.
     */
    private fun persistSuperConfig(updated: SuperServerConfig): Boolean {
        val previous = superConfig
        superConfig = updated
        try {
            superStore.save(updated)
        } catch (_: Exception) {
            superConfig = previous
            toast(getString(R.string.access_reload_failed))
            renderSuper()
            return false
        }
        val reloaded = try {
            client.call(false) {
                it.reloadSuperServer()
                true
            }
        } catch (failure: IllegalStateException) {
            toast(failure.message ?: getString(R.string.access_reload_failed))
            false
        }
        toast(getString(if (reloaded) R.string.access_saved else R.string.access_reload_failed))
        handler.postDelayed({ refreshNow() }, 300)
        renderSuper()
        return true
    }

    private fun showPasswordDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = getString(R.string.dialog_password_hint)
            setSingleLine()
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_password_title)
            .setView(input)
            .setPositiveButton(R.string.dialog_save) { _, _ ->
                val value = input.text.toString()
                if (value.length < PasswordHash.MIN_LENGTH) {
                    toast(getString(R.string.dialog_password_too_short))
                    return@setPositiveButton
                }
                persistSuperConfig(superConfig.copy(passwordHash = PasswordHash.create(value).value))
            }
            .setNeutralButton(R.string.dialog_clear) { _, _ ->
                persistSuperConfig(superConfig.copy(passwordHash = null))
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    /**
     * Sets, changes or clears the public address the operator published (D150).
     *
     * The value is checked by the engine's own rule before it is written, so a
     * refused address never reaches the file and the dialog stays open with what
     * was typed. Saving goes through the ordinary configuration path, so the new
     * value is applied **in place**: editing this address never rebinds the
     * listener and never drops a session.
     */
    private fun showPublishedUrlDialog() {
        val input = EditText(this).apply {
            setText(superConfig.operatorUrl.orEmpty())
            hint = getString(R.string.dialog_published_example)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.dialog_published_title)
            .setMessage(R.string.dialog_published_explain)
            .setView(input)
            .setPositiveButton(R.string.dialog_save, null)
            .setNeutralButton(R.string.dialog_clear) { _, _ ->
                persistSuperConfig(superConfig.copy(operatorUrl = null))
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val text = input.text.toString()
                OperatorPublicUrl.problem(text)?.let { problem ->
                    toast(getString(R.string.dialog_published_invalid, problem))
                    return@setOnClickListener
                }
                persistSuperConfig(
                    superConfig.copy(operatorUrl = OperatorPublicUrl.normalize(text))
                )
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun showKeysDialog() {
        val summary = if (superConfig.keys.isEmpty()) {
            getString(R.string.dialog_key_none)
        } else {
            superConfig.keys.joinToString("\n") { "${it.keyId}  ${it.label}" }
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_key_title)
            .setMessage(summary)
            .setPositiveButton(R.string.dialog_key_generate) { _, _ -> generateApiKey() }
            .setNeutralButton(R.string.dialog_key_remove) { _, _ ->
                persistSuperConfig(superConfig.copy(keys = emptyList()))
            }
            .setNegativeButton(R.string.dialog_close, null)
            .show()
    }

    /**
     * App API keys (D138, D143).
     *
     * A static bearer key exists for the client that can do nothing but send
     * `Authorization: Bearer …`: no login exchange, no request signing. The
     * secret is generated here, shown once, and only its digest is saved.
     *
     * The list names every key by the label the operator gave it and by the
     * grants it actually stores, so two keys are never "the key": revoking one
     * is a named action that leaves the others working. Everything shown here
     * comes from the stored records — no secret is ever read back, because none
     * is kept.
     */
    private fun showBearerKeysDialog() {
        val rows = BearerKeyModel.rows(superConfig.bearerKeys)
        val summary = if (rows.isEmpty()) {
            getString(R.string.dialog_bearer_none)
        } else {
            rows.joinToString("\n\n") { row ->
                buildString {
                    append(row.title)
                    append('\n')
                    append(
                        when {
                            !row.scopesReadable -> getString(R.string.dialog_bearer_scopes_unreadable)
                            row.scopesEmpty -> getString(R.string.dialog_bearer_scopes_empty)
                            else -> getString(R.string.dialog_bearer_scopes_line, row.scopes)
                        }
                    )
                    if (!row.enabled) {
                        append('\n')
                        append(getString(R.string.dialog_bearer_disabled))
                    }
                }
            } + "\n\n" + getString(R.string.dialog_bearer_revoke_hint)
        }
        // A static key is accepted only when the data plane is not in
        // password-only mode. Saying so here is the difference between "the key
        // is wrong" and "this key can never be accepted by this configuration".
        val body = if (superConfig.auth == AuthMode.PASSWORD) {
            summary + "\n\n" + getString(R.string.dialog_bearer_password_only)
        } else {
            summary
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_bearer_title)
            .setMessage(body)
            .setPositiveButton(R.string.dialog_bearer_create) { _, _ -> createBearerKey() }
            .setNeutralButton(R.string.dialog_bearer_revoke) { _, _ -> showBearerRevokePicker() }
            .setNegativeButton(R.string.dialog_close, null)
            .show()
    }

    /**
     * Creates a key from an operator-chosen label and an operator-chosen set of
     * grants (D143).
     *
     * The positive button is overridden so a refused selection keeps the dialog
     * and what was typed in it: dismissing on a toast would throw away the name
     * the operator just entered. The scopes come from [BearerKeyModel], which
     * refuses anything outside [app.grom.server.cluster.PeerScope.PEER_GRANTABLE]
     * — the UI cannot widen a key by mistake.
     */
    private fun createBearerKey() {
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val labelInput = EditText(this).apply {
            hint = getString(R.string.dialog_bearer_label_hint)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT
        }
        body.addView(labelInput)
        body.addView(gap(12))
        body.addView(
            text(getString(R.string.dialog_bearer_scopes_label), 12f, palette.muted, Typeface.BOLD)
        )
        val boxes = ArrayList<Pair<String, CheckBox>>(BearerKeyModel.options().size)
        for (option in BearerKeyModel.options()) {
            val name = option.scope.wireName
            val label = option.labelRes?.let { getString(it) } ?: name
            val check = CheckBox(this).apply {
                text = getString(R.string.dialog_bearer_scope_option, label, name)
                isChecked = true
                setTextColor(palette.onSurface)
            }
            boxes.add(name to check)
            body.addView(check)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.dialog_bearer_create_title)
            .setView(ScrollView(this).apply { addView(body) })
            .setPositiveButton(R.string.dialog_bearer_create, null)
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val scopes = BearerKeyModel.scopes(boxes.filter { it.second.isChecked }.map { it.first })
                if (scopes == null) {
                    toast(getString(R.string.dialog_bearer_scopes_required))
                    return@setOnClickListener
                }
                val label = BearerKeyModel.label(labelInput.text.toString())
                if (label == null) {
                    toast(
                        resources.getQuantityString(
                            R.plurals.dialog_bearer_label_too_long,
                            BearerKeyConfig.MAX_LABEL,
                            BearerKeyConfig.MAX_LABEL
                        )
                    )
                    return@setOnClickListener
                }
                val (record, secret) = BearerKeyConfig.issue(label, scopes)
                // Show the secret only after it was actually written: a dialog
                // with a key that failed to save is a key the operator would
                // copy and never be able to use, with no way to tell why.
                if (!persistSuperConfig(superConfig.copy(bearerKeys = superConfig.bearerKeys + record))) {
                    return@setOnClickListener
                }
                dialog.dismiss()
                showBearerSecret(record, secret)
            }
        }
        dialog.show()
    }

    /** The one place a secret is displayed: once, at creation, and never again. */
    private fun showBearerSecret(record: BearerKeyConfig, secret: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_bearer_secret_title)
            .setMessage(getString(R.string.dialog_bearer_secret_body, secret, record.keyId))
            .setPositiveButton(R.string.dialog_bearer_copy) { _, _ ->
                copyText(secret, R.string.toast_bearer_copied)
            }
            .setNegativeButton(R.string.dialog_close, null)
            .show()
    }

    /**
     * Revokes one key: the picker names each key, and the confirmation names the
     * one about to disappear (D143). "Revoke all" stays available inside the
     * picker for a lost phone, but it is no longer the only way to take a key
     * away.
     */
    private fun showBearerRevokePicker() {
        val rows = BearerKeyModel.rows(superConfig.bearerKeys)
        if (rows.isEmpty()) {
            toast(getString(R.string.dialog_bearer_none))
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_bearer_revoke_title)
            .setItems(rows.map { it.title }.toTypedArray()) { _, index ->
                confirmBearerRevoke(rows[index])
            }
            .setPositiveButton(R.string.dialog_bearer_revoke_all) { _, _ ->
                persistSuperConfig(superConfig.copy(bearerKeys = emptyList()))
                toast(getString(R.string.toast_bearer_revoked_all))
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun confirmBearerRevoke(row: KeyRow) {
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_bearer_revoke_confirm_title)
            .setMessage(getString(R.string.dialog_bearer_revoke_confirm_body, row.title))
            .setPositiveButton(R.string.dialog_bearer_revoke) { _, _ ->
                // Null means the id is gone already: a stale tap must not read
                // as a successful revocation.
                val remaining = BearerKeyModel.revoke(superConfig.bearerKeys, row.keyId)
                if (remaining == null) {
                    toast(getString(R.string.toast_bearer_revoke_missing))
                    return@setPositiveButton
                }
                persistSuperConfig(superConfig.copy(bearerKeys = remaining))
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun generateApiKey() {
        val seed = Ed25519.generatePrivateSeed()
        val publicKey = Ed25519.derivePublicKey(seed)
        val keyId = Ed25519.keyId(publicKey)
        val encoded = Base64.getEncoder().encodeToString(publicKey)
        val key = ApiKeyConfig(keyId = keyId, label = "operator", publicKey = encoded)
        if (!persistSuperConfig(superConfig.copy(keys = superConfig.keys + key))) return
        showSeedDialog(seed, keyId)
    }

    private fun showSeedDialog(seed: ByteArray, keyId: String) {
        val seedText = Base64.getUrlEncoder().withoutPadding().encodeToString(seed)
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_key_seed_title)
            .setMessage(getString(R.string.dialog_key_seed_body, seedText, keyId))
            .setPositiveButton(R.string.dialog_key_copy) { _, _ ->
                copyText(seedText, R.string.toast_key_copied)
            }
            .setNegativeButton(R.string.dialog_close, null)
            .show()
    }

    private fun showLightningDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
        }
        val url = EditText(this).apply {
            hint = getString(R.string.dialog_lightning_url)
            setText(superConfig.lightning.baseUrl)
            setSingleLine()
        }
        val apiKey = EditText(this).apply {
            hint = getString(R.string.dialog_lightning_key)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
        }
        container.addView(url)
        container.addView(apiKey)
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_lightning_title)
            .setMessage(R.string.dialog_lightning_hint)
            .setView(container)
            .setPositiveButton(R.string.dialog_save) { _, _ ->
                val base = url.text.toString().trim()
                if (!base.startsWith("https://")) {
                    toast(getString(R.string.toast_https_required))
                    return@setPositiveButton
                }
                val typed = apiKey.text.toString()
                val sealed = if (typed.isNotBlank()) {
                    secretBox.seal(typed)
                } else {
                    superConfig.lightning.apiKeySealed
                }
                persistSuperConfig(
                    superConfig.copy(
                        lightning = LightningSettings(
                            kind = LightningKind.LNBITS,
                            baseUrl = base,
                            apiKeySealed = sealed
                        )
                    )
                )
            }
            .setNeutralButton(R.string.dialog_clear) { _, _ ->
                persistSuperConfig(superConfig.copy(lightning = LightningSettings()))
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun probeLightning() {
        val server = client.server
        if (server == null) {
            toast(getString(R.string.toast_not_bound, getString(R.string.lightning_probe_now)))
            return
        }
        toast(getString(R.string.lightning_probing))
        Thread({
            val raw = runCatching { server.lightningProbeJson() }.getOrNull()
            val parsed = raw?.let { JsonParser.parseObjectOrNull(it) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (parsed?.get("ok") == true) {
                    toast(getString(R.string.lightning_probe_ok))
                } else {
                    val code = parsed?.get("code") as? String
                        ?: parsed?.get("message") as? String
                        ?: getString(R.string.lightning_not_probed)
                    toast(getString(R.string.lightning_probe_failed, code))
                }
                refreshNow()
            }
        }, "grom-lightning-probe").start()
    }

    private fun showNpubDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = getString(R.string.dialog_npub_hint)
            setSingleLine()
            setText(superConfig.npub ?: "")
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_npub_title)
            .setMessage(R.string.dialog_npub_body)
            .setView(input)
            .setPositiveButton(R.string.dialog_save) { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.isEmpty()) {
                    persistSuperConfig(superConfig.copy(npub = null))
                    return@setPositiveButton
                }
                val normalized = Nip19.normalizeNpub(raw)
                if (normalized == null) {
                    toast(getString(R.string.toast_npub_invalid))
                    return@setPositiveButton
                }
                persistSuperConfig(superConfig.copy(npub = normalized))
            }
            .setNeutralButton(R.string.dialog_clear) { _, _ ->
                persistSuperConfig(superConfig.copy(npub = null))
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun showRelaysDialog() {
        val working = ArrayList(superConfig.relays)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
        }
        val listView = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val input = EditText(this).apply {
            hint = getString(R.string.dialog_relay_hint)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        column.addView(listView)
        column.addView(gap(8))
        column.addView(input)

        fun renderList() {
            listView.removeAllViews()
            if (working.isEmpty()) {
                listView.addView(text(getString(R.string.access_relays_none), 12f, palette.muted))
                return
            }
            for (relay in working.toList()) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4), 0, dp(4))
                }
                row.addView(
                    text(relay, 11f, palette.onSurface).apply {
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.MIDDLE
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                )
                row.addView(
                    text(getString(R.string.dialog_relay_copy), 11f, palette.muted).apply {
                        setPadding(dp(8), dp(6), dp(8), dp(6))
                        setOnClickListener { copyText(relay, R.string.toast_relay_copied) }
                    }
                )
                row.addView(
                    text(getString(R.string.dialog_relay_remove), 11f, palette.negative).apply {
                        setPadding(dp(8), dp(6), dp(8), dp(6))
                        setOnClickListener {
                            working.remove(relay)
                            renderList()
                        }
                    }
                )
                listView.addView(row)
            }
        }
        renderList()

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.dialog_relay_title)
            .setMessage(R.string.dialog_relay_body)
            .setView(column)
            .setPositiveButton(R.string.dialog_save) { _, _ ->
                val normalized = ArrayList<String>()
                for (relay in working) {
                    RelayUrl.normalizeRelay(relay)?.let { if (it !in normalized) normalized.add(it) }
                }
                persistSuperConfig(superConfig.copy(relays = normalized))
            }
            .setNeutralButton(R.string.dialog_relay_add, null)
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val raw = input.text.toString().trim()
                if (raw.isEmpty()) return@setOnClickListener
                val normalized = RelayUrl.normalizeRelay(raw)
                if (normalized == null) {
                    toast(getString(R.string.toast_relay_invalid))
                    return@setOnClickListener
                }
                if (working.any { RelayUrl.normalizeRelay(it) == normalized }) {
                    toast(getString(R.string.toast_relay_duplicate))
                    return@setOnClickListener
                }
                if (working.size >= RelayUrl.MAX_RELAYS) {
                    toast(
                        resources.getQuantityString(
                            R.plurals.toast_relay_limit,
                            RelayUrl.MAX_RELAYS,
                            RelayUrl.MAX_RELAYS
                        )
                    )
                    return@setOnClickListener
                }
                working.add(normalized)
                input.setText("")
                renderList()
            }
        }
        dialog.show()
    }

    private fun showBridgeDialog() {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
        }
        val labelInput = EditText(this).apply {
            hint = getString(R.string.dialog_bridge_label)
            setSingleLine()
            setText(superConfig.remoteBridge?.label ?: "")
        }
        val descriptionInput = EditText(this).apply {
            hint = getString(R.string.dialog_bridge_description)
            setSingleLine()
            setText(superConfig.remoteBridge?.description ?: "")
        }
        column.addView(labelInput)
        column.addView(descriptionInput)
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_bridge_title)
            .setMessage(R.string.dialog_bridge_body)
            .setView(column)
            .setPositiveButton(R.string.dialog_save) { _, _ ->
                val hint = RemoteBridgeHint(
                    label = labelInput.text.toString(),
                    description = descriptionInput.text.toString()
                ).normalized()
                if (hint.isEmpty()) {
                    persistSuperConfig(superConfig.copy(remoteBridge = null))
                    return@setPositiveButton
                }
                if (hint.validate() != null) {
                    toast(getString(R.string.toast_bridge_invalid))
                    return@setPositiveButton
                }
                persistSuperConfig(superConfig.copy(remoteBridge = hint))
            }
            .setNeutralButton(R.string.dialog_clear) { _, _ ->
                persistSuperConfig(superConfig.copy(remoteBridge = null))
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    /**
     * A reference is not a connection (D63): Grom stores the kind, a label and a
     * host hint, and never opens a gRPC, NWC or socket connection to the node.
     */
    private fun showExternalNodeDialog() {
        val existing = superConfig.lightning.externalNode
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
        }
        val kindInput = EditText(this).apply {
            hint = getString(R.string.dialog_external_node_kind)
            setSingleLine()
            setText(if (existing.kind == ExternalNodeKind.NONE) "" else existing.kind.wireName)
        }
        val labelInput = EditText(this).apply {
            hint = getString(R.string.dialog_external_node_label)
            setSingleLine()
            setText(existing.label)
        }
        val endpointInput = EditText(this).apply {
            hint = getString(R.string.dialog_external_node_endpoint)
            setSingleLine()
            setText(existing.endpointHint)
        }
        column.addView(kindInput)
        column.addView(labelInput)
        column.addView(endpointInput)
        column.addView(
            text(getString(R.string.dialog_external_node_note), 11f, palette.muted)
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_external_node_title)
            .setMessage(R.string.dialog_external_node_body)
            .setView(column)
            .setPositiveButton(R.string.dialog_save) { _, _ ->
                val kindText = kindInput.text.toString().trim()
                val kind = if (kindText.isEmpty()) {
                    ExternalNodeKind.NONE
                } else {
                    ExternalNodeKind.entries.firstOrNull { it.wireName == kindText.lowercase() }
                }
                if (kind == null) {
                    toast(getString(R.string.toast_external_node_invalid))
                    return@setPositiveButton
                }
                val node = ExternalNodeRef(
                    kind = kind,
                    label = labelInput.text.toString().trim(),
                    endpointHint = endpointInput.text.toString().trim()
                )
                if (node.isEmpty()) {
                    persistSuperConfig(
                        superConfig.copy(
                            lightning = superConfig.lightning.copy(externalNode = ExternalNodeRef())
                        )
                    )
                    return@setPositiveButton
                }
                if (node.validate() != null) {
                    toast(getString(R.string.toast_external_node_invalid))
                    return@setPositiveButton
                }
                persistSuperConfig(
                    superConfig.copy(
                        lightning = superConfig.lightning.copy(externalNode = node)
                    )
                )
            }
            .setNeutralButton(R.string.dialog_clear) { _, _ ->
                persistSuperConfig(
                    superConfig.copy(
                        lightning = superConfig.lightning.copy(externalNode = ExternalNodeRef())
                    )
                )
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun copyConfigToClipboard() {
        val superStatus = status?.get("super") as? Map<*, *>
        val lightningRaw = superStatus?.get("lightningHealth") as? Map<*, *>
        val lightning: Map<String, Any?> = lightningRaw?.entries
            ?.filter { it.key is String }
            ?.associate { it.key as String to it.value }
            ?: emptyMap()
        val projects = (status?.get("projects") as? List<*>)
            ?.mapNotNull { it as? Map<*, *> }
            ?.map { it.entries.filter { entry -> entry.key is String }
                .associate { entry -> entry.key as String to entry.value } }
            ?: emptyList()
        val bridge = (superStatus?.get("bridge") as? Map<*, *>)
            ?.entries
            ?.filter { it.key is String }
            ?.associate { it.key as String to it.value }
            ?: emptyMap()
        val notifications = (status?.get("notifications") as? Map<*, *>)
            ?.entries
            ?.filter { it.key is String }
            ?.associate { it.key as String to it.value }
            ?: emptyMap()
        copyText(
            ConfigExport.render(superConfig, lightning, projects, bridge, notifications),
            R.string.toast_config_copied
        )
    }

    private fun copyText(value: String, toastRes: Int) {
        val clipboard = getSystemService(ClipboardManager::class.java)
        if (clipboard == null) {
            toast(getString(R.string.toast_invite_copy_failed))
            return
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("grom", value))
        toast(getString(toastRes))
    }

    // -------------------------------------------------------------- SSH bridge

    // -------------------------------------------------------------- Doctor

    /**
     * Measures again. The probe is synchronous (a handful of binder calls), so it
     * runs on a worker thread and never on the main thread; the same call is made
     * when the section is opened, and never in the background (D74, D80).
     */
    private fun refreshDoctor() {
        if (!BuildConfig.GROMSERVER || !connected) {
            renderDoctor()
            return
        }
        Thread {
            val document = client.call(null) {
                JsonParser.parseObjectOrNull(it.doctorJson())
            }
            handler.post {
                if (document != null) {
                    doctorDocument = document
                    doctorMeasuredAtMs = (document["measuredAtMs"] as? Number)?.toLong() ?: 0L
                }
                renderDoctor()
            }
        }.start()
    }

    /**
     * Paints the last measurement. It never invents a row: with no document every
     * check stays grey and the headline says "not measured", because that is
     * exactly what Grom knows when the Binder is not bound.
     */
    private fun renderDoctor() {
        if (!BuildConfig.GROMSERVER || !::doctorVerdict.isInitialized) return

        val verdict = doctorDocument?.get("verdict") as? String
        val rows = DoctorModel.rows(doctorDocument)
        val facts = DoctorModel.facts(
            doctorDocument,
            getString(R.string.doctor_level_unknown)
        )
        val signature = buildString {
            append(verdict)
            for (row in rows) append('|').append(row.id).append(':').append(row.lamp)
            for (fact in facts) append('|').append(fact.valueText)
            append('|').append(connected)
        }
        if (signature == lastDoctorSignature) return
        lastDoctorSignature = signature

        repaintLamp(doctorVerdictLamp, DoctorModel.verdictLamp(verdict), palette)
        doctorVerdict.text = getString(DoctorModel.verdictRes(verdict))
        doctorVerdict.setTextColor(
            when (DoctorModel.verdictLamp(verdict)) {
                Lamp.ON -> palette.positive
                Lamp.OFF -> palette.negative
                Lamp.UNKNOWN -> palette.muted
            }
        )
        val attention = DoctorModel.attentionCount(doctorDocument)
        val unknown = DoctorModel.unknownCount(doctorDocument)
        val age = DoctorModel.relativeAge(
            doctorMeasuredAtMs,
            getString(R.string.doctor_level_unknown)
        )
        doctorSubtitle.text = when {
            !connected -> getString(R.string.doctor_not_running)
            doctorMeasuredAtMs <= 0L -> ""
            attention > 0 -> resources.getQuantityString(
                R.plurals.doctor_measured_at_attention,
                attention,
                age,
                attention
            )
            unknown > 0 -> resources.getQuantityString(
                R.plurals.doctor_measured_at_unknown,
                unknown,
                age,
                unknown
            )
            else -> getString(R.string.doctor_measured_at, age)
        }

        doctorChecks.removeAllViews()
        for (row in rows) {
            val line = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(9), 0, dp(9))
            }
            line.addView(lampView(row.lamp, palette))
            line.addView(gap(8))
            val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            column.addView(text(getString(row.titleRes), 14f, palette.onSurface))
            if (row.detailRes != 0) {
                column.addView(gap(2))
                column.addView(text(getString(row.detailRes), 11f, palette.muted))
            }
            line.addView(
                column,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            line.addView(
                text(
                    getString(row.valueRes),
                    12f,
                    when (row.lamp) {
                        Lamp.ON -> palette.positive
                        Lamp.OFF -> palette.negative
                        Lamp.UNKNOWN -> palette.muted
                    },
                    gravity = Gravity.END
                )
            )
            doctorChecks.addView(line)
            doctorChecks.addView(divider(palette))
        }

        doctorFacts.removeAllViews()
        if (facts.isEmpty()) {
            doctorFacts.addView(text(getString(R.string.doctor_verdict_nothing_measured), 12f, palette.muted))
        } else {
            for (fact in facts) {
                doctorFacts.addView(factLine(fact))
            }
        }

        doctorDetail.text = when {
            connected -> ""
            else -> disconnectReason?.let { getString(R.string.detail_ipc_reason, it) }
                ?: getString(R.string.detail_ipc_unbound)
        }
    }

    /** One "Right now" line: no lamp on purpose (see [DoctorModel]). */
    private fun factLine(fact: FactsRow): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(5), 0, dp(5))
        addView(
            text(getString(fact.labelRes), 12f, palette.muted),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        addView(text(fact.valueText, 12f, palette.onSurface, gravity = Gravity.END))
    }

    /**
     * Opens a system settings page. A vendor ROM without that page throws
     * `ActivityNotFoundException`; the screen says so instead of crashing.
     */
    private fun openSystemSettings(action: String, extra: Pair<String, String>? = null, data: String? = null) {
        val intent = Intent(action)
        if (extra != null) intent.putExtra(extra.first, extra.second)
        if (data != null) intent.data = Uri.parse(data)
        try {
            startActivity(intent)
        } catch (failure: Exception) {
            toast(getString(R.string.doctor_open_failed))
        }
    }

    /**
     * The one system change this screen is allowed to *request* (D82). The
     * dialog is Android's own; Grom never sets the exemption itself, and the
     * confirmation explains that before the request is made.
     *
     * `BatteryLife` is suppressed rather than hidden in a baseline: the lint rule
     * says this permission needs a Play-acceptable use case, and Grom is not
     * distributed through Play (it is installed by hand, `docs/PROVISION.md`).
     * A foreground server that Android freezes is exactly the use case the
     * exemption exists for, and the request is one tap in the platform's dialog,
     * not a silent write.
     */
    @android.annotation.SuppressLint("BatteryLife")
    private fun confirmBatteryExemption() {
        AlertDialog.Builder(this)
            .setTitle(R.string.doctor_optimise_title)
            .setMessage(R.string.doctor_optimise_body)
            .setNegativeButton(R.string.doctor_optimise_cancel, null)
            .setPositiveButton(R.string.doctor_optimise_continue) { _, _ ->
                try {
                    startActivity(
                        Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                            .setData(Uri.parse("package:$packageName"))
                    )
                } catch (failure: Exception) {
                    // No such dialog on this ROM: fall back to the list, which
                    // at least lets the operator find Grom by hand.
                    openSystemSettings(
                        android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
                    )
                }
            }
            .show()
    }

    private fun renderSsh() {
        if (!::sshList.isInitialized) return
        val signature = buildString {
            append(sshAvailable)
            for (target in sshTargets) {
                // The separator before the flag matters: without it `state` and
                // `current` run together ("connectedtrue"), so two different
                // rows could in principle produce one signature and the list
                // would keep a stale "current" mark.
                //
                // The address and its expiry are part of the signature because
                // a renewal keeps the state `connected` while replacing both:
                // leaving them out would leave the previous (now dead) address
                // on screen until something else changed.
                append('|').append(target["id"]).append(':').append(target["state"])
                    .append(':').append(target["current"] == true)
                    .append(':').append(target["publicUrl"])
                    .append(':').append(target["expiresAtMs"])
            }
        }
        if (signature == lastSshSignature) return
        lastSshSignature = signature
        sshList.removeAllViews()

        if (!sshAvailable) {
            sshList.addView(text(getString(R.string.ssh_unavailable), 12f, palette.negative))
            return
        }
        if (sshTargets.isEmpty()) {
            sshList.addView(text(getString(R.string.ssh_none), 12f, palette.muted))
            return
        }
        for (target in sshTargets) {
            sshList.addView(sshRow(target))
            sshList.addView(divider(palette))
        }
        // Honest capacity note: saved servers are unlimited, live tunnels are
        // not, because each one costs a thread, a socket and an SSH session.
        if (sshTargets.size > SshTarget.ADVISORY_TARGETS) {
            sshList.addView(
                text(
                    resources.getQuantityString(
                        R.plurals.ssh_advisory,
                        sshTargets.size,
                        sshTargets.size,
                        SshTarget.MAX_ACTIVE
                    ),
                    11f,
                    palette.muted
                )
            )
        }
    }


    /**
     * Paints the fleet from the last measurement. It never calls the network:
     * [refreshFleet] does that on a worker thread and hands the result here.
     */
    private fun renderFleet() {
        if (!BuildConfig.GROMSERVER || !::fleetList.isInitialized) return

        val fromStatus = status?.get("fleet") as? Map<*, *>
        if (fleetIdentityDoc == null && fromStatus != null) fleetIdentityDoc = fromStatus

        val signature = buildString {
            append(fleetIdentityDoc?.get("nodeId"))
            append('|').append(fleetPeers.size)
            for (peer in fleetPeers) {
                append('|').append(peer["nodeId"]).append(':').append(peer["state"])
            }
        }
        if (signature == lastFleetSignature) return
        lastFleetSignature = signature

        val identity = fleetIdentityDoc
        val nodeId = identity?.get("nodeId") as? String
        val identityLabel = identity?.get("label") as? String
        if (nodeId.isNullOrEmpty()) {
            fleetIdentityLabel.text = getString(R.string.fleet_identity_missing)
            fleetIdentityDetail.text = ""
            fleetIdentityNote.text = if (fleetLoaded) {
                getString(R.string.fleet_identity_error)
            } else {
                ""
            }
        } else {
            fleetIdentityLabel.text = identityLabel ?: getString(R.string.ui_wordmark)
            fleetIdentityDetail.text = getString(
                R.string.fleet_identity_detail,
                nodeId,
                FleetModel.fingerprint(nodeId)
            )
            fleetIdentityNote.text = ""
        }

        fleetList.removeAllViews()
        if (fleetPeers.isEmpty()) {
            fleetList.addView(text(getString(R.string.fleet_none), 12f, palette.muted))
        } else {
            for (peer in fleetPeers) {
                fleetList.addView(fleetRow(peer))
                fleetList.addView(divider(palette))
            }
        }
    }

    private fun fleetRow(peer: Map<String, Any?>): View {
        val dot = lampView(FleetModel.lampOf(peer), palette)
        val state = peer["state"] as? String
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(
            text(
                (peer["label"] as? String).orEmpty(),
                15f,
                palette.onSurface,
                Typeface.BOLD
            )
        )
        column.addView(
            text(
                if ((peer["address"] as? String).isNullOrEmpty()) {
                    getString(R.string.fleet_inbound_only)
                } else {
                    getString(R.string.fleet_address, (peer["address"] as? String).orEmpty())
                },
                11f,
                palette.muted
            )
        )
        column.addView(
            text(getString(FleetModel.stateRes(state)), 11f, stateColour(state ?: ""))
        )
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener { showPeerDialog(peer) }
            addView(dot)
            addView(
                column,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(text("\u203A", 20f, palette.muted))
        }
    }

    private fun fleetDoc(block: (IGromServer) -> String): Map<String, Any?> {
        val server = client.server
            ?: throw IllegalStateException(getString(R.string.toast_not_bound, getString(R.string.ui_fleet)))
        return JsonParser.parseObjectOrNull(block(server))
            ?: throw IllegalStateException("the engine returned no document")
    }

    /**
     * Runs the probes now. The engine never schedules them, so this is the only
     * place a peer lamp can change.
     */
    private fun refreshFleet() {
        if (!connected) {
            toast(getString(R.string.toast_not_bound, getString(R.string.ui_fleet)))
            return
        }
        if (fleetRefreshing) return
        fleetRefreshing = true
        if (::fleetDetail.isInitialized) fleetDetail.text = getString(R.string.fleet_checking)
        Thread {
            val identity = runCatching { fleetDoc { it.nodeIdentityJson() } }.getOrNull()
            val result = runCatching { fleetDoc { it.peerRefreshJson() } }.getOrNull()
            val peers = extractPeers(result)
            handler.post {
                fleetRefreshing = false
                if (identity != null) fleetIdentityDoc = identity
                fleetPeers = peers
                fleetLoaded = true
                lastFleetSignature = null
                render()
                if (result != null && ::fleetDetail.isInitialized) {
                    val checked = (result["refreshed"] as? Number)?.toInt() ?: 0
                    val total = (result["total"] as? Number)?.toInt() ?: peers.size
                    fleetDetail.text = getString(R.string.fleet_refreshed, checked, total)
                }
            }
        }.start()
    }

    /**
     * The engine's pairing codes are stable; two of them mean the same thing to
     * an operator (the public API is not reachable), so they get one sentence
     * instead of a raw `GROM_E_` prefix.
     */
    private fun fleetFailure(failure: Throwable): String {
        val message = failure.message.orEmpty()
        return when {
            message.contains("PAIR_DATA_PLANE_STOPPED") ||
                message.contains("PAIR_LOOPBACK_ONLY") ->
                getString(R.string.fleet_data_plane_off)
            message.contains("PAIR_KEY_AUTH_REQUIRED") ->
                getString(R.string.fleet_key_auth_required)
            else -> message.ifEmpty { getString(R.string.fleet_pair) }
        }
    }

    private fun extractPeers(document: Map<String, Any?>?): List<Map<String, Any?>> =
        (document?.get("peers") as? List<*>)
            ?.mapNotNull { it as? Map<*, *> }
            ?.map { raw ->
                raw.entries.filter { it.key is String }
                    .associate { it.key as String to it.value }
            }
            ?: emptyList()

    private fun copyFleetIdentity() {
        val identity = fleetIdentityDoc ?: return
        val nodeId = (identity["nodeId"] as? String).orEmpty()
        if (nodeId.isEmpty()) return
        copyText(
            "Grom device\n${identity["label"]}\n$nodeId\n${FleetModel.fingerprint(nodeId)}",
            R.string.fleet_identity_copied
        )
    }

    private fun confirmResetIdentity() {
        val input = EditText(this).apply {
            hint = getString(R.string.fleet_identity_reset_hint)
            setSingleLine()
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.fleet_identity_reset_title)
            .setMessage(R.string.fleet_identity_reset_body)
            .setView(input)
            .setPositiveButton(R.string.fleet_identity_reset_action) { _, _ ->
                val answer = input.text.toString().trim()
                try {
                    fleetDoc { it.nodeResetIdentityJson(answer) }
                    fleetIdentityDoc = null
                    fleetPeers = emptyList()
                    fleetLoaded = false
                    lastFleetSignature = null
                    toast(getString(R.string.fleet_identity_reset_done))
                    refreshNow()
                } catch (failure: Exception) {
                    toast(failure.message ?: getString(R.string.fleet_identity_reset_action))
                }
            }
            .setNegativeButton(R.string.fleet_cancel, null)
            .show()
    }

    /**
     * One-way scoped trust (D77). The operator pastes a reader's public key and
     * chooses what it may read; there is no code and no return address, so the
     * key can only ever call in. The engine derives the key id, so a pasted key
     * cannot claim to be a device that was paired before.
     */
    private fun showGrantDialog() {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val keyInput = EditText(this).apply {
            hint = getString(R.string.fleet_grant_key)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        val labelInput = EditText(this).apply {
            hint = getString(R.string.fleet_grant_label)
            setSingleLine()
        }
        val statusBox = CheckBox(this).apply {
            setText(R.string.fleet_grant_scope_status)
            isChecked = true
        }
        val configBox = CheckBox(this).apply {
            setText(R.string.fleet_grant_scope_config)
            isChecked = false
        }
        // Services are what an application uses Grom for (D92). They are off by
        // default and callable only for the operations a service publishes.
        val servicesReadBox = CheckBox(this).apply {
            setText(R.string.fleet_grant_scope_services_read)
            isChecked = false
        }
        val servicesCallBox = CheckBox(this).apply {
            setText(R.string.fleet_grant_scope_services_call)
            isChecked = false
        }
        // The AI gateway is a separate grant (D94): reading the catalogue and
        // spending the operator's credit are two decisions, so they are two
        // checkboxes and never implied by "call services".
        val aiReadBox = CheckBox(this).apply {
            setText(R.string.fleet_grant_scope_ai_read)
            isChecked = false
        }
        val aiChatBox = CheckBox(this).apply {
            setText(R.string.fleet_grant_scope_ai_chat)
            isChecked = false
        }
        column.addView(keyInput)
        column.addView(labelInput)
        column.addView(statusBox)
        column.addView(configBox)
        column.addView(servicesReadBox)
        column.addView(servicesCallBox)
        column.addView(aiReadBox)
        column.addView(aiChatBox)
        AlertDialog.Builder(this)
            .setTitle(R.string.fleet_grant_title)
            .setMessage(R.string.fleet_grant_body)
            .setView(column)
            .setPositiveButton(R.string.fleet_grant) { _, _ ->
                val publicKey = keyInput.text.toString().trim()
                if (publicKey.isEmpty()) {
                    toast(getString(R.string.fleet_grant_key_required))
                    return@setPositiveButton
                }
                val scopes = buildList {
                    if (statusBox.isChecked) add("status.read")
                    if (configBox.isChecked) add("config.read")
                    if (servicesReadBox.isChecked) add("services.read")
                    if (servicesCallBox.isChecked) add("services.call")
                    if (aiReadBox.isChecked) add("ai.read")
                    if (aiChatBox.isChecked) add("ai.chat")
                }
                if (scopes.isEmpty()) {
                    toast(getString(R.string.fleet_grant_scope_required))
                    return@setPositiveButton
                }
                try {
                    fleetDoc {
                        it.peerGrantJson(
                            Json.encode(
                                mapOf(
                                    "publicKey" to publicKey,
                                    "label" to labelInput.text.toString().trim(),
                                    "scopes" to scopes
                                )
                            )
                        )
                    }
                    toast(getString(R.string.fleet_granted))
                    refreshFleet()
                } catch (failure: Exception) {
                    toast(failure.message ?: getString(R.string.fleet_grant))
                }
            }
            .setNegativeButton(R.string.fleet_cancel, null)
            .show()
    }

    private fun showPairPicker() {
        AlertDialog.Builder(this)
            .setTitle(R.string.fleet_pair_pick)
            .setItems(
                arrayOf(
                    getString(R.string.fleet_pair_show),
                    getString(R.string.fleet_pair_join)
                )
            ) { _, which ->
                if (which == 0) showShowCodeDialog() else showJoinDialog()
            }
            .show()
    }

    private fun showShowCodeDialog() {
        val started = try {
            fleetDoc { it.peerPairStartJson() }
        } catch (failure: Exception) {
            toast(fleetFailure(failure))
            return
        }
        val code = started["code"] as? String ?: return
        AlertDialog.Builder(this)
            .setTitle(R.string.fleet_code_title)
            .setMessage(getString(R.string.fleet_code_body, code))
            .setPositiveButton(R.string.fleet_code_check) { _, _ -> checkPendingPairing() }
            .setNegativeButton(R.string.fleet_cancel, null)
            .show()
    }

    private fun checkPendingPairing() {
        val pending = try {
            (fleetDoc { it.peerPairPendingJson() }["pending"] as? Map<*, *>)
        } catch (failure: Exception) {
            toast(fleetFailure(failure))
            return
        }
        val nodeId = pending?.get("nodeId") as? String
        if (pending == null || nodeId.isNullOrEmpty()) {
            toast(getString(R.string.fleet_code_none))
            return
        }
        val label = (pending["label"] as? String).orEmpty()
        val fingerprint = (pending["fingerprint"] as? String)
            ?: FleetModel.fingerprint(nodeId)
        val address = (pending["address"] as? String).orEmpty()
        val scopes = (pending["requestedScopes"] as? List<*>)
            ?.mapNotNull { it as? String }
            ?: emptyList()
        AlertDialog.Builder(this)
            .setTitle(R.string.fleet_pending_title)
            .setMessage(
                getString(
                    R.string.fleet_pending_body,
                    label,
                    fingerprint,
                    address,
                    scopes.joinToString(", ")
                )
            )
            .setPositiveButton(R.string.fleet_approve) { _, _ ->
                completePairing(accept = true, scopes = scopes)
            }
            .setNegativeButton(R.string.fleet_reject) { _, _ ->
                completePairing(accept = false, scopes = emptyList())
            }
            .show()
    }

    private fun completePairing(accept: Boolean, scopes: List<String>) {
        try {
            fleetDoc {
                it.peerPairCompleteJson(
                    Json.encode(mapOf("accept" to accept, "scopes" to scopes))
                )
            }
            toast(
                getString(if (accept) R.string.fleet_approved else R.string.fleet_rejected)
            )
            if (accept) refreshFleet()
        } catch (failure: Exception) {
            toast(failure.message ?: getString(R.string.fleet_pair))
        }
    }

    private fun showJoinDialog(
        prefillAddress: String = "",
        scopes: List<String> = emptyList()
    ) {
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val addressInput = EditText(this).apply {
            hint = getString(R.string.fleet_join_address)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        if (prefillAddress.isNotEmpty()) addressInput.setText(prefillAddress)
        val codeInput = EditText(this).apply {
            hint = getString(R.string.fleet_join_code)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        column.addView(addressInput)
        column.addView(codeInput)
        AlertDialog.Builder(this)
            .setTitle(R.string.fleet_join_title)
            .setMessage(R.string.fleet_pair_warning)
            .setView(column)
            .setPositiveButton(R.string.fleet_join_action) { _, _ ->
                val address = addressInput.text.toString().trim()
                val code = codeInput.text.toString().trim().uppercase()
                if (address.isEmpty() || code.isEmpty()) {
                    toast(getString(R.string.fleet_join_address))
                    return@setPositiveButton
                }
                joinDevice(address, code, scopes)
            }
            .setNegativeButton(R.string.fleet_cancel, null)
            .show()
    }

    private fun joinDevice(address: String, code: String, scopes: List<String> = emptyList()) {
        toast(getString(R.string.fleet_join_waiting))
        Thread {
            val result = runCatching {
                fleetDoc {
                    it.peerJoinJson(
                        Json.encode(
                            linkedMapOf<String, Any?>("address" to address, "code" to code).apply {
                                // Omitted keeps the Devices default (D104): only a
                                // mesh pairing asks for the service scopes.
                                if (scopes.isNotEmpty()) put("scopes", scopes)
                            }
                        )
                    )
                }
            }
            handler.post {
                val document = result.getOrNull()
                if (document == null) {
                    toast(
                        result.exceptionOrNull()?.let { fleetFailure(it) }
                            ?: getString(R.string.fleet_join_action)
                    )
                    return@post
                }
                val peer = document["peer"] as? Map<*, *>
                val nodeId = peer?.get("nodeId") as? String
                if (peer == null || nodeId.isNullOrEmpty()) {
                    toast(getString(R.string.fleet_join_action))
                    return@post
                }
                showConfirmJoin(nodeId, peer)
            }
        }.start()
    }

    private fun showConfirmJoin(nodeId: String, peer: Map<*, *>) {
        val fingerprint = (peer["fingerprint"] as? String)
            ?: FleetModel.fingerprint(nodeId)
        val label = (peer["label"] as? String).orEmpty()
        AlertDialog.Builder(this)
            .setTitle(R.string.fleet_confirm_title)
            .setMessage(getString(R.string.fleet_confirm_body, fingerprint, label))
            .setPositiveButton(R.string.fleet_confirm) { _, _ ->
                try {
                    fleetDoc {
                        it.peerConfirmJson(Json.encode(mapOf("nodeId" to nodeId)))
                    }
                    toast(getString(R.string.fleet_approved))
                    refreshFleet()
                } catch (failure: Exception) {
                    toast(failure.message ?: getString(R.string.fleet_confirm))
                }
            }
            .setNegativeButton(R.string.fleet_cancel, null)
            .show()
    }

    private fun showPeerDialog(peer: Map<String, Any?>) {
        val nodeId = peer["nodeId"] as? String ?: return
        val label = (peer["label"] as? String).orEmpty()
        val scopes = FleetModel.scopesText(peer)
            .ifEmpty { getString(R.string.fleet_none_scopes) }
        val message = buildString {
            append(FleetModel.fingerprint(nodeId)).append('\n')
            val address = peer["address"] as? String
            append(
                if (address.isNullOrEmpty()) {
                    getString(R.string.fleet_inbound_only)
                } else {
                    getString(R.string.fleet_address, address)
                }
            ).append('\n')
            append(getString(R.string.fleet_scopes, scopes)).append('\n')
            append(getString(FleetModel.stateRes(peer["state"] as? String)))
            val error = peer["lastError"] as? String
            if (!error.isNullOrEmpty()) {
                append('\n').append(getString(R.string.fleet_last_error, error))
            }
        }
        AlertDialog.Builder(this)
            .setTitle(label.ifEmpty { getString(R.string.fleet_paired_devices) })
            .setMessage(message)
            .setNeutralButton(R.string.fleet_refresh) { _, _ -> refreshFleet() }
            .setNegativeButton(R.string.ui_close, null)
            .setPositiveButton(R.string.fleet_remove) { _, _ ->
                confirmRemovePeer(nodeId, label)
            }
            .show()
    }

    private fun confirmRemovePeer(nodeId: String, label: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.fleet_remove_title)
            .setMessage(getString(R.string.fleet_remove_body, label.ifEmpty { nodeId }))
            .setPositiveButton(R.string.fleet_remove) { _, _ ->
                try {
                    invoke(getString(R.string.fleet_remove)) { it.peerRemove(nodeId) }
                    fleetPeers = fleetPeers.filter { it["nodeId"] != nodeId }
                    lastFleetSignature = null
                    toast(getString(R.string.fleet_removed))
                    refreshNow()
                } catch (failure: Exception) {
                    toast(failure.message ?: getString(R.string.fleet_remove))
                }
            }
            .setNegativeButton(R.string.fleet_cancel, null)
            .show()
    }

    private fun sshRow(target: Map<String, Any?>): View {
        val state = (target["state"] as? String) ?: "disconnected"
        val lamp = when (state) {
            "connected" -> Lamp.ON
            "connecting" -> Lamp.UNKNOWN
            "failed" -> Lamp.OFF
            else -> Lamp.UNKNOWN
        }
        val dot = lampView(lamp, palette)
        val labelText = (target["label"] as? String) ?: (target["id"] as? String) ?: ""
        val user = (target["username"] as? String) ?: ""
        val host = (target["host"] as? String) ?: ""
        val port = (target["port"] as? Number)?.toInt() ?: 22

        val isCurrent = target["current"] == true
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(
            text(
                if (isCurrent) {
                    getString(R.string.ssh_row_title_current, labelText)
                } else {
                    labelText
                },
                15f,
                if (isCurrent) palette.accent else palette.onSurface,
                Typeface.BOLD
            )
        )
        column.addView(
            text(
                // An edge has no operator login: its user name is derived from
                // the token, so showing it would be showing a string the
                // operator did not type and cannot change (D137).
                if ((target["provider"] as? String) == "pinggy") {
                    "$host:$port"
                } else {
                    getString(R.string.ssh_row_detail, user, host, port)
                },
                12f,
                palette.muted
            )
        )
        column.addView(text(sshStateLabel(state), 11f, stateColour(state)))

        // The address the edge issued for this live session (D137). It is shown
        // on its own line in the accent colour, because it is the one thing an
        // operator has to copy out of this screen. A tunnel that is up with no
        // address says so instead of showing nothing.
        val publicUrl = target["publicUrl"] as? String
        if ((target["provider"] as? String) == "pinggy" && state == "connected") {
            column.addView(
                text(
                    publicUrl ?: getString(R.string.ssh_public_url_missing),
                    11f,
                    if (publicUrl != null) palette.accent else palette.negative
                )
            )
        }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(10))
            isClickable = true
            isFocusable = true
            setOnClickListener { showTargetDialog(target) }
            addView(dot)
            addView(
                column,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(text("\u203A", 20f, palette.muted))
        }
        return row
    }

    private fun sshStateLabel(state: String): String = when (state) {
        "connected" -> getString(R.string.ssh_state_connected)
        "connecting" -> getString(R.string.ssh_state_connecting)
        "failed" -> getString(R.string.ssh_state_failed)
        else -> getString(R.string.ssh_state_disconnected)
    }

    private fun stateColour(state: String): Int = when (state) {
        "connected" -> palette.positive
        "failed" -> palette.negative
        else -> palette.muted
    }

    private fun showTargetDialog(target: Map<String, Any?>) {
        val id = target["id"] as? String ?: return
        val connected = target["state"] == "connected"
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val user = (target["username"] as? String) ?: ""
        val host = (target["host"] as? String) ?: ""
        val port = (target["port"] as? Number)?.toInt() ?: 22
        val isEdge = (target["provider"] as? String) == "pinggy"
        column.addView(
            text(
                (if (isEdge) "$host:$port" else getString(R.string.ssh_row_detail, user, host, port)) +
                    " \u00b7 " + sshStateLabel((target["state"] as? String) ?: "disconnected"),
                13f,
                palette.muted
            )
        )
        // The live address, with the moment it stops working when the edge said
        // one. Copying it is the whole reason this dialog exists for an edge
        // target (D137).
        val liveUrl = target["publicUrl"] as? String
        if (isEdge && connected) {
            column.addView(gap(6))
            column.addView(
                text(
                    liveUrl ?: getString(R.string.ssh_public_url_missing),
                    13f,
                    if (liveUrl != null) palette.accent else palette.negative
                )
            )
            val expiresAtMs = (target["expiresAtMs"] as? Number)?.toLong()
            val nowMs = (target["nowMs"] as? Number)?.toLong()
            if (liveUrl != null && expiresAtMs != null && nowMs != null) {
                val minutes = ((expiresAtMs - nowMs) / 60_000L).coerceAtLeast(0L)
                column.addView(
                    text(
                        getString(R.string.ssh_public_url_expires, "$minutes min"),
                        10f,
                        palette.muted
                    )
                )
            }
        }
        val pinned = target["hostKeySha256"] as? String
        if (!pinned.isNullOrBlank()) {
            column.addView(gap(6))
            column.addView(text(pinned, 10f, palette.muted))
        }
        column.addView(gap(12))

        val dialog = AlertDialog.Builder(this)
            .setTitle((target["label"] as? String) ?: getString(R.string.ui_external))
            .setView(column)
            .setNegativeButton(R.string.ssh_action_close, null)
            .create()

        fun addAction(textRes: Int, primary: Boolean, action: () -> Unit) {
            val button = pill(
                value = getString(textRes),
                textColor = if (primary) palette.onAccent else palette.onSurface,
                fill = if (primary) palette.accent else palette.background,
                rippleColor = palette.ripple,
                stroke = if (primary) null else palette.border,
                onClick = {
                    dialog.dismiss()
                    action()
                }
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, 0, dp(8)) }
            }
            column.addView(button)
        }

        if (connected) {
            addAction(R.string.ssh_action_disconnect, primary = true) { disconnectTarget(id) }
        } else {
            addAction(R.string.ssh_action_connect, primary = true) { sshRun(id, null, false) }
        }
        // Copying the public address, offered only while there is one to copy.
        if (isEdge && !liveUrl.isNullOrBlank()) {
            addAction(R.string.ssh_action_copy_url, primary = false) {
                copyText(liveUrl, R.string.ssh_url_copied)
            }
        }
        // The check that answers "why does my address and password not work"
        // without needing the data plane (D106).
        addAction(R.string.ssh_action_test, primary = false) { sshRun(id, null, true) }
        if (target["current"] != true) {
            addAction(R.string.ssh_action_use, primary = false) { useTarget(id) }
        }
        val publicLine = target["publicKeyLine"] as? String
        if (!publicLine.isNullOrBlank()) {
            addAction(R.string.ssh_action_copy_key, primary = false) {
                copyText(publicLine, R.string.ssh_public_key_copied)
            }
        }
        addAction(R.string.ssh_action_edit, primary = false) { showTargetEditor(target) }
        if (!pinned.isNullOrBlank()) {
            addAction(R.string.ssh_action_clear_pin, primary = false) { clearPin(id) }
        }
        addAction(R.string.ssh_action_delete, primary = false) { confirmDeleteTarget(id) }
        dialog.show()
    }

    /**
     * Runs a connect or a credential check (D105, D106).
     *
     * Both go through the same reply handling on purpose: a first-use host key
     * has to be confirmed either way, and a failure has to be explained the
     * same way — the code names the stage that broke, so the operator reads a
     * sentence instead of `SSH_HOST_UNREACHABLE`.
     */
    private fun sshRun(id: String, trustFingerprint: String?, verify: Boolean) {
        val server = client.server
        if (server == null) {
            toast(getString(R.string.toast_not_bound, getString(R.string.ssh_action_connect)))
            return
        }
        toast(getString(if (verify) R.string.ssh_testing else R.string.ssh_connecting))
        Thread({
            // A thrown call used to vanish into `getOrNull()`, and the operator
            // was told "SSH: failed" with the reason discarded. The exception is
            // kept here so the sentence can name it.
            val thrown = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
            val raw = runCatching {
                if (verify) {
                    server.sshVerify(id, trustFingerprint)
                } else {
                    server.sshConnect(id, trustFingerprint)
                }
            }.onFailure { thrown.set(it) }.getOrNull()
            val parsed = raw?.let { JsonParser.parseObjectOrNull(it) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when {
                    parsed?.get("ok") == true && parsed["state"] == "verified" -> {
                        // "Checked" is not "connected": with the data plane off
                        // the forward was never attempted, and saying otherwise
                        // would be the lie this screen exists to avoid.
                        toast(
                            getString(
                                if (parsed["forwardChecked"] == true) {
                                    R.string.ssh_verified_forward
                                } else {
                                    R.string.ssh_verified
                                }
                            )
                        )
                        refreshNow()
                    }
                    parsed?.get("ok") == true -> {
                        toast(getString(R.string.ssh_connected))
                        refreshNow()
                    }
                    parsed?.get("code") == "HOST_KEY_UNVERIFIED" -> {
                        val fingerprint = parsed["fingerprint"] as? String
                        if (fingerprint != null) confirmHostKey(id, fingerprint, verify)
                    }
                    parsed?.get("code") == "HOST_KEY_MISMATCH" -> {
                        confirmHostKeyChange(
                            id,
                            parsed["pinned"] as? String,
                            parsed["fingerprint"] as? String,
                            verify
                        )
                    }
                    else -> {
                        // The server's own list of accepted methods, when it
                        // answered with one (D110). Absent means it was not
                        // measured, and the generic sentence stands.
                        val offered = (parsed?.get("authMethods") as? List<*>)
                            ?.filterIsInstance<String>()
                            ?: emptyList()
                        val failure = thrown.get()
                        toast(
                            if (parsed == null && failure != null) {
                                sshCallFailureText(failure)
                            } else {
                                sshErrorText(parsed?.get("code") as? String, offered)
                            }
                        )
                        refreshNow()
                    }
                }
            }
        }, if (verify) "grom-ssh-verify" else "grom-ssh-connect").start()
    }

    /**
     * A call that never produced a reply at all.
     *
     * "SSH: failed" is what the operator saw when the Binder call threw: the
     * reason was dropped on the floor. The message names what came back, so the
     * next report is a diagnosis instead of a shrug (D141). Nothing secret is
     * in it — an exception from this path carries a code, a stage or a socket
     * error, never a credential.
     */
    private fun sshCallFailureText(failure: Throwable): String {
        val detail = failure.message?.takeIf { it.isNotBlank() }
            ?: failure.javaClass.simpleName
        return getString(R.string.ssh_err_call, detail)
    }

    /**
     * The failure as a sentence. The code is still the contract (docs/SSH-BRIDGE
     * lists every one), but an operator should not have to read a document to
     * learn that the password was rejected.
     */
    private fun sshErrorText(code: String?, authMethods: List<String> = emptyList()): String = when (code) {
        "SSH_AUTH_FAILED" -> getString(R.string.ssh_err_auth)
        // The server said which methods it accepts and the stored one is not
        // among them: "wrong password" would be a guess, and a wrong one.
        "SSH_AUTH_METHOD_NOT_ALLOWED" -> if (authMethods.isEmpty()) {
            getString(R.string.ssh_err_auth)
        } else {
            getString(R.string.ssh_err_auth_methods, authMethods.joinToString(", "))
        }
        "SSH_HOST_UNKNOWN" -> getString(R.string.ssh_err_host_unknown)
        "SSH_HOST_UNREACHABLE" -> getString(R.string.ssh_err_host_unreachable)
        "SSH_TIMEOUT" -> getString(R.string.ssh_err_timeout)
        "SSH_HANDSHAKE_FAILED" -> getString(R.string.ssh_err_handshake)
        "SSH_FORWARD_REFUSED" -> getString(R.string.ssh_err_forward)
        "SSH_EDGE_REFUSED" -> getString(R.string.ssh_err_edge_forward)
        "DATA_PLANE_NOT_RUNNING" -> getString(R.string.ssh_err_data_plane)
        "PASSWORD_MISSING", "KEY_MISSING" -> getString(R.string.ssh_err_credential)
        "TOO_MANY_TUNNELS" -> resources.getQuantityString(
            R.plurals.ssh_err_too_many,
            SshTarget.MAX_ACTIVE,
            SshTarget.MAX_ACTIVE
        )
        "SSH_UNAVAILABLE" -> getString(R.string.ssh_unavailable)
        else -> getString(R.string.ssh_error, code ?: getString(R.string.ssh_state_failed))
    }

    private fun useTarget(id: String) {
        val server = client.server
        if (server == null) {
            toast(getString(R.string.toast_not_bound, getString(R.string.ssh_action_use)))
            return
        }
        Thread({
            val ok = runCatching { server.sshSetActiveJson(id) }.isSuccess
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                toast(
                    getString(
                        if (ok) R.string.ssh_current_set else R.string.ssh_current_failed
                    )
                )
                refreshNow()
            }
        }, "grom-ssh-current").start()
    }

    private fun confirmHostKey(id: String, fingerprint: String, verify: Boolean) {
        AlertDialog.Builder(this)
            .setTitle(R.string.ssh_confirm_title)
            .setMessage(getString(R.string.ssh_confirm_body, fingerprint))
            .setPositiveButton(R.string.ssh_confirm_action) { _, _ ->
                sshRun(id, fingerprint, verify)
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun confirmHostKeyChange(
        id: String,
        pinned: String?,
        observed: String?,
        verify: Boolean
    ) {
        AlertDialog.Builder(this)
            .setTitle(R.string.ssh_mismatch_title)
            .setMessage(
                getString(
                    R.string.ssh_mismatch_body,
                    pinned ?: "\u2014",
                    observed ?: "\u2014"
                )
            )
            .setPositiveButton(R.string.ssh_mismatch_action) { _, _ ->
                clearPin(id)
                sshRun(id, null, verify)
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun disconnectTarget(id: String) {
        val server = client.server ?: return
        Thread({
            runCatching { server.sshDisconnect(id) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                toast(getString(R.string.ssh_disconnected))
                refreshNow()
            }
        }, "grom-ssh-disconnect").start()
    }

    private fun clearPin(id: String) {
        val server = client.server ?: return
        Thread({
            runCatching { server.sshClearPin(id) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                refreshNow()
            }
        }, "grom-ssh-pin").start()
    }

    private fun confirmDeleteTarget(id: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.ssh_delete_title)
            .setMessage(R.string.ssh_delete_body)
            .setPositiveButton(R.string.ssh_delete_action) { _, _ ->
                val server = client.server ?: return@setPositiveButton
                Thread({
                    runCatching { server.sshDeleteTarget(id) }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        refreshNow()
                    }
                }, "grom-ssh-delete").start()
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    /**
     * Add/edit dialog. The private key is never shown again after save; a
     * generated key is shown as its public line, and the private half is sealed
     * by the service when the draft is stored.
     */
    private fun showTargetEditor(existing: Map<String, Any?>?) {
        var auth = (existing?.get("auth") as? String)?.let { wire ->
            if (wire == "password") "password" else "key"
        } ?: "key"
        // Which kind of server this is (D137). A VPS is the operator's own sshd;
        // an edge is a service that assigns a port and prints a public URL.
        var provider = (existing?.get("provider") as? String) ?: "vps"
        val existingAuth = existing?.get("auth") as? String
        var generatedPrivate: String? = null
        var publicLine = existing?.get("publicKeyLine") as? String

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), 0)
        }
        fun field(hintRes: Int, value: String?): EditText = EditText(this).apply {
            hint = getString(hintRes)
            setSingleLine()
            if (value != null) setText(value)
        }

        val labelInput = field(R.string.ssh_field_label, existing?.get("label") as? String)
        val hostInput = field(R.string.ssh_field_host, existing?.get("host") as? String)
        val portInput = field(
            R.string.ssh_field_port,
            ((existing?.get("port") as? Number)?.toInt() ?: 22).toString()
        )
        val forwardInput = field(
            R.string.ssh_field_forward,
            ((existing?.get("forwardPort") as? Number)?.toInt() ?: 47002).toString()
        )
        val userInput = field(R.string.ssh_field_user, existing?.get("username") as? String)
        val passwordInput = EditText(this).apply {
            hint = getString(R.string.ssh_field_password)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
        }
        val privateKeyInput = EditText(this).apply {
            hint = getString(R.string.ssh_private_key_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(false)
            minLines = 3
        }
        val publicText = text(
            publicLine?.takeIf { it.isNotBlank() } ?: getString(R.string.ssh_public_line),
            10f,
            palette.muted
        )
        val noteText = text("", 10f, palette.muted)

        // The edge's optional token. It is written like a password field: it is
        // a secret, and it is sealed by the store before it reaches the disk.
        val tokenInput = EditText(this).apply {
            hint = getString(R.string.ssh_field_token)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine()
        }
        if (existing?.get("tokenSet") == true) tokenInput.setText("")

        // What an edge is and what it will do, stated before it is saved.
        val edgeNote = text(getString(R.string.ssh_edge_note), 10f, palette.muted)
        val tokenNote = text(getString(R.string.ssh_token_note), 10f, palette.muted)

        val providerPill = pill(
            value = "",
            textColor = palette.onSurface,
            fill = palette.background,
            rippleColor = palette.ripple,
            stroke = palette.border,
            onClick = {}
        )

        val authPill = pill(
            value = if (auth == "key") getString(R.string.ssh_auth_key) else getString(R.string.ssh_auth_password),
            textColor = palette.onSurface,
            fill = palette.background,
            rippleColor = palette.ripple,
            stroke = palette.border,
            onClick = {}
        )

        val generatePill = pill(
            value = getString(R.string.ssh_generate),
            textColor = palette.onSurface,
            fill = palette.background,
            rippleColor = palette.ripple,
            stroke = palette.border,
            onClick = {}
        )

        // Local visibility helper; `auth` changes through the pill's listener.
        fun refreshAuthUi() {
            authPill.text = if (auth == "key") {
                getString(R.string.ssh_auth_key)
            } else {
                getString(R.string.ssh_auth_password)
            }
            passwordInput.visibility = if (auth == "password") View.VISIBLE else View.GONE
            privateKeyInput.visibility = if (auth == "key") View.VISIBLE else View.GONE
            generatePill.visibility = if (auth == "key") View.VISIBLE else View.GONE
            publicText.visibility = if (auth == "key") View.VISIBLE else View.GONE
            noteText.visibility = if (auth == "key") View.VISIBLE else View.GONE
            noteText.text = if (auth == "key") {
                getString(R.string.ssh_key_private_note)
            } else {
                ""
            }
        }

        /**
         * An edge has no login to type: the user name is built from the token and
         * the password is a placeholder the store supplies. Showing the key and
         * password fields there would be asking for secrets the service ignores
         * (D137).
         */
        fun refreshProviderUi() {
            providerPill.text = if (provider == "pinggy") {
                getString(R.string.ssh_provider_edge)
            } else {
                getString(R.string.ssh_provider_vps)
            }
            val edge = provider == "pinggy"
            hostInput.hint = getString(
                if (edge) R.string.ssh_edge_hint else R.string.ssh_field_host
            )
            userInput.visibility = if (edge) View.GONE else View.VISIBLE
            authPill.visibility = if (edge) View.GONE else View.VISIBLE
            passwordInput.visibility = if (edge) View.GONE else passwordInput.visibility
            privateKeyInput.visibility =
                if (edge) View.GONE else privateKeyInput.visibility
            generatePill.visibility = if (edge) View.GONE else generatePill.visibility
            publicText.visibility = if (edge) View.GONE else publicText.visibility
            noteText.visibility = if (edge) View.GONE else noteText.visibility
            forwardInput.visibility = if (edge) View.GONE else View.VISIBLE
            tokenInput.visibility = if (edge) View.VISIBLE else View.GONE
            edgeNote.visibility = if (edge) View.VISIBLE else View.GONE
        }
        providerPill.setOnClickListener {
            val goingToEdge = provider != "pinggy"
            provider = if (goingToEdge) "pinggy" else "vps"
            // The port and the forward port are filled once, when the operator
            // changes kind. A value the operator typed is never overwritten on a
            // redraw, and a value this code filled in is replaced rather than
            // kept (an edge port of 443 on a VPS would be a silent mistake).
            // Numbers come from constants, never literals: a literal handed to
            // `setText` counts as a translatable string to lint.
            if (goingToEdge) {
                portInput.setText(EDGE_SSH_PORT.toString())
                forwardInput.setText(SshTarget.ASSIGNED_PORT.toString())
            } else {
                if (portInput.text.toString().trim() == EDGE_SSH_PORT.toString()) {
                    portInput.setText(DEFAULT_SSH_PORT.toString())
                }
                if (forwardInput.text.toString().trim() == SshTarget.ASSIGNED_PORT.toString()) {
                    forwardInput.setText(SshTarget.DEFAULT_FORWARD_PORT.toString())
                }
            }
            // Auth-driven visibility is restored first, then the edge hides what
            // it does not use; the other order left the password field hidden
            // after switching back to a VPS.
            refreshAuthUi()
            refreshProviderUi()
        }
        authPill.setOnClickListener {
            auth = if (auth == "key") "password" else "key"
            refreshAuthUi()
        }
        generatePill.setOnClickListener {
            val server = client.server ?: return@setOnClickListener
            Thread({
                val raw = runCatching { server.sshGenerateKeyJson() }.getOrNull()
                val parsed = raw?.let { JsonParser.parseObjectOrNull(it) }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (parsed?.get("ok") == true) {
                        generatedPrivate = parsed["privateKeyText"] as? String
                        publicLine = parsed["publicKeyLine"] as? String
                        privateKeyInput.setText("")
                        publicText.text = publicLine ?: getString(R.string.ssh_public_line)
                        toast(getString(R.string.ssh_key_generated))
                    } else {
                        toast(getString(R.string.ssh_key_generate_failed))
                    }
                }
            }, "grom-ssh-keygen").start()
        }

        column.addView(providerPill)
        column.addView(labelInput)
        column.addView(hostInput)
        column.addView(portInput)
        column.addView(userInput)
        column.addView(authPill)
        column.addView(passwordInput)
        column.addView(privateKeyInput)
        column.addView(generatePill)
        column.addView(publicText)
        column.addView(noteText)
        column.addView(forwardInput)
        column.addView(text(getString(R.string.ssh_forward_note), 10f, palette.muted))
        column.addView(tokenInput)
        column.addView(tokenNote)
        column.addView(edgeNote)
        refreshAuthUi()
        refreshProviderUi()

        val scroll = ScrollView(this).apply { addView(column) }
        val dialog = AlertDialog.Builder(this)
            .setTitle(
                if (existing == null) R.string.dialog_ssh_add else R.string.dialog_ssh_edit
            )
            .setView(scroll)
            .setPositiveButton(R.string.dialog_save, null)
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val id = existing?.get("id") as? String
                val edge = provider == "pinggy"
                val privateText = when {
                    edge || auth != "key" -> null
                    !generatedPrivate.isNullOrBlank() -> generatedPrivate
                    privateKeyInput.text.isNotBlank() -> privateKeyInput.text.toString()
                    else -> null
                }
                // `configured` is true for an edge because the edge needs no
                // operator credential. When the operator turns that target back
                // into a VPS, the stored login credential is a different thing
                // and there may be none: treating the edge's "configured" as a
                // kept password let this dialog accept an empty field, and the
                // store then refused the save after the dialog had closed.
                val unchangedAuth = existing != null && existingAuth == auth &&
                    existing["provider"] != "pinggy" &&
                    existing["configured"] == true
                // An edge needs no credential from the operator: the store
                // supplies the placeholder password and the token is optional
                // (D137). Asking here would be asking for nothing.
                if (!edge && auth == "key" && privateText == null && !unchangedAuth) {
                    toast(getString(R.string.ssh_key_required))
                    return@setOnClickListener
                }
                if (!edge && auth == "password" &&
                    passwordInput.text.isBlank() && !unchangedAuth
                ) {
                    toast(getString(R.string.ssh_password_required))
                    return@setOnClickListener
                }
                val draft = linkedMapOf<String, Any?>(
                    "provider" to provider,
                    "label" to labelInput.text.toString(),
                    "host" to hostInput.text.toString(),
                    "port" to (
                        portInput.text.toString().toIntOrNull() ?: if (edge) 443 else 22
                        ),
                    "username" to userInput.text.toString(),
                    "auth" to if (edge) "password" else auth,
                    "forwardPort" to (
                        forwardInput.text.toString().toIntOrNull() ?: if (edge) 0 else 47002
                        ),
                    "enabled" to true
                )
                if (id != null) draft["id"] = id
                if (privateText != null) draft["privateKey"] = privateText
                if (!edge && auth == "password" && passwordInput.text.isNotBlank()) {
                    draft["password"] = passwordInput.text.toString()
                }
                // An empty field means "keep the stored token", exactly like the
                // password field: the value is never echoed back to be edited.
                if (edge && tokenInput.text.isNotBlank()) {
                    draft["token"] = tokenInput.text.toString().trim()
                }
                saveTarget(draft)
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun saveTarget(draft: Map<String, Any?>) {
        val server = client.server
        if (server == null) {
            toast(getString(R.string.toast_not_bound, getString(R.string.ssh_add)))
            return
        }
        val body = Json.encode(draft)
        Thread({
            val outcome = runCatching { server.sshSaveTarget(body) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                outcome.fold(
                    onSuccess = {
                        toast(getString(R.string.ssh_saved))
                        refreshNow()
                    },
                    onFailure = { failure ->
                        toast(
                            failure.message?.removePrefix("GROM_E_")
                                ?: getString(R.string.ssh_state_failed)
                        )
                    }
                )
            }
        }, "grom-ssh-save").start()
    }

    // --------------------------------------------------------------- projects

    private fun renderProjects() {
        if (!::projectsList.isInitialized) return
        val list = (status?.get("projects") as? List<*>)
            ?.mapNotNull { it as? Map<*, *> }
            ?: emptyList()
        val signature = list.joinToString("|") {
            "${it["id"]}:${it["state"]}:${it["title"]}"
        }
        if (signature == lastProjectsSignature) return
        lastProjectsSignature = signature
        projectsList.removeAllViews()

        if (list.isEmpty()) {
            projectsList.addView(text(getString(R.string.projects_empty), 12f, palette.muted))
            return
        }
        for (project in list) {
            val alive = project["state"] == "alive"
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, dp(8))
                addView(lampView(if (alive) Lamp.ON else Lamp.OFF, palette))
            }
            val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val title = (project["title"] as? String) ?: (project["id"] as? String) ?: ""
            val version = (project["version"] as? String).orEmpty()
            column.addView(
                text(
                    if (version.isBlank()) title else "$title $version",
                    14f,
                    palette.onSurface,
                    Typeface.BOLD
                )
            )
            column.addView(
                text(
                    if (alive) getString(R.string.project_alive)
                    else getString(R.string.project_stale),
                    11f,
                    if (alive) palette.positive else palette.negative
                )
            )
            row.addView(
                column,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            projectsList.addView(row)

            // Two honest actions. There is no Start/Stop here: the engine does
            // not own the host app's lifecycle, so a button that claimed to
            // control it would be a lie (D61).
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(6))
            }
            actions.addView(
                pill(
                    value = getString(R.string.project_copy_details),
                    textColor = palette.onSurface,
                    fill = palette.background,
                    rippleColor = palette.ripple,
                    stroke = palette.border,
                    onClick = { copyProjectDetails(project) }
                )
            )
            actions.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) })
            actions.addView(
                pill(
                    value = getString(R.string.project_remove),
                    textColor = palette.negative,
                    fill = palette.background,
                    rippleColor = palette.ripple,
                    stroke = palette.border,
                    onClick = { confirmRemoveProject(project) }
                )
            )
            projectsList.addView(actions)
        }
        projectsList.addView(gap(4))
        projectsList.addView(text(getString(R.string.project_embedded_note), 10f, palette.muted))
        projectsList.addView(text(getString(R.string.project_actions_hint), 10f, palette.muted))
    }

    /** Copies the registration only: no key, no heartbeat timestamp, no host data. */
    private fun copyProjectDetails(project: Map<*, *>) {
        val details = buildString {
            appendLine("id: ${project["id"]}")
            appendLine("title: ${project["title"]}")
            appendLine("version: ${project["version"]}")
            appendLine("package: ${project["package"]}")
            appendLine("capabilities: ${(project["capabilities"] as? List<*>)?.joinToString(",")}")
            append("state: ${project["state"]}")
        }
        val clipboard = getSystemService(ClipboardManager::class.java)
        if (clipboard == null) {
            toast(getString(R.string.toast_invite_copy_failed))
            return
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("grom-project", details))
        toast(getString(R.string.project_details_copied))
    }

    /**
     * Removing a live project is only temporary: the host re-announces itself at
     * its next heartbeat. The dialog says so instead of implying a revocation.
     */
    private fun confirmRemoveProject(project: Map<*, *>) {
        val id = (project["id"] as? String).orEmpty()
        val title = (project["title"] as? String) ?: id
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.project_remove_title, title))
            .setMessage(R.string.project_remove_body)
            .setPositiveButton(R.string.project_remove) { _, _ ->
                val server = client.server
                if (server == null) {
                    toast(getString(R.string.toast_not_bound, getString(R.string.project_remove)))
                    return@setPositiveButton
                }
                try {
                    server.removeProject(id)
                    toast(getString(R.string.project_removed))
                    lastProjectsSignature = null
                    handler.postDelayed({ refreshNow() }, 300)
                } catch (failure: IllegalStateException) {
                    toast(
                        getString(
                            R.string.toast_error,
                            getString(R.string.project_remove),
                            failure.message ?: failure.javaClass.simpleName
                        )
                    )
                } catch (failure: android.os.RemoteException) {
                    toast(getString(R.string.toast_server_gone, getString(R.string.project_remove)))
                }
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    // --------------------------------------------------------------- behaviour

    private fun bind() {
        disconnectReason = null
        client.bind(object : GromClient.Listener {
            override fun onConnected(apiVersion: Int) {
                connected = true
                refreshNow()
            }

            override fun onDisconnected(reason: String) {
                connected = false
                disconnectReason = reason
                render()
            }
        })
        render()
    }

    private fun startServer() {
        stoppedByOperator = false
        startForegroundService(Intent(this, app.grom.server.service.GromService::class.java))
        handler.postDelayed({
            if (!connected) bind() else refreshNow()
        }, 350)
    }

    private fun stopServer() {
        stoppedByOperator = true
        client.unbind()
        connected = false
        status = null
        sshTargets = emptyList()
        sshPublicUrl = null
        stopService(Intent(this, app.grom.server.service.GromService::class.java))
        render()
    }

    private fun refreshNow() {
        if (!connected) return
        status = JsonParser.parseObjectOrNull(client.call("{}") { it.statusJson() })
        val ssh = JsonParser.parseObjectOrNull(client.call("{}") { it.sshStatusJson() })
        sshAvailable = ssh?.get("available") == true
        // D137/D142: the address of the one live public tunnel, if exactly one
        // is up. It is the only source the connect card may take a public URL
        // from; nothing is constructed locally.
        sshPublicUrl = (ssh?.get("publicUrl") as? String)?.takeIf { it.isNotBlank() }
        sshTargets = (ssh?.get("targets") as? List<*>)
            ?.mapNotNull { it as? Map<*, *> }
            ?.map { raw -> raw.entries.filter { it.key is String }
                .associate { it.key as String to it.value } }
            ?: emptyList()
        render()
    }

    private fun invoke(label: String, block: (IGromServer) -> Unit) {
        val server = client.server
        if (server == null) {
            toast(getString(R.string.toast_not_bound, label))
            return
        }
        try {
            block(server)
            toast(getString(R.string.toast_ok, label))
        } catch (failure: IllegalStateException) {
            toast(getString(R.string.toast_error, label, failure.message ?: failure.javaClass.simpleName))
        } catch (failure: SecurityException) {
            toast(getString(R.string.toast_forbidden, label))
        } catch (failure: android.os.RemoteException) {
            toast(getString(R.string.toast_server_gone, label))
        }
        handler.postDelayed({ refreshNow() }, 300)
    }

    // ------------------------------------------------------------ hosted apps

    /**
     * Hosted Node programs (D126).
     *
     * The section is a view of the server's own document: every lamp is a
     * measurement, and an action is one exact word sent to the manager. The
     * screen never decides that a program is healthy or that a port is free.
     */
    private fun buildAppsSection(body: LinearLayout) {
        body.addView(text(getString(R.string.apps_hint), 12f, palette.muted))
        body.addView(gap(10))
        appsRuntime = text("", 12f, palette.muted)
        body.addView(appsRuntime)
        appsSummary = text("", 13f, palette.muted)
        body.addView(gap(2))
        body.addView(appsSummary)
        body.addView(divider(palette))
        appsList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        body.addView(appsList)
        body.addView(divider(palette))
        body.addView(
            actionRow(getString(R.string.apps_add), getString(R.string.apps_add_sub), palette) {
                showAddAppDialog()
            }
        )
        body.addView(
            actionRow(getString(R.string.apps_stage), getString(R.string.apps_stage_sub), palette) {
                pickRelease()
            }
        )
        body.addView(
            actionRow(getString(R.string.apps_stage_url), getString(R.string.apps_stage_url_sub), palette) {
                showStageUrlDialog()
            }
        )
    }

    private fun renderApps() {
        if (!::appsList.isInitialized) return
        val block = status?.get("apps") as? Map<*, *>
        val view = AppsModel.view(block) { state -> appsStateLabel(state) }
        val signature = view.rows.joinToString("|") {
            "${it.id}:${it.state}:${it.port}:${it.lamp}:${it.secretUnreadable.size}"
        } + "|" + view.runtimeMissing + "|" + view.loadError + "|" + view.wakeLock
        if (signature == lastAppsSignature) return
        lastAppsSignature = signature

        appsSummary.text = view.summary
        val note = when {
            view.runtimeMissing -> getString(R.string.apps_runtime_missing)
            view.loadError != null -> getString(R.string.apps_load_error, view.loadError)
            view.wakeLock -> getString(R.string.apps_awake)
            else -> ""
        }
        appsRuntime.text = note
        appsRuntime.visibility = if (note.isEmpty()) View.GONE else View.VISIBLE

        appsList.removeAllViews()
        if (view.rows.isEmpty()) {
            appsList.addView(
                text(getString(R.string.apps_empty), 13f, palette.muted).apply {
                    setPadding(0, dp(10), 0, dp(10))
                }
            )
        }
        for (row in view.rows) {
            val line = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10), 0, dp(10))
                isClickable = true
                isFocusable = true
                setOnClickListener { showAppDialog(row) }
            }
            line.addView(lampView(row.lamp, palette))
            line.addView(gap(10))
            val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            column.addView(text(row.title, 15f, palette.onSurface))
            column.addView(text(row.detail, 11f, palette.muted))
            line.addView(column)
            appsList.addView(line)
            appsList.addView(divider(palette))
        }
    }

    private fun appsStateLabel(state: String): String = when (state) {
        "RUNNING" -> getString(R.string.apps_state_running)
        "STARTING" -> getString(R.string.apps_state_starting)
        "STOPPING" -> getString(R.string.apps_state_stopping)
        "STOPPED" -> getString(R.string.apps_state_stopped)
        "BACKOFF" -> getString(R.string.apps_state_backoff)
        "QUARANTINED" -> getString(R.string.apps_state_quarantined)
        else -> state
    }

    private fun showAppDialog(row: AppsModel.Row) {
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        if (row.state == "RUNNING" || row.state == "BACKOFF") {
            labels.add(getString(R.string.apps_action_stop))
            actions.add { appAction(getString(R.string.apps_action_stop), row.id, "stop") }
        } else {
            labels.add(getString(R.string.apps_action_start))
            actions.add { appAction(getString(R.string.apps_action_start), row.id, "start") }
        }
        labels.add(getString(R.string.apps_action_restart))
        actions.add { appAction(getString(R.string.apps_action_restart), row.id, "restart") }
        labels.add(getString(R.string.apps_action_logs))
        actions.add { showAppLogs(row.id) }
        labels.add(getString(R.string.apps_action_backup))
        actions.add { appBackup(row.id, false) }
        labels.add(getString(R.string.apps_action_backup_code))
        actions.add { appBackup(row.id, true) }
        labels.add(getString(R.string.apps_action_restore))
        actions.add { showAppBackups(row.id) }
        labels.add(getString(R.string.apps_action_releases))
        actions.add { showReleases(row.id) }
        labels.add(getString(R.string.apps_action_gate))
        actions.add { runGate(row.id) }
        labels.add(getString(R.string.apps_action_uninstall))
        actions.add { confirmUninstall(row.id, row.title) }

        AlertDialog.Builder(this)
            .setTitle(row.title)
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .setNegativeButton(R.string.apps_no, null)
            .show()
    }

    private fun appAction(label: String, id: String, action: String) {
        val body = Json.encode(mapOf("id" to id, "action" to action))
        appsCall(label, body) { server, json -> server.appsActionJson(json) }
    }

    private fun appBackup(id: String, includeCode: Boolean) {
        val body = Json.encode(mapOf("id" to id, "includeCode" to includeCode))
        appsCall(getString(R.string.apps_action_backup), body) { server, json ->
            server.appsBackupJson(json)
        }
    }

    private fun showAppLogs(id: String) {
        val server = client.server
        if (server == null) {
            toast(getString(R.string.toast_not_bound, getString(R.string.apps_action_logs)))
            return
        }
        val body = Json.encode(mapOf("id" to id, "limit" to 200))
        Thread {
            val doc = runCatching { server.appsLogsJson(body) }.getOrNull()
            val lines = (JsonParser.parseObjectOrNull(doc ?: "")?.get("lines") as? List<*>)
                ?.mapNotNull { it as? Map<*, *> }
                ?.mapNotNull { it["text"] as? String }
                ?: emptyList()
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle(getString(R.string.apps_logs_title, id))
                    .setMessage(
                        if (lines.isEmpty()) getString(R.string.apps_logs_empty)
                        else lines.joinToString("\n")
                    )
                    .setPositiveButton(R.string.apps_close, null)
                    .show()
            }
        }.start()
    }

    @Suppress("UNCHECKED_CAST")
    private fun showAppBackups(id: String) {
        val server = client.server
        if (server == null) {
            toast(getString(R.string.toast_not_bound, getString(R.string.apps_action_restore)))
            return
        }
        val body = Json.encode(mapOf("id" to id))
        Thread {
            val doc = runCatching { server.appsBackupsJson(body) }.getOrNull()
            val archives = (JsonParser.parseObjectOrNull(doc ?: "")?.get("archives") as? List<*>)
                ?.mapNotNull { it as? Map<*, *> }
                ?: emptyList()
            runOnUiThread {
                if (archives.isEmpty()) {
                    AlertDialog.Builder(this)
                        .setTitle(getString(R.string.apps_backups_title, id))
                        .setMessage(getString(R.string.apps_backups_empty))
                        .setPositiveButton(R.string.apps_close, null)
                        .show()
                    return@runOnUiThread
                }
                val labels = archives.map { raw ->
                    val name = raw["name"] as? String ?: "?"
                    val kb = ((raw["bytes"] as? Number)?.toLong() ?: 0L) / 1024
                    getString(R.string.apps_backup_size, name, kb)
                }
                AlertDialog.Builder(this)
                    .setTitle(getString(R.string.apps_backups_title, id))
                    .setItems(labels.toTypedArray()) { _, which ->
                        val name = archives[which]["name"] as? String ?: return@setItems
                        confirmRestore(id, name)
                    }
                    .setNegativeButton(R.string.apps_close, null)
                    .show()
            }
        }.start()
    }

    private fun confirmRestore(id: String, name: String) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.apps_restore_confirm_title))
            .setMessage(getString(R.string.apps_restore_confirm_body))
            .setPositiveButton(R.string.apps_yes) { _, _ ->
                val body = Json.encode(mapOf("id" to id, "name" to name, "replace" to true))
                appsCall(getString(R.string.apps_action_restore), body) { server, json ->
                    server.appsRestoreJson(json)
                }
            }
            .setNegativeButton(R.string.apps_no, null)
            .show()
    }

    private fun confirmUninstall(id: String, title: String) {
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.apps_uninstall_confirm_title, title))
            .setMessage(getString(R.string.apps_uninstall_confirm_body))
            .setPositiveButton(R.string.apps_yes) { _, _ ->
                appAction(getString(R.string.apps_action_uninstall), id, "uninstall")
            }
            .setNegativeButton(R.string.apps_no, null)
            .show()
    }

    private fun showAddAppDialog() {
        val input = EditText(this).apply {
            hint = getString(R.string.apps_add_hint)
            setTextColor(palette.onSurface)
            setHintTextColor(palette.muted)
            setTextSize(12f)
            typeface = Typeface.MONOSPACE
            gravity = Gravity.TOP or Gravity.START
            minLines = 6
        }
        val scroll = ScrollView(this).apply { addView(input) }
        AlertDialog.Builder(this)
            .setTitle(R.string.apps_add)
            .setView(scroll)
            .setPositiveButton(R.string.apps_install) { _, _ ->
                val body = input.text.toString().trim()
                if (body.isEmpty()) {
                    toast(getString(R.string.apps_refused, getString(R.string.apps_install), "EMPTY"))
                    return@setPositiveButton
                }
                appsCall(getString(R.string.apps_install), body) { server, json ->
                    server.appsInstallJson(json)
                }
            }
            .setNegativeButton(R.string.apps_no, null)
            .show()
    }

    // ------------------------------------------------------- release picker (D145)

    /**
     * Opens the system picker for one archive (API 14, D145).
     *
     * `ACTION_GET_CONTENT` with `CATEGORY_OPENABLE` is what every file manager
     * answers without a storage permission: the operator choosing a file *is*
     * the grant, and it is granted to this app's uid, so the service can open
     * the same document later without one. Nothing is read here — the URI is
     * handed to the dialog, and only "Stage" opens it.
     */
    private fun pickRelease() {
        if (installedProgramIds().isEmpty()) {
            toast(getString(R.string.apps_empty))
            return
        }
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = StagePick.MIME
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_MIME_TYPES, StagePick.MIME_TYPES)
        }
        val opened = runCatching { startActivityForResult(intent, REQUEST_PICK_ZIP) }
        if (opened.isFailure) toast(getString(R.string.apps_pick_unavailable))
    }

    /**
     * The picker's answer. A cancelled pick is silent; a result that is not a
     * `content://` document is refused here, with the same shape the service
     * checks, instead of becoming a Binder refusal a moment later.
     */
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_PICK_ZIP) return
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        if (!StagePick.acceptsUri(uri.toString())) {
            toast(getString(R.string.apps_pick_invalid))
            return
        }
        showStageDialog(uri)
    }

    /** The program ids the last measured status published, in the list's order. */
    private fun installedProgramIds(): List<String> =
        ((status?.get("apps") as? Map<*, *>)?.get("apps") as? List<*>)
            ?.mapNotNull { it as? Map<*, *> }
            ?.mapNotNull { it["id"] as? String }
            ?: emptyList()

    /**
     * The provider's own display name, or null.
     *
     * It is a *name*, never a path: the archive is already open-able by URI, and
     * this value only titles the dialog and labels the log line.
     */
    private fun pickedDisplayName(uri: Uri): String? = runCatching {
        contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index < 0 || !cursor.moveToFirst()) null else cursor.getString(index)
            }
    }.getOrNull()

    /**
     * Names the program and the version, then stages the picked archive.
     *
     * The version field starts from the archive's own name when that name ends
     * in a version (a suggestion only), and a rejected version keeps the dialog
     * open with what was typed — the same rule the app-key dialog follows.
     */
    private fun showStageDialog(uri: Uri) {
        val ids = installedProgramIds()
        if (ids.isEmpty()) {
            toast(getString(R.string.apps_empty))
            return
        }
        val fileName = pickedDisplayName(uri)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        body.addView(
            text(
                getString(R.string.apps_stage_file, StagePick.displayName(fileName)),
                12f,
                palette.muted
            )
        )
        body.addView(gap(8))
        val program = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@GromActivity,
                android.R.layout.simple_spinner_item,
                ids
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        }
        body.addView(program)
        body.addView(gap(8))
        val versionInput = EditText(this).apply {
            hint = getString(R.string.apps_stage_version_hint)
            setText(StagePick.defaultVersion(fileName))
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT
        }
        body.addView(versionInput)
        body.addView(gap(8))
        body.addView(text(getString(R.string.apps_stage_note), 11f, palette.muted))
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.apps_stage_title)
            .setView(ScrollView(this).apply { addView(body) })
            .setPositiveButton(R.string.apps_stage_do, null)
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val version = StagePick.version(versionInput.text.toString())
                if (version == null) {
                    toast(getString(R.string.apps_stage_bad_version))
                    return@setOnClickListener
                }
                val id = (program.selectedItem as? String) ?: ids.first()
                dialog.dismiss()
                stagePicked(id, version, uri, fileName)
            }
        }
        dialog.show()
    }

    /**
     * Stages and then offers the deploy.
     *
     * Staging only produces `releases/<version>.staging/`; nothing runs until a
     * deploy measures it. The two stay two actions because a candidate the
     * operator never deployed is a tree they may want to inspect — but the
     * follow-up question is asked here, so the flow finishes on the phone.
     */
    private fun stagePicked(id: String, version: String, uri: Uri, fileName: String?) {
        val server = client.server
        if (server == null) {
            toast(getString(R.string.toast_not_bound, getString(R.string.apps_stage_do)))
            return
        }
        toast(getString(R.string.apps_stage_running, version))
        val body = StagePick.stageBody(id, version, uri.toString(), fileName)
        Thread {
            val result = runCatching { server.appsStageJson(body) }
            runOnUiThread {
                result.fold(
                    onSuccess = { doc ->
                        val map = JsonParser.parseObjectOrNull(doc)
                        if (map?.get("ok") == false) {
                            toast(
                                getString(
                                    R.string.apps_refused,
                                    getString(R.string.apps_stage_do),
                                    (map["code"] as? String) ?: "?"
                                )
                            )
                        } else {
                            val files = (map?.get("files") as? Number)?.toInt() ?: 0
                            val bytes = (map?.get("bytes") as? Number)?.toLong() ?: 0L
                            toast(
                                resources.getQuantityString(
                                    R.plurals.apps_stage_ok,
                                    files,
                                    version,
                                    files,
                                    maxOf(1L, bytes / 1024)
                                )
                            )
                            askDeploy(id, version)
                        }
                        refreshNow()
                    },
                    onFailure = { failure ->
                        toast(
                            getString(
                                R.string.toast_error,
                                getString(R.string.apps_stage_do),
                                failure.message ?: failure.javaClass.simpleName
                            )
                        )
                        refreshNow()
                    }
                )
            }
        }.start()
    }

    private fun askDeploy(id: String, version: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.apps_deploy_title)
            .setMessage(getString(R.string.apps_deploy_ask, version, id))
            .setPositiveButton(R.string.apps_deploy_do) { _, _ -> deployStaged(id, version) }
            .setNegativeButton(R.string.apps_later, null)
            .show()
    }

    /**
     * Runs the deploy transaction, then says whether the candidate proved itself.
     *
     * A deploy can spend two health-gate windows, so it gets its own thread and
     * its own message; the refresh shows the measured state, not a guess.
     */
    private fun deployStaged(id: String, version: String) {
        val server = client.server
        if (server == null) {
            toast(getString(R.string.toast_not_bound, getString(R.string.apps_deploy_do)))
            return
        }
        val body = StagePick.deployBody(id, version)
        Thread {
            val result = runCatching { server.appsDeployJson(body) }
            runOnUiThread {
                result.fold(
                    onSuccess = { doc ->
                        val map = JsonParser.parseObjectOrNull(doc)
                        if (map?.get("ok") == true) {
                            toast(getString(R.string.apps_deploy_ok, version))
                        } else {
                            toast(
                                getString(
                                    R.string.apps_refused,
                                    getString(R.string.apps_deploy_do),
                                    (map?.get("code") as? String) ?: "?"
                                )
                            )
                        }
                        refreshNow()
                    },
                    onFailure = { failure ->
                        toast(
                            getString(
                                R.string.toast_error,
                                getString(R.string.apps_deploy_do),
                                failure.message ?: failure.javaClass.simpleName
                            )
                        )
                        refreshNow()
                    }
                )
            }
        }.start()
    }

    // ------------------------------------------- releases, rollback, gate (D147)

    /**
     * Shows the stored releases and the two pointers.
     *
     * The list is a reading of `appsReleasesJson`: a version is named a
     * "current" or a "previous" only when the server's own pointer says so, and
     * a rollback is offered only when there is a previous release. The model
     * decides both, so the dialog cannot invent a state.
     */
    private fun showReleases(id: String) {
        val server = client.server
        if (server == null) {
            toast(getString(R.string.toast_not_bound, getString(R.string.apps_action_releases)))
            return
        }
        Thread {
            val doc = runCatching { server.appsReleasesJson(ReleaseModel.releasesBody(id)) }.getOrNull()
            val parsed = JsonParser.parseObjectOrNull(doc ?: "")
            val view = ReleaseModel.view(parsed)
            val lines = view?.rows?.map { row ->
                getString(R.string.apps_release_row, row.version, releaseMarkers(row))
            } ?: emptyList()
            val message = when {
                view == null ->
                    getString(
                        R.string.apps_refused,
                        getString(R.string.apps_action_releases),
                        (parsed?.get("code") as? String) ?: "?"
                    )
                lines.isEmpty() -> getString(R.string.apps_releases_empty)
                view.broken -> lines.joinToString("\n") + "\n" + getString(R.string.apps_releases_broken)
                else -> lines.joinToString("\n")
            }
            runOnUiThread {
                val builder = AlertDialog.Builder(this)
                    .setTitle(getString(R.string.apps_releases_title, id))
                    .setMessage(message)
                    .setNegativeButton(R.string.apps_close, null)
                if (view?.canRollback == true) {
                    builder.setPositiveButton(R.string.apps_action_rollback) { _, _ -> confirmRollback(id) }
                }
                builder.show()
            }
        }.start()
    }

    /** The pointer words for one row, from the server's document only. */
    private fun releaseMarkers(row: ReleaseModel.Row): String {
        val parts = ArrayList<String>(3)
        if (row.current) parts.add(getString(R.string.apps_release_current))
        if (row.previous) parts.add(getString(R.string.apps_release_previous))
        parts.add(
            getString(
                if (row.proven) R.string.apps_release_proven else R.string.apps_release_unproven
            )
        )
        return parts.joinToString(" \u00b7 ")
    }

    /**
     * Confirms a rollback by naming both versions.
     *
     * The confirmation is built from the same document the list read, so it
     * names the release the server will actually restore; "there is no previous
     * release" is answered here instead of sending a request the engine is
     * certain to refuse.
     */
    private fun confirmRollback(id: String) {
        val server = client.server
        if (server == null) {
            toast(getString(R.string.toast_not_bound, getString(R.string.apps_action_rollback)))
            return
        }
        Thread {
            val doc = runCatching { server.appsReleasesJson(ReleaseModel.releasesBody(id)) }.getOrNull()
            val parsed = JsonParser.parseObjectOrNull(doc ?: "")
            val view = ReleaseModel.view(parsed)
            runOnUiThread {
                // A failed read is not "there is no previous release": the two
                // need different repairs, and one of them is not a rollback.
                if (view == null) {
                    toast(
                        getString(
                            R.string.apps_refused,
                            getString(R.string.apps_action_rollback),
                            (parsed?.get("code") as? String) ?: "?"
                        )
                    )
                    return@runOnUiThread
                }
                val previous = view.previous
                if (previous == null) {
                    toast(getString(R.string.apps_rollback_none))
                    return@runOnUiThread
                }
                AlertDialog.Builder(this)
                    .setTitle(R.string.apps_rollback_title)
                    .setMessage(
                        getString(R.string.apps_rollback_ask, view.current ?: "?", previous)
                    )
                    .setPositiveButton(R.string.apps_rollback_do) { _, _ -> rollbackTo(id) }
                    .setNegativeButton(R.string.apps_no, null)
                    .show()
            }
        }.start()
    }

    /** Runs the rollback, on its own thread because it stops and restarts the program. */
    private fun rollbackTo(id: String) {
        val server = client.server
        if (server == null) {
            toast(getString(R.string.toast_not_bound, getString(R.string.apps_action_rollback)))
            return
        }
        val body = ReleaseModel.rollbackBody(id)
        Thread {
            val result = runCatching { server.appsRollbackJson(body) }
            runOnUiThread {
                result.fold(
                    onSuccess = { doc ->
                        val map = JsonParser.parseObjectOrNull(doc)
                        if (map?.get("ok") == true) {
                            toast(getString(R.string.apps_rollback_ok, (map["version"] as? String) ?: "?"))
                        } else {
                            toast(
                                getString(
                                    R.string.apps_refused,
                                    getString(R.string.apps_action_rollback),
                                    (map?.get("code") as? String) ?: "?"
                                )
                            )
                        }
                        refreshNow()
                    },
                    onFailure = { failure ->
                        toast(
                            getString(
                                R.string.toast_error,
                                getString(R.string.apps_action_rollback),
                                failure.message ?: failure.javaClass.simpleName
                            )
                        )
                        refreshNow()
                    }
                )
            }
        }.start()
    }

    /**
     * Runs the deploy health gate and shows the measured verdict.
     *
     * It can hold the program's health endpoint open for the whole grace
     * window, so it runs off the UI thread and reports the outcome word the
     * engine chose — never a guess assembled from "ok".
     */
    private fun runGate(id: String) {
        val server = client.server
        if (server == null) {
            toast(getString(R.string.toast_not_bound, getString(R.string.apps_action_gate)))
            return
        }
        val body = ReleaseModel.gateBody(id)
        Thread {
            val result = runCatching { server.appsGateJson(body) }
            runOnUiThread {
                result.fold(
                    onSuccess = { doc ->
                        val map = JsonParser.parseObjectOrNull(doc)
                        val gate = ReleaseModel.gate(map)
                        if (gate == null) {
                            toast(
                                getString(
                                    R.string.apps_refused,
                                    getString(R.string.apps_action_gate),
                                    (map?.get("code") as? String) ?: "?"
                                )
                            )
                        } else {
                            val label = gateOutcomeLabel(gate.outcome)
                            val measure = if (gate.probes != null && gate.successes != null) {
                                resources.getQuantityString(
                                    R.plurals.apps_gate_measure,
                                    gate.probes,
                                    gate.successes,
                                    gate.probes,
                                    gate.elapsedMs ?: 0L
                                )
                            } else {
                                ""
                            }
                            AlertDialog.Builder(this)
                                .setTitle(R.string.apps_gate_title)
                                .setMessage(
                                    if (measure.isEmpty()) label
                                    else getString(R.string.apps_gate_summary, label, measure)
                                )
                                .setPositiveButton(R.string.apps_close, null)
                                .show()
                        }
                        refreshNow()
                    },
                    onFailure = { failure ->
                        toast(
                            getString(
                                R.string.toast_error,
                                getString(R.string.apps_action_gate),
                                failure.message ?: failure.javaClass.simpleName
                            )
                        )
                        refreshNow()
                    }
                )
            }
        }.start()
    }

    /** The one sentence for a measured outcome; an unknown word stays unknown. */
    private fun gateOutcomeLabel(outcome: String?): String = when (ReleaseModel.outcomeKey(outcome)) {
        "passed" -> getString(R.string.apps_gate_passed)
        "failed" -> getString(R.string.apps_gate_failed)
        "timed_out" -> getString(R.string.apps_gate_timed_out)
        "unstable" -> getString(R.string.apps_gate_unstable)
        else -> getString(R.string.apps_gate_unknown, outcome ?: "?")
    }

    // --------------------------------------------------- install from a URL (D146)

    /**
     * Names the program, the version and an HTTPS URL, then stages the fetch.
     *
     * The screen checks the scheme before sending and keeps the dialog open on
     * a rejection, exactly as the file picker does. The URL is never echoed
     * back: a query string can carry a signed credential, so the dialog says
     * nothing about it and the engine's label is the host.
     */
    private fun showStageUrlDialog() {
        val ids = installedProgramIds()
        if (ids.isEmpty()) {
            toast(getString(R.string.apps_empty))
            return
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val program = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@GromActivity,
                android.R.layout.simple_spinner_item,
                ids
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        }
        body.addView(program)
        body.addView(gap(8))
        val urlInput = EditText(this).apply {
            hint = getString(R.string.apps_stage_url_hint)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        body.addView(urlInput)
        body.addView(gap(8))
        val versionInput = EditText(this).apply {
            hint = getString(R.string.apps_stage_version_hint)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT
        }
        body.addView(versionInput)
        body.addView(gap(8))
        body.addView(text(getString(R.string.apps_stage_url_note), 11f, palette.muted))
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.apps_stage_url_title)
            .setView(ScrollView(this).apply { addView(body) })
            .setPositiveButton(R.string.apps_stage_do, null)
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val version = StagePick.version(versionInput.text.toString())
                if (version == null) {
                    toast(getString(R.string.apps_stage_bad_version))
                    return@setOnClickListener
                }
                val url = urlInput.text.toString().trim()
                if (!StagePick.acceptsUrl(url)) {
                    toast(getString(R.string.apps_stage_url_bad))
                    return@setOnClickListener
                }
                val id = (program.selectedItem as? String) ?: ids.first()
                dialog.dismiss()
                stageFromUrl(id, version, url)
            }
        }
        dialog.show()
    }

    /**
     * Fetches and stages, then offers the deploy — the same two steps as the
     * picker path. Staging produces a candidate; only a deploy measures it.
     */
    private fun stageFromUrl(id: String, version: String, url: String) {
        val server = client.server
        if (server == null) {
            toast(getString(R.string.toast_not_bound, getString(R.string.apps_stage_do)))
            return
        }
        // The URL itself is never echoed; the host is the one part of it that
        // is safe to show and useful to confirm.
        toast(getString(R.string.apps_stage_url_running, version, StagePick.urlHost(url)))
        val body = StagePick.stageUrlBody(id, version, url)
        Thread {
            val result = runCatching { server.appsStageUrlJson(body) }
            runOnUiThread {
                result.fold(
                    onSuccess = { doc ->
                        val map = JsonParser.parseObjectOrNull(doc)
                        if (map?.get("ok") == false) {
                            toast(
                                getString(
                                    R.string.apps_refused,
                                    getString(R.string.apps_stage_do),
                                    (map["code"] as? String) ?: "?"
                                )
                            )
                        } else {
                            val files = (map?.get("files") as? Number)?.toInt() ?: 0
                            val bytes = (map?.get("bytes") as? Number)?.toLong() ?: 0L
                            toast(
                                resources.getQuantityString(
                                    R.plurals.apps_stage_ok,
                                    files,
                                    version,
                                    files,
                                    maxOf(1L, bytes / 1024)
                                )
                            )
                            askDeploy(id, version)
                        }
                        refreshNow()
                    },
                    onFailure = { failure ->
                        toast(
                            getString(
                                R.string.toast_error,
                                getString(R.string.apps_stage_do),
                                failure.message ?: failure.javaClass.simpleName
                            )
                        )
                        refreshNow()
                    }
                )
            }
        }.start()
    }

    /**
     * Runs one hosted-program call off the UI thread.
     *
     * A backup of a large database is not an instant Binder call, so the
     * screen waits for the answer and refreshes from the server instead of
     * assuming what changed.
     */
    private fun appsCall(label: String, body: String, call: (IGromServer, String) -> String) {        val server = client.server
        if (server == null) {
            toast(getString(R.string.toast_not_bound, label))
            return
        }
        Thread {
            val result = runCatching { call(server, body) }
            runOnUiThread {
                result.fold(
                    onSuccess = { doc ->
                        val map = JsonParser.parseObjectOrNull(doc)
                        val ok = map?.get("ok") != false
                        if (ok) {
                            toast(getString(R.string.toast_ok, label))
                        } else {
                            val code = (map?.get("code") as? String) ?: "?"
                            toast(getString(R.string.apps_refused, label, code))
                        }
                        refreshNow()
                    },
                    onFailure = { failure ->
                        toast(
                            getString(
                                R.string.toast_error,
                                label,
                                failure.message ?: failure.javaClass.simpleName
                            )
                        )
                    }
                )
            }
        }.start()
    }

    // -------------------------------------------------------------------- render

    /**
     * The alerts rows. `chatId`/`tokenSet` come from the Binder (status keeps
     * them off the data plane), while the lamp comes from the status block, so
     * only a measured delivery can turn it green.
     */
    private fun renderAlerts() {
        val block = status?.get("notifications") as? Map<*, *>
        val settings = client.call(null) {
            JsonParser.parseObjectOrNull(it.notifySettingsJson())
        }
        alertsChatId = (settings?.get("chatId") as? String).orEmpty()
        alertsTokenSet = settings?.get("tokenSet") == true
        alertsEnabled = block?.get("enabled") == true

        val signature = "${block?.get("enabled")}|${block?.get("configured")}|" +
            "${(block?.get("lastDelivery") as? Map<*, *>)?.get("ok")}|" +
            "$alertsChatId|$alertsTokenSet"
        if (signature == lastAlertsSignature) return
        lastAlertsSignature = signature

        val row = NotifyModel.row(block)
        alertsEnableRow.second.text =
            if (alertsEnabled) getString(R.string.ui_on) else getString(R.string.ui_off)
        alertsChatRow.second.text =
            alertsChatId.ifEmpty { getString(R.string.alerts_chat_not_set) }
        alertsTokenRow.second.text =
            if (alertsTokenSet) getString(R.string.alerts_token_set)
            else getString(R.string.alerts_token_not_set)
        alertsTestRow.second.text = getString(R.string.alerts_test)
        alertsStateRow.second.text = getString(row.valueRes)
        alertsDetail.text = if (row.detailRes != 0) getString(row.detailRes) else ""
        alertsLamp?.let { repaintLamp(it, row.lamp, palette) }
    }

    private fun render() {
        if (BuildConfig.GROMSERVER) {
            renderSuper()
            renderSsh()
            renderProjects()
            renderAlerts()
            renderFleet()
            renderDoctor()
            renderAi()
            renderApps()
        }
        val dashboard = DashboardModel.build(status)
        renderServing(dashboard)

        if (!BuildConfig.GROMSERVER) {
            stateView.text = getString(R.string.state_peripheral)
            stateView.setTextColor(palette.onSurface)
            detailView.text = getString(R.string.detail_peripheral)
            return
        }
        if (!connected) {
            stateView.text = getString(R.string.state_offline)
            stateView.setTextColor(palette.onSurface)
            detailView.text = disconnectReason?.let { getString(R.string.detail_ipc_reason, it) }
                ?: getString(R.string.detail_ipc_unbound)
            primaryAction.text = getString(R.string.action_start)
            renderRuntimeSection()
            return
        }

        stateView.text = when (dashboard.state) {
            "READY" -> getString(R.string.state_running)
            "STARTING" -> getString(R.string.state_starting)
            "MISSING_RUNTIME" -> getString(R.string.state_runtime_missing)
            "QUARANTINED" -> getString(R.string.state_quarantined)
            "STOPPED" -> getString(R.string.state_stopped)
            else -> getString(R.string.state_server)
        }
        stateView.setTextColor(
            when (dashboard.stateLamp) {
                Lamp.ON -> palette.positive
                Lamp.OFF -> palette.negative
                Lamp.UNKNOWN -> palette.onSurface
            }
        )
        detailView.text = when {
            dashboard.detail.isNotEmpty() -> dashboard.detail
            dashboard.state == "STARTING" -> getString(R.string.detail_starting)
            dashboard.state == "MISSING_RUNTIME" -> getString(R.string.detail_runtime_missing)
            dashboard.state == "STOPPED" -> getString(R.string.detail_stopped)
            dashboard.state == "QUARANTINED" -> getString(R.string.detail_quarantine_default)
            else -> ""
        }
        primaryAction.text = if (dashboard.state == "STOPPED") {
            getString(R.string.action_start)
        } else {
            getString(R.string.action_stop)
        }
        renderRuntimeSection()
    }

    private fun renderServing(dashboard: app.grom.server.ui.Dashboard) {
        for (row in dashboard.rows) {
            val views = servingViews[row.id] ?: continue
            repaintLamp(views.first, row.lamp, palette)
            views.second.text = row.value ?: getString(R.string.serve_none)
            views.second.setTextColor(
                when (row.lamp) {
                    Lamp.ON -> palette.positive
                    Lamp.OFF -> palette.negative
                    Lamp.UNKNOWN -> palette.muted
                }
            )
        }
    }

    private fun renderRuntimeSection() {
        if (!::runtimeTitle.isInitialized) return
        if (!BuildConfig.GROMSERVER) {
            runtimeTitle.text = getString(R.string.runtime_not_applicable)
            runtimeDetail.text = getString(R.string.runtime_install_server_role)
            return
        }
        val runtimePresent = status?.get("runtime") == "node"
        val pid = number("pid")
        if (runtimePresent) {
            runtimeTitle.text = if (pid > 0) {
                getString(R.string.runtime_ready)
            } else {
                getString(R.string.runtime_installed)
            }
            runtimeDetail.text = if (pid > 0) {
                getString(R.string.runtime_ready_detail, pid, number("restarts"), number("crashes"))
            } else {
                getString(R.string.runtime_no_process)
            }
        } else {
            val missing = status?.get("missing") as? String
            runtimeTitle.text = getString(R.string.runtime_missing_title)
            runtimeDetail.text = if (!missing.isNullOrEmpty()) {
                getString(R.string.runtime_missing_named, missing)
            } else {
                getString(R.string.runtime_missing_generic)
            }
        }
    }

    private fun renderUpdate() {
        when (val current = updateState) {
            UpdateState.Idle -> {
                updateTitle.text = getString(R.string.update_updates)
                updateDetail.text = getString(R.string.update_installed, BuildConfig.VERSION_NAME)
                updateAction.text = getString(R.string.update_check_now)
                updateAction.alpha = 1f
            }
            UpdateState.Checking -> {
                updateTitle.text = getString(R.string.update_checking_title)
                updateDetail.text = getString(R.string.update_checking_detail)
                updateAction.text = getString(R.string.update_checking_button)
                updateAction.alpha = 0.45f
            }
            UpdateState.Current -> {
                updateTitle.text = getString(R.string.update_current)
                updateDetail.text = getString(R.string.update_installed, BuildConfig.VERSION_NAME)
                updateAction.text = getString(R.string.update_check_again)
                updateAction.alpha = 1f
            }
            is UpdateState.Available -> {
                updateTitle.text = getString(R.string.update_available, current.release.version)
                val notes = current.release.notes.trim()
                updateDetail.text = if (notes.isEmpty()) {
                    getString(R.string.update_installed, BuildConfig.VERSION_NAME)
                } else {
                    notes
                }
                updateAction.text = if (current.release.apkUrl != null) {
                    getString(R.string.update_download)
                } else {
                    getString(R.string.update_open_release)
                }
                updateAction.alpha = 1f
            }
            is UpdateState.Failed -> {
                updateTitle.text = getString(R.string.update_failed)
                updateDetail.text = current.reason
                updateAction.text = getString(R.string.update_try_again)
                updateAction.alpha = 1f
            }
        }
    }

    private fun renderInvite() {
        if (!::inviteCodeView.isInitialized) return
        inviteCodeView.text = ReferralStore.code(this)
        val shares = ReferralStore.shares(this)
        inviteSharesView.text = if (shares == 0) {
            getString(R.string.invite_not_shared)
        } else {
            resources.getQuantityString(R.plurals.invite_shares, shares, shares)
        }
        inviteRedeemRow.second.text =
            ReferralStore.referrer(this) ?: getString(R.string.invite_none)
    }

    private fun inviteLink(): String =
        getString(R.string.invite_link, ReferralStore.code(this))

    private fun copyInviteLink() {
        val clipboard = getSystemService(ClipboardManager::class.java)
        if (clipboard == null) {
            toast(getString(R.string.toast_invite_copy_failed))
            return
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("grom-invite", inviteLink()))
        ReferralStore.recordShare(this)
        renderInvite()
        toast(getString(R.string.toast_invite_copied))
    }

    private fun shareInvite() {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.invite_share_subject))
            putExtra(Intent.EXTRA_TEXT, getString(R.string.invite_share_text, inviteLink()))
        }
        try {
            startActivity(Intent.createChooser(send, getString(R.string.invite_share_chooser)))
            ReferralStore.recordShare(this)
            renderInvite()
        } catch (_: Exception) {
            copyInviteLink()
        }
    }

    private fun showRedeemDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            hint = getString(R.string.dialog_invite_hint)
            setSingleLine()
            setText(ReferralStore.referrer(this@GromActivity) ?: "")
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.dialog_invite_title)
            .setMessage(R.string.dialog_invite_body)
            .setView(input)
            .setPositiveButton(R.string.dialog_save) { _, _ ->
                when (val result = ReferralStore.redeem(this, input.text.toString())) {
                    is ReferralStore.Redeem.Applied -> {
                        renderInvite()
                        toast(getString(R.string.toast_invite_saved, result.code))
                    }
                    ReferralStore.Redeem.OwnCode ->
                        toast(getString(R.string.toast_invite_own_code))
                    ReferralStore.Redeem.Invalid ->
                        toast(getString(R.string.toast_invite_invalid))
                }
            }
            .setNeutralButton(R.string.dialog_clear) { _, _ ->
                ReferralStore.clearReferrer(this)
                renderInvite()
                toast(getString(R.string.toast_invite_cleared))
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun checkForUpdates() {
        if (updateState is UpdateState.Checking) return
        updateState = UpdateState.Checking
        renderUpdate()
        val current = BuildConfig.VERSION_NAME
        val serverRole = BuildConfig.GROMSERVER
        Thread({
            val result = UpdateChecker.check(current, serverRole)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                updateState = result.fold(
                    onSuccess = { release ->
                        if (release == null) UpdateState.Current else UpdateState.Available(release)
                    },
                    onFailure = { failure ->
                        UpdateState.Failed(
                            failure.message ?: getString(R.string.update_unknown_failure)
                        )
                    }
                )
                renderUpdate()
            }
        }, "grom-update-check").start()
    }

    private fun openUrl(url: String?) {
        if (url.isNullOrEmpty()) {
            toast(getString(R.string.toast_no_download_link))
            return
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            toast(getString(R.string.toast_no_browser))
        }
    }

    // ------------------------------------------------------------------- helpers

    private fun state(): String? = status?.get("state") as? String

    private fun number(key: String): Long = (status?.get(key) as? Number)?.toLong() ?: -1L

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATIONS
            )
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val REFRESH_MS = 1_000L
        private const val REQUEST_NOTIFICATIONS = 47001

        /** The server network's Bluetooth/Wi-Fi-Direct runtime permissions (D104). */
        private const val REQUEST_MESH_PERMISSIONS = 47002

        /** The system picker behind "Deliver a release" (API 14, D145). */
        private const val REQUEST_PICK_ZIP = 47003

        /** The SSH port an ordinary VPS target is edited with; the default, not a rule. */
        private const val DEFAULT_SSH_PORT = 22

        /** The port a public-URL edge's form starts from, as the reference uses it (D137). */
        private const val EDGE_SSH_PORT = 443
    }
}

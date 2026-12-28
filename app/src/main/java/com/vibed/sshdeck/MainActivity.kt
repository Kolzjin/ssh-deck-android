package com.vibed.sshdeck

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.os.IBinder
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.coroutines.resume

class MainActivity : AppCompatActivity() {

    private lateinit var vault: CredentialVault
    private lateinit var gemini: GeminiClient
    private lateinit var skillSync: GitHubSkillSync

    private var service: SshDeckService? = null
    private var bound = false
    private var agentJob: Job? = null
    private var agentHandle: AgentHandle? = null

    private enum class Tab(val label: String) {
        RUN("Run"),
        FILES("Files"),
        LIBRARY("Library"),
        LOGS("Logs"),
        CONFIG("Config")
    }

    private enum class Mode(val label: String) {
        AI_CMD("AI Cmd"),
        AGENT("Agent")
    }

    private var activeTab = Tab.RUN
    private var mode = Mode.AI_CMD
    private var sessionAskpassSecret: String? = null
    private var askpassExpiresAtMs: Long = 0L
    private val askpassLeaseDurationMs: Long = 600_000L

    private lateinit var connDot: View
    private lateinit var hostsButton: Button
    private lateinit var connectBtn: Button
    private lateinit var pillSsh: TextView
    private lateinit var pillGemini: TextView
    private lateinit var pillGithub: TextView

    private lateinit var runTabView: View
    private lateinit var filesTabView: View
    private lateinit var libraryTabView: View
    private lateinit var logsTabView: View
    private lateinit var configTabView: View
    private lateinit var builderLogBox: EditText
    private lateinit var builderKindSpinner: Spinner
    private lateinit var builderNameBox: EditText
    private lateinit var builderAiPromptBox: EditText
    private lateinit var libraryListContainer: LinearLayout
    private var editingGitHubSkill: Skill? = null
    private var browsingRepoMode: Boolean = false
    private val tabButtons = HashMap<Tab, Button>()
    private val tabIndicators = HashMap<Tab, View>()

    private lateinit var consoleView: TextView
    private lateinit var consoleScroll: ScrollView
    private lateinit var inputBox: EditText
    private var stepsButton: Button? = null

    private lateinit var logsFullView: TextView
    private lateinit var logsFullScroll: ScrollView

    private lateinit var breadcrumbBar: LinearLayout
    private lateinit var fileListContainer: LinearLayout
    private lateinit var fileEditorTitle: TextView
    private lateinit var fileEditorView: EditText
    private lateinit var execToggleCb: CheckBox
    private var currentBrowsePath: String = ""
    private var currentEditingPath: String? = null

    private lateinit var configSummaryView: TextView

    private val bgColor = 0xFF0B0F14.toInt()
    private val cardColor = 0xFF131922.toInt()
    private val borderColor = 0xFF232C3A.toInt()
    private val fgColor = 0xFFE2E8F0.toInt()
    private val mutedColor = 0xFF94A3B8.toInt()
    private val accentColor = 0xFF38BDF8.toInt()

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    private val serviceConn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = (binder as? SshDeckService.LocalBinder)?.service() ?: return
            service = local
            bound = true
            lifecycleScope.launch {
                local.state.collect { st ->
                    renderConnectionState(st)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
            renderConnectionState(ConnectionState.DISCONNECTED)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        vault = CredentialVault(applicationContext)
        gemini = GeminiClient(vault)
        skillSync = GitHubSkillSync(vault)

        requestPostNotificationsIfNeeded()
        buildUi()
        replayLogs()
        renderStatusPills()
        switchTab(Tab.RUN)

        lifecycleScope.launch {
            LogBus.lines.collect { line ->
                appendLogLine(line)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, SshDeckService::class.java)
        bindService(intent, serviceConn, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        if (bound) {
            unbindService(serviceConn)
            bound = false
        }
        super.onStop()
    }

    private fun requestPostNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun cardDrawable(fill: Int = cardColor, stroke: Int = borderColor, radiusDp: Float = 12f): GradientDrawable {
        val d = GradientDrawable()
        d.setColor(fill)
        d.cornerRadius = radiusDp * resources.displayMetrics.density
        d.setStroke((1f * resources.displayMetrics.density).toInt().coerceAtLeast(1), stroke)
        return d
    }

    private fun activeButtonDrawable(selected: Boolean = true): GradientDrawable {
        val d = GradientDrawable()
        d.setColor(0xFF151C26.toInt())
        d.cornerRadius = 8f * resources.displayMetrics.density
        d.setStroke(
            (2f * resources.displayMetrics.density).toInt().coerceAtLeast(2),
            if (selected) accentColor else borderColor
        )
        return d
    }

    private fun styleActionButton(btn: Button, active: Boolean = true) {
        btn.background = activeButtonDrawable(active)
        btn.setTextColor(if (active) accentColor else fgColor)
    }

    private fun pillDrawable(dotActive: Boolean): GradientDrawable {
        val d = GradientDrawable()
        d.setColor(0xFF151C26.toInt())
        d.cornerRadius = 999f
        d.setStroke(
            (1f * resources.displayMetrics.density).toInt().coerceAtLeast(1),
            if (dotActive) 0xFF10B981.toInt() else 0xFF334155.toInt()
        )
        return d
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor)
            setPadding(16, 16, 16, 8)
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardDrawable()
            setPadding(12, 10, 12, 10)
        }
        connDot = View(this).apply {
            val size = (10f * resources.displayMetrics.density).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size).apply { rightMargin = 10 }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF64748B.toInt())
            }
        }
        hostsButton = Button(this).apply {
            text = activeHostLabel()
            setTextColor(fgColor)
            textSize = 12f
            isAllCaps = false
            setBackgroundColor(0xFF1B2330.toInt())
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = 8
            }
            setOnClickListener { showHostLibraryDialog() }
        }
        connectBtn = Button(this).apply {
            text = "Connect"
            isAllCaps = false
            textSize = 12f
            setOnClickListener { toggleConnect() }
        }
        val verBadge = TextView(this).apply {
            text = "v1.0.18"
            setTextColor(mutedColor)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setPadding(10, 6, 6, 6)
        }
        topBar.addView(connDot)
        topBar.addView(hostsButton)
        topBar.addView(connectBtn)
        topBar.addView(verBadge)
        root.addView(topBar)

        val pillsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 10, 0, 10)
        }
        pillSsh = makePill("SSH")
        pillGemini = makePill("Gemini")
        pillGithub = makePill("GitHub")
        pillsRow.addView(pillSsh)
        pillsRow.addView(pillGemini)
        pillsRow.addView(pillGithub)
        root.addView(pillsRow)

        val contentSlot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        runTabView = buildRunTab()
        filesTabView = buildFilesTab()
        libraryTabView = buildLibraryTab()
        logsTabView = buildLogsTab()
        configTabView = buildConfigTab()
        contentSlot.addView(runTabView)
        contentSlot.addView(filesTabView)
        contentSlot.addView(libraryTabView)
        contentSlot.addView(logsTabView)
        contentSlot.addView(configTabView)
        root.addView(contentSlot)

        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = cardDrawable(radiusDp = 12f)
            setPadding(4, 6, 4, 4)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 8 }
        }
        Tab.entries.forEach { t ->
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val btn = Button(this).apply {
                text = t.label
                isAllCaps = false
                textSize = 12f
                setBackgroundColor(0x00000000)
                setTextColor(mutedColor)
                setOnClickListener { switchTab(t) }
            }
            val bar = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (3f * resources.displayMetrics.density).toInt().coerceAtLeast(2)
                )
                setBackgroundColor(0x00000000)
            }
            tabButtons[t] = btn
            tabIndicators[t] = bar
            col.addView(btn)
            col.addView(bar)
            tabBar.addView(col)
        }
        root.addView(tabBar)

        setContentView(root)
    }

    private fun makePill(label: String): TextView {
        return TextView(this).apply {
            text = "● $label"
            textSize = 11f
            setPadding(18, 8, 18, 8)
            background = pillDrawable(false)
            setTextColor(mutedColor)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = 10 }
        }
    }

    private fun renderStatusPills() {
        val sshOk = service?.state?.value == ConnectionState.CONNECTED
        pillSsh.background = pillDrawable(sshOk)
        pillSsh.setTextColor(if (sshOk) 0xFF34D399.toInt() else mutedColor)

        val gemOk = vault.geminiKey.isNotBlank()
        pillGemini.background = pillDrawable(gemOk)
        pillGemini.setTextColor(if (gemOk) 0xFF34D399.toInt() else mutedColor)

        val ghOk = vault.skillRepo.isNotBlank()
        pillGithub.background = pillDrawable(ghOk)
        pillGithub.setTextColor(if (ghOk) 0xFF34D399.toInt() else mutedColor)
    }

    private fun switchTab(tab: Tab) {
        activeTab = tab
        runTabView.visibility = if (tab == Tab.RUN) View.VISIBLE else View.GONE
        filesTabView.visibility = if (tab == Tab.FILES) View.VISIBLE else View.GONE
        libraryTabView.visibility = if (tab == Tab.LIBRARY) View.VISIBLE else View.GONE
        logsTabView.visibility = if (tab == Tab.LOGS) View.VISIBLE else View.GONE
        configTabView.visibility = if (tab == Tab.CONFIG) View.VISIBLE else View.GONE

        Tab.entries.forEach { t ->
            val selected = t == tab
            tabButtons[t]?.setTextColor(if (selected) accentColor else mutedColor)
            tabIndicators[t]?.setBackgroundColor(if (selected) accentColor else 0x00000000)
        }

        if (tab == Tab.FILES) {
            if (browsingRepoMode) {
                loadGitHubRepoInFiles()
            } else {
                val target = currentBrowsePath.ifBlank { defaultBrowserPath() }
                loadFilesDirectory(target)
            }
        } else if (tab == Tab.LIBRARY) {
            refreshLibraryTab()
        } else if (tab == Tab.CONFIG) {
            refreshConfigSummary()
        } else if (tab == Tab.LOGS) {
            logsFullScroll.post { logsFullScroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    private fun buildRunTab(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }

        val modeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 8)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val modeSwitchBtn = Button(this).apply {
            text = mode.label
            isAllCaps = false
            textSize = 12f
            maxLines = 1
            minWidth = 0
            minimumWidth = 0
            setPadding(16, 10, 16, 10)
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            ).apply { rightMargin = 6 }
            setOnClickListener {
                mode = if (mode == Mode.AI_CMD) Mode.AGENT else Mode.AI_CMD
                text = mode.label
                styleActionButton(this, active = (mode == Mode.AGENT))
                LogBus.system("Mode: ${mode.label}")
            }
        }
        styleActionButton(modeSwitchBtn, active = (mode == Mode.AGENT))
        modeBar.addView(modeSwitchBtn)

        stepsButton = Button(this).apply {
            text = "Steps: ${vault.maxSteps}"
            isAllCaps = false
            textSize = 12f
            maxLines = 1
            minWidth = 0
            minimumWidth = 0
            setPadding(16, 10, 16, 10)
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            ).apply { rightMargin = 6 }
            setOnClickListener { showMaxStepsDialog() }
        }
        styleActionButton(stepsButton!!, active = false)
        modeBar.addView(stepsButton)

        val guardrailBtn = Button(this).apply {
            text = if (vault.relaxedGuardrails) "Guard: Destructive" else "Guard: All"
            isAllCaps = false
            textSize = 12f
            maxLines = 1
            minWidth = 0
            minimumWidth = 0
            setPadding(16, 10, 16, 10)
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1.25f
            )
            setOnClickListener {
                vault.relaxedGuardrails = !vault.relaxedGuardrails
                text = if (vault.relaxedGuardrails) "Guard: Destructive" else "Guard: All"
                styleActionButton(this, active = vault.relaxedGuardrails)
                LogBus.system(
                    if (vault.relaxedGuardrails)
                        "Relaxed guardrails ON: only destructive commands trigger approval."
                    else
                        "Strict guardrails ON: network, git, sudo, mutations, and destructive commands trigger approval."
                )
            }
        }
        styleActionButton(guardrailBtn, active = vault.relaxedGuardrails)
        modeBar.addView(guardrailBtn)
        col.addView(modeBar)

        consoleView = TextView(this).apply {
            setTextColor(fgColor)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setPadding(12, 12, 12, 12)
            setTextIsSelectable(true)
        }
        consoleScroll = ScrollView(this).apply {
            background = cardDrawable()
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(consoleView)
        }
        col.addView(consoleScroll)

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 10, 0, 0)
        }
        inputBox = EditText(this).apply {
            hint = "SSH command or natural-language request…"
            setHintTextColor(mutedColor)
            setTextColor(fgColor)
            background = cardDrawable()
            setPadding(12, 10, 12, 10)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 3
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = 8
            }
        }
        val sendBtn = Button(this).apply {
            text = "Run"
            isAllCaps = false
            setOnClickListener { submitInput() }
        }
        inputRow.addView(inputBox)
        inputRow.addView(sendBtn)
        col.addView(inputRow)
        return col
    }

    private fun buildFilesTab(): View {
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val pathCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable()
            setPadding(12, 12, 12, 12)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 12 }
        }
        val pathTitle = TextView(this).apply {
            text = "Path"
            setTextColor(fgColor)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, 6)
        }
        pathCard.addView(pathTitle)

        val gitBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 6)
        }
        val repoBtn = Button(this).apply {
            text = "Local"
            isAllCaps = false
            textSize = 11f
            styleActionButton(this, active = true)
            setOnClickListener {
                browsingRepoMode = !browsingRepoMode
                text = if (browsingRepoMode) "Git" else "Local"
                styleActionButton(this, active = true)
                if (browsingRepoMode) loadGitHubRepoInFiles() else loadFilesDirectory(currentBrowsePath.ifBlank { defaultBrowserPath() })
            }
        }
        gitBar.addView(repoBtn)
        pathCard.addView(gitBar)

        val crumbScroll = HorizontalScrollView(this).apply { setPadding(0, 8, 0, 8) }
        breadcrumbBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        crumbScroll.addView(breadcrumbBar)
        pathCard.addView(crumbScroll)

        fileListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        pathCard.addView(fileListContainer)
        col.addView(pathCard)

        val editorCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable()
            setPadding(12, 12, 12, 12)
        }
        val editorHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fileEditorTitle = TextView(this).apply {
            text = "File Viewer / Editor"
            setTextColor(fgColor)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        execToggleCb = CheckBox(this).apply {
            text = "+x"
            setTextColor(mutedColor)
            isChecked = true
        }
        val newFileBtn = Button(this).apply {
            text = "New"
            isAllCaps = false
            textSize = 12f
            setOnClickListener { promptNewRemoteFile() }
        }
        val saveBtn = Button(this).apply {
            text = "Save Changes"
            isAllCaps = false
            textSize = 12f
            setOnClickListener { saveCurrentRemoteFile() }
        }
        editorHeader.addView(fileEditorTitle)
        editorHeader.addView(newFileBtn)
        editorHeader.addView(execToggleCb)
        editorHeader.addView(saveBtn)
        editorCard.addView(editorHeader)

        fileEditorView = EditText(this).apply {
            hint = "Tap a file above to inspect or edit…"
            setHintTextColor(mutedColor)
            setTextColor(fgColor)
            typeface = Typeface.MONOSPACE
            textSize = 12f
            minLines = 10
            gravity = Gravity.TOP or Gravity.START
            setBackgroundColor(0xFF0E131B.toInt())
            setPadding(12, 12, 12, 12)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 8 }
        }
        editorCard.addView(fileEditorView)
        col.addView(editorCard)

        scroll.addView(col)
        return scroll
    }

    private fun buildLogsTab(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 8)
        }
        val clearBtn = Button(this).apply {
            text = "Clear Logs"
            isAllCaps = false
            textSize = 12f
            setOnClickListener {
                LogBus.clear()
                consoleView.text = ""
                logsFullView.text = ""
            }
        }
        val bottomBtn = Button(this).apply {
            text = "Bottom"
            isAllCaps = false
            textSize = 12f
            setOnClickListener { logsFullScroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
        val copyBtn = Button(this).apply {
            text = "Copy"
            isAllCaps = false
            textSize = 12f
            setOnClickListener { copyLogsToClipboard() }
        }
        actions.addView(copyBtn)
        actions.addView(clearBtn)
        actions.addView(bottomBtn)
        col.addView(actions)

        logsFullView = TextView(this).apply {
            setTextColor(fgColor)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setPadding(12, 12, 12, 12)
            setTextIsSelectable(true)
        }
        logsFullScroll = ScrollView(this).apply {
            background = cardDrawable()
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(logsFullView)
        }
        col.addView(logsFullScroll)
        return col
    }

    private fun buildConfigTab(): View {
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable()
            setPadding(14, 14, 14, 14)
        }
        val title = TextView(this).apply {
            text = "Targets & Vault"
            setTextColor(fgColor)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
        }
        configSummaryView = TextView(this).apply {
            setTextColor(mutedColor)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setPadding(0, 8, 0, 12)
        }
        val hostsBtn = Button(this).apply {
            text = "Host Library & Profiles"
            isAllCaps = false
            setOnClickListener { showHostLibraryDialog() }
        }
        val settingsBtn = Button(this).apply {
            text = "API Keys & SSH Settings"
            isAllCaps = false
            setOnClickListener { showSettingsDialog() }
        }
        card.addView(title)
        card.addView(configSummaryView)
        styleActionButton(hostsBtn, active = true)
        styleActionButton(settingsBtn, active = false)
        val exportBtn = Button(this).apply {
            text = "Export Config (Secrets + Hosts)"
            isAllCaps = false
            setOnClickListener { showExportConfigDialog() }
        }
        val importBtn = Button(this).apply {
            text = "Import Config (Secrets + Hosts)"
            isAllCaps = false
            setOnClickListener { showImportConfigDialog() }
        }
        styleActionButton(exportBtn, active = false)
        styleActionButton(importBtn, active = false)
        card.addView(hostsBtn)
        card.addView(settingsBtn)
        card.addView(exportBtn)
        card.addView(importBtn)
        col.addView(card)
        scroll.addView(col)
        return scroll
    }

    private fun refreshConfigSummary() {
        val hostCount = vault.loadHosts().size
        configSummaryView.text =
            "Active: ${vault.sshUser}@${vault.sshHost}:${vault.sshPort}\n" +
            "Saved hosts: $hostCount\n" +
            "Gemini model: ${gemini.currentModel()}\n" +
            "Skill repo: ${vault.skillRepo.ifBlank { "(none)" }}\n" +
            "ASKPASS: ${if (vault.askpassEnabled) "ON" else "OFF"} · Confirm: ${if (vault.confirmSteps) "ON" else "OFF"}\n" +
            "Skill/TB check every: ${vault.skillCheckInterval} steps · Create gate: ${vault.skillCreationMinSteps} steps"
    }

    private fun renderBreadcrumbs(path: String) {
        breadcrumbBar.removeAllViews()
        val parts = path.split("/").filter { it.isNotEmpty() }
        val rootChip = Button(this).apply {
            text = "/"
            isAllCaps = false
            textSize = 11f
            setOnClickListener { loadFilesDirectory("/") }
        }
        breadcrumbBar.addView(rootChip)

        var acc = ""
        for (part in parts) {
            acc += "/$part"
            val target = acc
            val chip = Button(this).apply {
                text = part
                isAllCaps = false
                textSize = 11f
                setOnClickListener { loadFilesDirectory(target) }
            }
            breadcrumbBar.addView(chip)
        }
    }

    private fun loadFilesDirectory(dir: String) {
        val normalized = if (dir.isBlank()) "/" else dir
        currentBrowsePath = normalized
        renderBreadcrumbs(normalized)
        fileListContainer.removeAllViews()

        val svc = service
        if (svc == null || svc.state.value != ConnectionState.CONNECTED) {
            fileListContainer.addView(TextView(this).apply {
                text = "Connect over SSH to browse remote files."
                setTextColor(mutedColor)
                textSize = 12f
                setPadding(4, 8, 4, 8)
            })
            return
        }

        lifecycleScope.launch {
            try {
                val entries = svc.listDir(normalized)
                    .filter { it.name != "." && it.name != ".." }
                    .sortedWith(compareBy<RemoteEntry> { !it.isDirectory }.thenBy { it.name.lowercase() })

                fileListContainer.removeAllViews()
                if (normalized != "/") {
                    val parent = normalized.substringBeforeLast('/', "").ifEmpty { "/" }
                    fileListContainer.addView(makeFileRow("📁", "..", "dir") { loadFilesDirectory(parent) })
                }
                for (e in entries) {
                    val full = if (normalized == "/") "/${e.name}" else "${normalized.trimEnd('/')}/${e.name}"
                    if (e.isDirectory) {
                        fileListContainer.addView(makeFileRow("📁", e.name, "dir") { loadFilesDirectory(full) })
                    } else {
                        fileListContainer.addView(makeFileRow("📄", e.name, "${e.size}B") { loadRemoteFileIntoEditor(full) })
                    }
                }
            } catch (e: Exception) {
                LogBus.error("SFTP list failed: ${e.message}")
            }
        }
    }

    private fun makeFileRow(icon: String, name: String, meta: String, onClick: () -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(8, 12, 8, 12)
            setOnClickListener { onClick() }
        }
        val nameTv = TextView(this).apply {
            text = "$icon  $name"
            setTextColor(fgColor)
            textSize = 13f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val metaTv = TextView(this).apply {
            text = meta
            setTextColor(mutedColor)
            textSize = 12f
            typeface = Typeface.MONOSPACE
        }
        row.addView(nameTv)
        row.addView(metaTv)
        return row
    }

    private fun loadRemoteFileIntoEditor(remotePath: String) {
        val svc = service ?: return
        lifecycleScope.launch {
            try {
                val content = svc.readFile(remotePath)
                currentEditingPath = remotePath
                fileEditorTitle.text = remotePath
                fileEditorView.setText(content)
            } catch (e: Exception) {
                LogBus.error("SFTP read failed: ${e.message}")
            }
        }
    }

    private fun promptNewRemoteFile() {
        val base = currentBrowsePath.ifBlank { defaultBrowserPath() }.trimEnd('/')
        val input = EditText(this).apply {
            hint = "filename (e.g. deploy.sh)"
            setText("$base/script.sh")
        }
        AlertDialog.Builder(this)
            .setTitle("New Remote File")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val target = input.text.toString().trim()
                if (target.isEmpty()) return@setPositiveButton
                currentEditingPath = target
                fileEditorTitle.text = target
                fileEditorView.setText("")
                LogBus.system("Drafting new file $target — tap Save Changes to write.")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun saveCurrentRemoteFile() {
        val ghSkill = editingGitHubSkill
        if (ghSkill != null) {
            val content = fileEditorView.text.toString()
            lifecycleScope.launch {
                try {
                    val saved = withContext(Dispatchers.IO) { skillSync.create(ghSkill.name, content) }
                    editingGitHubSkill = saved
                    LogBus.ok("Pushed skill ${saved.path} to ${vault.skillRepo}")
                    if (browsingRepoMode) loadGitHubRepoInFiles()
                } catch (e: Exception) {
                    LogBus.error("GitHub skill push failed: ${e.message}")
                }
            }
            return
        }
        val path = currentEditingPath
        val svc = service
        if (path == null || svc == null || svc.state.value != ConnectionState.CONNECTED) {
            LogBus.error("Select a file and connect over SSH first.")
            return
        }
        val content = fileEditorView.text.toString()
        val executable = execToggleCb.isChecked
        lifecycleScope.launch {
            val ok = svc.writeFile(path, content, executable = executable)
            if (ok) {
                LogBus.ok("Saved $path${if (executable) " (+x)" else ""}")
                loadFilesDirectory(currentBrowsePath)
            } else {
                LogBus.error("Failed to save $path")
            }
        }
    }

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun runGitAction(subcmd: String) {
        val svc = service
        if (svc == null || svc.state.value != ConnectionState.CONNECTED) {
            LogBus.error("Connect over SSH first.")
            return
        }
        val dir = currentBrowsePath.ifBlank { defaultBrowserPath() }
        val cmd = "git -C ${shellQuote(dir)} $subcmd"
        LogBus.user(cmd)
        lifecycleScope.launch {
            val res = if (vault.githubPat.isNotBlank()) svc.execGitWithToken(cmd) else execCommandWithAskpass(svc, cmd)
            if (res.output.isNotBlank()) {
                if (res.exitCode == 0) LogBus.ok(res.output) else LogBus.error(res.output)
            }
            LogBus.system("exit=${res.exitCode ?: "unknown"}")
            switchTab(Tab.RUN)
        }
    }

    private fun toggleConnect() {
        val current = service?.state?.value ?: ConnectionState.DISCONNECTED
        if (current == ConnectionState.CONNECTED || current == ConnectionState.CONNECTING) {
            val intent = Intent(this, SshDeckService::class.java).apply {
                action = SshDeckService.ACTION_DISCONNECT
            }
            startService(intent)
        } else {
            val intent = Intent(this, SshDeckService::class.java).apply {
                action = SshDeckService.ACTION_CONNECT
            }
            ContextCompat.startForegroundService(this, intent)
        }
    }

    private fun renderConnectionState(st: ConnectionState) {
        connectBtn.text = if (st == ConnectionState.CONNECTED) "Disconnect" else "Connect"
        val dotColor = when (st) {
            ConnectionState.CONNECTED -> 0xFF10B981.toInt()
            ConnectionState.CONNECTING -> 0xFFFBBF24.toInt()
            ConnectionState.DISCONNECTED -> 0xFF64748B.toInt()
        }
        (connDot.background as? GradientDrawable)?.setColor(dotColor)
        hostsButton.text = activeHostLabel()
        renderStatusPills()
        if (activeTab == Tab.CONFIG) refreshConfigSummary()
    }

    private fun appendColoredLine(builder: android.text.SpannableStringBuilder, line: LogLine) {
        if (builder.isNotEmpty()) builder.append('\n')
        val formatted = LogBus.format(line)
        val start = builder.length
        builder.append(formatted)
        builder.setSpan(
            android.text.style.ForegroundColorSpan(line.role.argb),
            start,
            builder.length,
            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
    }

    private fun replayLogs() {
        val snap = LogBus.snapshot()
        if (snap.isEmpty()) return
        val sb = android.text.SpannableStringBuilder()
        for (line in snap) appendColoredLine(sb, line)
        consoleView.text = sb
        logsFullView.text = sb
        scrollConsoleToBottom()
    }

    private fun appendLogLine(line: LogLine) {
        val sbRun = android.text.SpannableStringBuilder(consoleView.text ?: "")
        appendColoredLine(sbRun, line)
        consoleView.text = sbRun

        val sbFull = android.text.SpannableStringBuilder(logsFullView.text ?: "")
        appendColoredLine(sbFull, line)
        logsFullView.text = sbFull
        scrollConsoleToBottom()
    }

    private fun scrollConsoleToBottom() {
        consoleScroll.post { consoleScroll.fullScroll(ScrollView.FOCUS_DOWN) }
        logsFullScroll.post { logsFullScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun submitInput() {
        val text = inputBox.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        inputBox.text?.clear()
        if (text.equals("STOP", ignoreCase = true)) {
            agentHandle?.stop()
            agentJob?.cancel()
            LogBus.system("STOP requested — halting agent.")
            return
        }
        LogBus.user(text)

        val svc = service
        if (svc == null || svc.state.value != ConnectionState.CONNECTED) {
            LogBus.error("Not connected to SSH host.")
            return
        }

        when (mode) {
            Mode.AI_CMD -> {
                val directCmd = extractDirectSshCommand(text)
                if (directCmd != null) {
                    lifecycleScope.launch {
                        val res = execCommandWithAskpass(svc, directCmd)
                        if (res.output.isNotBlank()) {
                            if (res.exitCode == 0) LogBus.ok(res.output) else LogBus.error(res.output)
                        }
                        LogBus.system("exit=${res.exitCode ?: "unknown"}")
                    }
                } else {
                    lifecycleScope.launch {
                        try {
                            val cmd = withContext(Dispatchers.IO) {
                                val skillCtx = if (vault.useSkills) skillSync.consult(text) else ""
                                gemini.commandFromText(text, skillCtx, buildSftpContext(svc, text), buildHostContext())
                            }
                            LogBus.agent("Command: $cmd")
                            if (vault.confirmSteps && !confirmCommand(cmd)) {
                                LogBus.system("Cancelled.")
                                return@launch
                            }
                            val res = execCommandWithAskpass(svc, cmd)
                            if (res.output.isNotBlank()) {
                                if (res.exitCode == 0) LogBus.ok(res.output) else LogBus.error(res.output)
                            }
                            LogBus.system("exit=${res.exitCode ?: "unknown"}")
                        } catch (e: Exception) {
                            LogBus.error("AI Cmd failed: ${e.message}")
                        }
                    }
                }
            }
            Mode.AGENT -> {
                agentJob?.cancel()
                val handle = AgentHandle()
                agentHandle = handle
                agentJob = lifecycleScope.launch {
                    try {
                        val hostSlug = vault.sshHost.ifBlank { "host" }
                        val localToolboxCtx = buildLocalToolboxContext(text)
                        val skillCtx = withContext(Dispatchers.IO) {
                            val parts = mutableListOf<String>()
                            if (localToolboxCtx.isNotBlank()) parts.add(localToolboxCtx)
                            if (vault.useSkills) {
                                val matchedSkills = skillSync.consult(text)
                                val matchedLib = skillSync.consultLibrary(text)
                                val index = skillSync.buildKnowledgeIndex(hostSlug)
                                listOf(index, matchedSkills, matchedLib).filter { it.isNotBlank() }.forEach { parts.add(it) }
                            }
                            parts.joinToString("\n\n")
                        }
                        val sftpCtx = withContext(Dispatchers.IO) { buildSftpContext(svc, text) }
                        var lastSkillCheckHits = 0
                        val summary = gemini.runAgent(
                            goal = text,
                            maxSteps = vault.maxSteps,
                            skillContext = skillCtx,
                            sftpContext = sftpCtx,
                            hostContext = buildHostContext(),
                            handle = handle,
                            approve = { cmd -> confirmCommand(cmd) },
                            execute = { cmd ->
                                val isGitCmd = Regex("""(?:^|[;&|]\s*|\bcd\s+[^;&|]+&&\s*)git\b""").containsMatchIn(cmd.trim())
                                if (isGitCmd && vault.githubPat.isNotBlank()) {
                                    svc.execGitWithToken(cmd)
                                } else {
                                    execCommandWithAskpass(svc, cmd)
                                }
                            },
                            onSkillCheckCount = { hits -> lastSkillCheckHits = hits },
                            onComplete = { steps, trace ->
                                maybeProposeNewSkill(text, steps, "Completed in $steps steps", trace, lastSkillCheckHits)
                            },
                            skillLookup = { goalText, recentTrace ->
                                val q = "$goalText ${recentTrace.takeLast(300)}"
                                val localCtx = buildLocalToolboxContext(q, maxItems = 4, maxCharsPerItem = 500)
                                val ghCtx = if (vault.useSkills) {
                                    (skillSync.consult(q) + "\n" + skillSync.consultLibrary(q)).trim()
                                } else ""
                                listOf(localCtx, ghCtx).filter { it.isNotBlank() }.joinToString("\n\n")
                            },
                            onKnowledgeAction = { action ->
                                withContext(Dispatchers.IO) {
                                    when (action.type) {
                                        "list_library" -> {
                                            val localNames = vault.loadSnippets().map { "local:${it.name}" }
                                            val ghSkills = if (skillSync.isConfigured()) {
                                                try { skillSync.list().map { "skills/${it.name}" } } catch (_: Exception) { emptyList() }
                                            } else emptyList()
                                            val ghLib = if (skillSync.isConfigured()) {
                                                try { skillSync.listArea(GitHubSkillSync.RepoArea.LIBRARY).map { "library/${it.name}" } } catch (_: Exception) { emptyList() }
                                            } else emptyList()
                                            val all = localNames + ghSkills + ghLib
                                            if (all.isEmpty()) "Toolbox & skills library is empty."
                                            else "Available items:\n" + all.joinToString("\n")
                                        }
                                        "read_library" -> {
                                            val target = action.name.trim()
                                            val clean = target.removePrefix("local:").removePrefix("skills/").removePrefix("library/")
                                            val localMatch = vault.loadSnippets().firstOrNull {
                                                val sClean = it.name.removePrefix("script:").removePrefix("snippet:")
                                                it.name.equals(target, true) || sClean.equals(clean, true)
                                            }
                                            if (localMatch != null && !target.startsWith("skills/") && !target.startsWith("library/")) {
                                                "Local toolbox item (${localMatch.name}):\n${localMatch.content.take(4000)}"
                                            } else {
                                                val ghBody = skillSync.readAreaItem(GitHubSkillSync.RepoArea.LIBRARY, clean)
                                                    .ifBlank { skillSync.readAreaItem(GitHubSkillSync.RepoArea.SKILLS, clean) }
                                                if (ghBody.isNotBlank()) "Git item ($clean):\n${ghBody.take(4000)}"
                                                else if (localMatch != null) "Local toolbox item (${localMatch.name}):\n${localMatch.content.take(4000)}"
                                                else "Item '$target' not found in local toolbox or GitHub."
                                            }
                                        }
                                        "save_skill" -> {
                                            val saved = skillSync.writeAreaItem(GitHubSkillSync.RepoArea.SKILLS, action.name, action.content, ".md")
                                            "Saved skill to ${saved.path}"
                                        }
                                        "save_library" -> {
                                            val ext = if (action.name.endsWith(".sh")) ".sh" else ".txt"
                                            val saved = skillSync.writeAreaItem(GitHubSkillSync.RepoArea.LIBRARY, action.name, action.content, ext)
                                            "Saved library item to ${saved.path}"
                                        }
                                        "push_host_to_git" -> {
                                            val rp = action.remotePath.ifBlank { "/home/${vault.sshUser}/${action.name}" }
                                            val body = svc.readFile(rp)
                                            if (body.startsWith("Not connected.") || body.startsWith("File too large")) {
                                                "Could not read host file $rp: $body"
                                            } else {
                                                val ext = if (action.name.endsWith(".sh")) ".sh" else ".txt"
                                                val saved = skillSync.writeAreaItem(GitHubSkillSync.RepoArea.LIBRARY, action.name, body, ext)
                                                "Pushed host file $rp -> ${saved.path}"
                                            }
                                        }
                                        "pull_git_to_host" -> {
                                            val rp = action.remotePath.ifBlank { "/home/${vault.sshUser}/${action.name}" }
                                            val body = skillSync.readAreaItem(GitHubSkillSync.RepoArea.LIBRARY, action.name)
                                                .ifBlank { skillSync.readAreaItem(GitHubSkillSync.RepoArea.SKILLS, action.name) }
                                            if (body.isBlank()) {
                                                "Git item ${action.name} not found."
                                            } else {
                                                val ok = svc.writeFile(rp, body, executable = rp.endsWith(".sh"))
                                                if (ok) "Deployed ${action.name} to host:$rp" else "Failed to write host:$rp"
                                            }
                                        }
                                        else -> "Unknown kb_action: ${action.type}"
                                    }
                                }
                            }
                        )
                        LogBus.ok("Summary: $summary")
                    } catch (e: Exception) {
                        LogBus.error("Agent failed: ${e.message}")
                    }
                }
            }
        }
    }

    private fun extractDirectSshCommand(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("!")) return trimmed.removePrefix("!").trim().ifEmpty { null }
        if (listOf("|", "&&", "||", ">>", ">", "$(", ";").any { trimmed.contains(it) }) return trimmed
        val firstToken = trimmed.split(" ", "	").first().lowercase()
        val knownCommands = setOf(
            "ls", "cd", "pwd", "cat", "head", "tail", "less", "more", "grep", "egrep",
            "find", "locate", "which", "whereis", "echo", "printf", "touch", "mkdir",
            "rmdir", "rm", "cp", "mv", "ln", "chmod", "chown", "tar", "zip", "unzip",
            "df", "du", "free", "uptime", "uname", "whoami", "id", "hostname", "date",
            "ps", "top", "htop", "kill", "pkill", "systemctl", "journalctl", "service",
            "sudo", "su", "apt", "apt-get", "dpkg", "pip", "pip3", "python", "python3",
            "node", "npm", "git", "docker", "docker-compose", "podman", "bash", "sh",
            "curl", "wget", "ping", "ip", "ifconfig", "ss", "netstat", "dig", "nslookup",
            "ssh", "scp", "rsync", "tmux", "screen", "env", "export", "history", "clear",
            "dmesg", "lsusb", "lspci", "vcgencmd", "raspi-config", "crontab", "reboot"
        )
        return if (firstToken in knownCommands) trimmed else null
    }

    private fun activeHostLabel(): String {
        val hosts = vault.loadHosts()
        val active = hosts.firstOrNull { it.id == vault.activeHostId } ?: hosts.firstOrNull()
        val name = active?.name?.takeIf { it.isNotBlank() } ?: vault.sshHost
        return "Host: $name"
    }

    private fun defaultBrowserPath(): String {
        val hosts = vault.loadHosts()
        val active = hosts.firstOrNull { it.id == vault.activeHostId }
        val custom = active?.defaultDir?.trim().orEmpty()
        return if (custom.isNotEmpty()) custom else "/home/${vault.sshUser}"
    }

    private fun showHostLibraryDialog() {
        val hosts = vault.loadHosts().toMutableList()
        val labels = hosts.map { h ->
            val mark = if (h.id == vault.activeHostId) "* " else ""
            val tagPart = if (h.tags.isNotBlank()) " [${h.tags}]" else ""
            "$mark${h.name} (${h.user}@${h.host}:${h.port})$tagPart"
        }.toTypedArray()

        val builder = AlertDialog.Builder(this)
            .setTitle("Host Library")
            .setNeutralButton("+ Add Host") { _, _ -> showHostEditorDialog(null, hosts) }
            .setNegativeButton("Close", null)

        if (labels.isNotEmpty()) {
            builder.setItems(labels) { _, which ->
                val chosen = hosts[which]
                AlertDialog.Builder(this)
                    .setTitle(chosen.name)
                    .setItems(arrayOf("Switch & Connect", "Switch Only", "Edit", "Delete")) { _, action ->
                        when (action) {
                            0, 1 -> {
                                vault.applyHostProfile(chosen)
                                hostsButton.text = activeHostLabel()
                                renderConnectionState(service?.state?.value ?: ConnectionState.DISCONNECTED)
                                LogBus.system("Active host: ${chosen.name} (${chosen.user}@${chosen.host}:${chosen.port})")
                                if (action == 0) {
                                    val reconnect = Intent(this, SshDeckService::class.java).apply {
                                        this.action = SshDeckService.ACTION_CONNECT
                                    }
                                    ContextCompat.startForegroundService(this, reconnect)
                                }
                            }
                            2 -> showHostEditorDialog(chosen, hosts)
                            3 -> {
                                hosts.removeAt(which)
                                vault.saveHosts(hosts)
                                hostsButton.text = activeHostLabel()
                                LogBus.system("Removed host ${chosen.name}.")
                            }
                        }
                    }
                    .show()
            }
        } else {
            builder.setMessage("No saved hosts yet. Tap + Add Host to add a Pi, homelab box, VM, or workstation.")
        }
        builder.show()
    }

    private fun showHostEditorDialog(existing: HostProfile?, hosts: MutableList<HostProfile>) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 12)
        }
        val nameEt = EditText(this).apply { hint = "Label (e.g. Pi Zero W, Homelab, Mac)"; setText(existing?.name ?: "") }
        val hostEt = EditText(this).apply { hint = "Host / IP / Tailscale name"; setText(existing?.host ?: "") }
        val portEt = EditText(this).apply {
            hint = "SSH Port (default 22)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText((existing?.port ?: 22).toString())
        }
        val userEt = EditText(this).apply { hint = "SSH User"; setText(existing?.user ?: "pi") }
        val authEt = EditText(this).apply {
            hint = "Auth (password or key)"
            setText(existing?.auth?.takeIf { it.isNotBlank() } ?: "password")
        }
        val passEt = EditText(this).apply {
            hint = "SSH Password"
            setText(existing?.password ?: "")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val keyEt = EditText(this).apply {
            hint = "SSH Private Key (PEM/OpenSSH, if auth=key)"
            setText(existing?.key ?: "")
            minLines = 3
        }
        val passPhraseEt = EditText(this).apply {
            hint = "Key Passphrase (optional)"
            setText(existing?.passphrase ?: "")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val dirEt = EditText(this).apply {
            hint = "Default SFTP dir (optional, e.g. /opt/app)"
            setText(existing?.defaultDir ?: "")
        }
        val tagsEt = EditText(this).apply { hint = "Tags (e.g. pi, lab, prod)"; setText(existing?.tags ?: "") }
        listOf(nameEt, hostEt, portEt, userEt, authEt, passEt, keyEt, passPhraseEt, dirEt, tagsEt).forEach { box.addView(it) }

        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Add Host" else "Edit Host")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save") { _, _ ->
                val hostVal = hostEt.text.toString().trim()
                if (hostVal.isEmpty()) {
                    LogBus.error("Host address is required.")
                    return@setPositiveButton
                }
                val profile = HostProfile(
                    id = existing?.id ?: UUID.randomUUID().toString(),
                    name = nameEt.text.toString().trim().ifEmpty { hostVal },
                    host = hostVal,
                    port = portEt.text.toString().trim().toIntOrNull()?.coerceIn(1, 65535) ?: 22,
                    user = userEt.text.toString().trim().ifEmpty { "root" },
                    auth = authEt.text.toString().trim().ifEmpty { "password" },
                    password = passEt.text.toString(),
                    key = keyEt.text.toString(),
                    passphrase = passPhraseEt.text.toString(),
                    defaultDir = dirEt.text.toString().trim(),
                    tags = tagsEt.text.toString().trim()
                )
                val idx = hosts.indexOfFirst { it.id == profile.id }
                if (idx >= 0) hosts[idx] = profile else hosts.add(profile)
                vault.saveHosts(hosts)
                vault.applyHostProfile(profile)
                if (profile.password.isNotEmpty()) sessionAskpassSecret = profile.password
                hostsButton.text = activeHostLabel()
                renderConnectionState(service?.state?.value ?: ConnectionState.DISCONNECTED)
                LogBus.ok("Saved & selected host: ${profile.name}")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }


    private fun buildLocalToolboxContext(query: String, maxItems: Int = 5, maxCharsPerItem: Int = 800): String {
        val snips = vault.loadSnippets()
        if (snips.isEmpty()) return ""
        val terms = Regex("[a-z0-9_.-]{2,}").findAll(query.lowercase()).map { it.value }.toSet()
        val scored = snips.map { s ->
            val hay = "${s.name} ${s.content.take(200)}".lowercase()
            val score = terms.count { hay.contains(it) }
            Pair(s, score)
        }
        val ranked = scored.sortedByDescending { it.second }.take(maxItems)
        val sb = StringBuilder()
        sb.append("[Local Toolbox Snippets & Scripts]\n")
        for ((s, score) in ranked) {
            val firstLine = s.content.lineSequence().firstOrNull { it.isNotBlank() }?.take(120) ?: ""
            sb.append("- ").append(s.name)
            if (score > 0) sb.append(" (match=").append(score).append(")")
            if (firstLine.isNotEmpty()) sb.append(": ").append(firstLine)
            sb.append("\n")
            if (score > 0 && s.content.isNotBlank()) {
                sb.append("  body: ").append(s.content.trim().take(maxCharsPerItem).replace("\n", " \n ")).append("\n")
            }
        }
        return sb.toString().trim()
    }

    private fun buildHostContext(): String {
        val hosts = vault.loadHosts()
        val active = hosts.firstOrNull { it.id == vault.activeHostId } ?: hosts.firstOrNull()
        val label = active?.name?.takeIf { it.isNotBlank() } ?: vault.sshHost
        val tags = active?.tags?.takeIf { it.isNotBlank() } ?: "none"
        val defDir = active?.defaultDir?.takeIf { it.isNotBlank() } ?: "/home/${vault.sshUser}"
        return "name=$label, endpoint=${vault.sshUser}@${vault.sshHost}:${vault.sshPort}, auth=${vault.sshAuth}, tags=$tags, defaultDir=$defDir, browseDir=${currentBrowsePath.ifBlank { defDir }}"
    }

    private suspend fun buildSftpContext(svc: SshDeckService, goal: String): String {
        return try {
            val browse = currentBrowsePath.ifBlank { defaultBrowserPath() }
            val roots = listOf(browse, "/home/${vault.sshUser}", "/var/log").distinct()
            val sb = StringBuilder()
            for (dir in roots) {
                val entries = svc.listDir(dir)
                    .filter { it.name != "." && it.name != ".." }
                    .sortedWith(compareBy<RemoteEntry> { !it.isDirectory }.thenBy { it.name })
                    .take(25)
                if (entries.isNotEmpty()) {
                    sb.append(dir).append(": ")
                    sb.append(entries.joinToString(", ") { e ->
                        if (e.isDirectory) "${e.name}/" else "${e.name}(${e.size}B)"
                    })
                    sb.append("\n")
                }
            }
            val recentLogs = LogBus.snapshot().takeLast(12).joinToString(" | ") { LogBus.format(it) }
            if (recentLogs.isNotBlank()) {
                sb.append("recent_deck_logs: ").append(recentLogs.takeLast(1200)).append("\n")
            }
            if (goal.lowercase().contains("log")) {
                val syslog = svc.readFile("/var/log/syslog", maxBytes = 8192L)
                if (!syslog.startsWith("Not connected.") && !syslog.startsWith("File too large")) {
                    sb.append("syslog_tail: ").append(syslog.takeLast(1200).replace("\n", " | ")).append("\n")
                }
            }
            sb.toString().trim()
        } catch (_: Exception) {
            ""
        }
    }


    private fun showMaxStepsDialog() {
        val presets = arrayOf("4", "8", "12", "20", "30", "50", "Custom…")
        val current = vault.maxSteps
        AlertDialog.Builder(this)
            .setTitle("Agent Max Steps (current: $current)")
            .setItems(presets) { _, which ->
                if (which < presets.size - 1) {
                    val chosen = presets[which].toInt()
                    vault.maxSteps = chosen
                    stepsButton?.text = "Steps: ${vault.maxSteps}"
                    LogBus.system("Agent max steps set to ${vault.maxSteps}.")
                } else {
                    val input = EditText(this).apply {
                        inputType = InputType.TYPE_CLASS_NUMBER
                        setText(vault.maxSteps.toString())
                        hint = "1 - 200"
                    }
                    AlertDialog.Builder(this)
                        .setTitle("Custom Max Steps")
                        .setView(input)
                        .setPositiveButton("Set") { _, _ ->
                            val parsed = input.text.toString().trim().toIntOrNull()
                            if (parsed != null && parsed >= 1) {
                                vault.maxSteps = parsed.coerceIn(1, 200)
                                stepsButton?.text = "Steps: ${vault.maxSteps}"
                                LogBus.system("Agent max steps set to ${vault.maxSteps}.")
                            } else {
                                LogBus.error("Enter a valid step count (1-200).")
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }


    private fun needsAskpass(res: ExecResult): Boolean {
        val low = res.output.lowercase()

        return low.contains("sudo: a password is required") ||
            low.contains("sudo: no tty present") ||
            low.contains("sorry, try again") ||
            low.contains("incorrect password") ||
            low.contains("authentication failure") ||
            low.contains("password:") ||
            low.contains("askpass")
    }

    private suspend fun promptAskpass(promptText: String, timeoutSeconds: Long = 600L): String? =
        suspendCancellableCoroutine { cont ->
            val input = EditText(this).apply {
                hint = "Enter sudo / askpass secret"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            var timer: CountDownTimer? = null
            var settled = false
            fun finish(value: String?) {
                if (settled) return
                settled = true
                timer?.cancel()
                if (cont.isActive) cont.resume(value)
            }
            val dialog = AlertDialog.Builder(this)
                .setTitle("Sudo Password (${timeoutSeconds}s)")
                .setMessage(promptText)
                .setView(input)
                .setPositiveButton("Send") { _, _ -> finish(input.text.toString()) }
                .setNegativeButton("Cancel") { _, _ -> finish(null) }
                .setOnCancelListener { finish(null) }
                .setOnDismissListener { finish(null) }
                .create()
            timer = object : CountDownTimer(timeoutSeconds * 1000L, 1000L) {
                override fun onTick(millisUntilFinished: Long) {
                    val totalSecs = (millisUntilFinished / 1000L).coerceAtLeast(0L)
                    val label = if (totalSecs >= 60L) {
                        val mins = totalSecs / 60L
                        val secs = totalSecs % 60L
                        "${mins}m ${secs.toString().padStart(2, '0')}s left"
                    } else {
                        "${totalSecs}s left"
                    }
                    dialog.setTitle("Sudo Password ($label)")
                }
                override fun onFinish() {
                    dialog.dismiss()
                    finish(null)
                }
            }
            cont.invokeOnCancellation {
                timer?.cancel()
                dialog.dismiss()
            }
            dialog.show()
            timer.start()
        }

    private fun enforceSudoAskpassFlag(command: String): String {
        val sanitized = command
            .replace(Regex("""(?i)echo\s+[^|;]+\|\s*sudo\s+-S\b"""), "sudo -A")
            .replace(Regex("""\bsudo\s+-S\b"""), "sudo -A")
        val trimmed = sanitized.trimStart()
        if (trimmed.startsWith("sudo ") && !Regex("""(^|\s)-[A-Za-z]*A""").containsMatchIn(sanitized)) {
            return sanitized.replaceFirst(Regex("""\bsudo\b"""), "sudo -A")
        }
        return sanitized
    }

    private suspend fun execCommandWithAskpass(svc: SshDeckService, command: String): ExecResult {
        val safeCommand = enforceSudoAskpassFlag(command)
        val hasSudo = Regex("""\bsudo\b""").containsMatchIn(safeCommand)
        if (!vault.askpassEnabled || !hasSudo) {
            return svc.exec(safeCommand)
        }

        val now = System.currentTimeMillis()
        val cached = sessionAskpassSecret?.takeIf { it.isNotEmpty() && now < askpassExpiresAtMs }
        if (cached != null) {
            val cachedRes = svc.execWithAskpass(safeCommand, cached)
            if (!(cachedRes.exitCode != 0 && needsAskpass(cachedRes))) {
                return cachedRes
            }
            sessionAskpassSecret = null
            askpassExpiresAtMs = 0L
        }

        val promptLabel = "Sudo authentication required:\n$safeCommand"
        val secret = promptAskpass(promptLabel, timeoutSeconds = 600L)
        if (secret.isNullOrEmpty()) {
            return ExecResult(
                exitCode = 1,
                output = "sudo askpass cancelled or timed out"
            )
        }
        sessionAskpassSecret = secret
        askpassExpiresAtMs = System.currentTimeMillis() + askpassLeaseDurationMs
        var res = svc.execWithAskpass(safeCommand, secret)
        if (res.exitCode != 0 && needsAskpass(res)) {
            sessionAskpassSecret = null
            askpassExpiresAtMs = 0L
            val retrySecret = promptAskpass("Password rejected. Retry (${safeCommand}):", timeoutSeconds = 600L)
            if (!retrySecret.isNullOrEmpty()) {
                sessionAskpassSecret = retrySecret
                askpassExpiresAtMs = System.currentTimeMillis() + askpassLeaseDurationMs
                res = svc.execWithAskpass(safeCommand, retrySecret)
            }
        }
        return res
    }

    private suspend fun confirmCommand(command: String): Boolean = suspendCancellableCoroutine { cont ->
        val dialog = AlertDialog.Builder(this)
            .setTitle("Approve SSH command")
            .setMessage(command)
            .setPositiveButton("Run") { _, _ ->
                if (cont.isActive) cont.resume(true)
            }
            .setNegativeButton("Skip") { _, _ ->
                if (cont.isActive) cont.resume(false)
            }
            .setOnCancelListener {
                if (cont.isActive) cont.resume(false)
            }
            .create()
        cont.invokeOnCancellation { dialog.dismiss() }
        dialog.show()
    }


    private fun buildLibraryTab(): View {
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // --- Inline AI-Assisted Builder Card ---
        val builderCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable()
            setPadding(12, 12, 12, 12)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10 }
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 8)
        }
        val titleTv = TextView(this).apply {
            text = "Library & Toolbox Builder"
            setTextColor(fgColor)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val refreshBtn = Button(this).apply {
            text = "Refresh"
            isAllCaps = false
            textSize = 11f
            styleActionButton(this, active = false)
            setOnClickListener { refreshLibraryTab() }
        }
        headerRow.addView(titleTv)
        headerRow.addView(refreshBtn)
        builderCard.addView(headerRow)

        val optRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 8)
        }
        builderKindSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("script", "snippet", "skill")
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = 8 }
        }
        builderNameBox = EditText(this).apply {
            hint = "Name (e.g. disk-check.sh)"
            setHintTextColor(mutedColor)
            setTextColor(fgColor)
            setBackgroundColor(0xFF0E131B.toInt())
            setPadding(10, 8, 10, 8)
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        optRow.addView(builderKindSpinner)
        optRow.addView(builderNameBox)
        builderCard.addView(optRow)

        builderLogBox = EditText(this).apply {
            hint = "Draft script, snippet, or skill content here…"
            setHintTextColor(mutedColor)
            setTextColor(fgColor)
            typeface = Typeface.MONOSPACE
            textSize = 12f
            minLines = 7
            gravity = Gravity.TOP or Gravity.START
            setBackgroundColor(0xFF0E131B.toInt())
            setPadding(10, 10, 10, 10)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 8 }
        }
        builderCard.addView(builderLogBox)

        builderAiPromptBox = EditText(this).apply {
            hint = "Ask AI to draft or refine (e.g. check docker logs & restart if unhealthy)…"
            setHintTextColor(mutedColor)
            setTextColor(fgColor)
            setBackgroundColor(0xFF0E131B.toInt())
            setPadding(10, 8, 10, 8)
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 8 }
        }
        builderCard.addView(builderAiPromptBox)

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val clearBtn = Button(this).apply {
            text = "Clear"
            isAllCaps = false
            textSize = 12f
            styleActionButton(this, active = false)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = 8 }
            setOnClickListener {
                builderNameBox.setText("")
                builderLogBox.setText("")
                builderAiPromptBox.setText("")
            }
        }
        val aiBtn = Button(this).apply {
            text = "AI Draft"
            isAllCaps = false
            textSize = 12f
            styleActionButton(this, active = true)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = 8 }
            setOnClickListener { runInlineBuilderAi() }
        }
        val saveBtn = Button(this).apply {
            text = "Save / Sync"
            isAllCaps = false
            textSize = 12f
            styleActionButton(this, active = true)
            setOnClickListener { saveInlineBuilderArtifact() }
        }
        actionRow.addView(clearBtn)
        actionRow.addView(aiBtn)
        actionRow.addView(saveBtn)
        builderCard.addView(actionRow)
        col.addView(builderCard)

        // --- Saved Scripts, Snippets & GitHub Skills List Card ---
        val listCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable()
            setPadding(12, 12, 12, 12)
        }
        val listHeader = TextView(this).apply {
            text = "Saved Toolbox & Skills"
            setTextColor(fgColor)
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, 6)
        }
        listCard.addView(listHeader)

        libraryListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        listCard.addView(libraryListContainer)
        col.addView(listCard)

        scroll.addView(col)
        return scroll
    }

    private fun runInlineBuilderAi() {
        val kind = builderKindSpinner.selectedItem?.toString() ?: "script"
        val name = builderNameBox.text.toString().trim().ifEmpty { "untitled" }
        val prompt = builderAiPromptBox.text.toString().trim()
        val cur = builderLogBox.text.toString()
        if (prompt.isEmpty() && cur.isBlank()) {
            LogBus.system("Enter a prompt in the AI box (or paste a draft above) first.")
            return
        }
        lifecycleScope.launch {
            try {
                LogBus.system("Drafting $kind '$name' with Gemini…")
                val draft = withContext(Dispatchers.IO) {
                    val skillCtx = if (vault.useSkills) skillSync.consult(prompt.ifBlank { name }) else ""
                    gemini.draftOrRefineArtifact(kind, name, prompt, cur, buildHostContext(), skillCtx)
                }
                builderLogBox.setText(draft)
                LogBus.ok("AI updated $kind draft '$name'.")
            } catch (e: Exception) {
                LogBus.error("AI draft failed: ${e.message}")
            }
        }
    }

    private fun saveInlineBuilderArtifact() {
        val kind = builderKindSpinner.selectedItem?.toString() ?: "script"
        val name = builderNameBox.text.toString().trim().ifEmpty { "untitled" }
        val content = builderLogBox.text.toString()
        if (content.isBlank()) {
            LogBus.error("Draft content is empty.")
            return
        }
        if (kind == "skill") {
            if (!skillSync.isConfigured()) {
                LogBus.error("Set Skill Repo in Config/Settings to push skills.")
                return
            }
            lifecycleScope.launch {
                try {
                    val created = withContext(Dispatchers.IO) {
                        skillSync.writeAreaItem(GitHubSkillSync.RepoArea.SKILLS, name, content, ".md")
                    }
                    LogBus.ok("Pushed skill to ${created.path}")
                    refreshLibraryTab()
                } catch (e: Exception) {
                    LogBus.error("Skill push failed: ${e.message}")
                }
            }
        } else {
            val items = vault.loadSnippets().toMutableList()
            val clean = name.removePrefix("script:").removePrefix("snippet:")
            val storedName = "$kind:$clean"
            val idx = items.indexOfFirst { it.name == storedName || it.name == clean }
            if (idx >= 0) items[idx] = Snippet(storedName, content) else items.add(Snippet(storedName, content))
            vault.saveSnippets(items)
            LogBus.ok("Saved $kind '$clean' locally.")
            if (skillSync.isConfigured() && vault.githubPat.isNotBlank()) {
                lifecycleScope.launch {
                    try {
                        val ext = if (kind == "script") ".sh" else ".txt"
                        val synced = withContext(Dispatchers.IO) {
                            skillSync.writeAreaItem(GitHubSkillSync.RepoArea.LIBRARY, clean, content, ext)
                        }
                        LogBus.ok("Synced $kind to ${synced.path}")
                        refreshLibraryTab()
                    } catch (e: Exception) {
                        LogBus.error("Library git sync failed: ${e.message}")
                    }
                }
            } else {
                refreshLibraryTab()
            }
        }
    }

    private fun refreshLibraryTab() {
        libraryListContainer.removeAllViews()

        // 1. Local Scripts & Snippets
        val snipsHeader = TextView(this).apply {
            text = "Local Scripts & Snippets"
            setTextColor(accentColor)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(4, 6, 4, 4)
        }
        libraryListContainer.addView(snipsHeader)

        val snips = vault.loadSnippets()
        if (snips.isEmpty()) {
            libraryListContainer.addView(TextView(this).apply {
                text = "No local scripts/snippets saved yet."
                setTextColor(mutedColor)
                textSize = 12f
                setPadding(6, 4, 6, 8)
            })
        } else {
            for ((i, snip) in snips.withIndex()) {
                val isScript = snip.name.startsWith("script:")
                val cleanName = snip.name.removePrefix("script:").removePrefix("snippet:")
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(6, 8, 6, 8)
                }
                val tv = TextView(this).apply {
                    text = "${if (isScript) "📜" else "⚡"} $cleanName (${snip.content.length}B)"
                    setTextColor(fgColor)
                    textSize = 12f
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setOnClickListener {
                        builderKindSpinner.setSelection(if (isScript) 0 else 1)
                        builderNameBox.setText(cleanName)
                        builderLogBox.setText(snip.content)
                    }
                }
                val runBtn = Button(this).apply {
                    text = "Run"
                    isAllCaps = false
                    textSize = 11f
                    setOnClickListener {
                        val svc = service
                        if (svc == null || svc.state.value != ConnectionState.CONNECTED) {
                            LogBus.error("Connect over SSH first.")
                        } else {
                            LogBus.user("[${if (isScript) "script" else "snippet"}:$cleanName]")
                            switchTab(Tab.RUN)
                            lifecycleScope.launch {
                                val res = execCommandWithAskpass(svc, snip.content)
                                if (res.output.isNotBlank()) {
                                    if (res.exitCode == 0) LogBus.ok(res.output) else LogBus.error(res.output)
                                }
                                LogBus.system("exit=${res.exitCode ?: "unknown"}")
                            }
                        }
                    }
                }
                val delBtn = Button(this).apply {
                    text = "Del"
                    isAllCaps = false
                    textSize = 11f
                    setOnClickListener {
                        val updated = vault.loadSnippets().toMutableList()
                        if (i in updated.indices) updated.removeAt(i)
                        vault.saveSnippets(updated)
                        refreshLibraryTab()
                    }
                }
                row.addView(tv)
                row.addView(runBtn)
                row.addView(delBtn)
                libraryListContainer.addView(row)
            }
        }

        // 2. GitHub Skills & Library (async)
        val ghHeader = TextView(this).apply {
            text = "GitHub Skills & Library"
            setTextColor(accentColor)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(4, 12, 4, 4)
        }
        libraryListContainer.addView(ghHeader)

        if (!skillSync.isConfigured()) {
            libraryListContainer.addView(TextView(this).apply {
                text = "Configure Skill Repo in Config/Settings to browse GitHub items."
                setTextColor(mutedColor)
                textSize = 12f
                setPadding(6, 4, 6, 8)
            })
            return
        }

        lifecycleScope.launch {
            try {
                val skills = withContext(Dispatchers.IO) { skillSync.list(force = true) }
                val libItems = withContext(Dispatchers.IO) { skillSync.listArea(GitHubSkillSync.RepoArea.LIBRARY) }
                if (skills.isEmpty() && libItems.isEmpty()) {
                    libraryListContainer.addView(TextView(this@MainActivity).apply {
                        text = "No skills or library files found in ${vault.skillRepo}."
                        setTextColor(mutedColor)
                        textSize = 12f
                        setPadding(6, 4, 6, 8)
                    })
                    return@launch
                }
                for (sk in skills) {
                    val row = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(6, 6, 6, 6)
                    }
                    val tv = TextView(this@MainActivity).apply {
                        text = "📘 ${sk.name}"
                        setTextColor(fgColor)
                        textSize = 12f
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        setOnClickListener {
                            lifecycleScope.launch {
                                try {
                                    val body = withContext(Dispatchers.IO) { skillSync.read(sk) }
                                    builderKindSpinner.setSelection(2)
                                    builderNameBox.setText(sk.name)
                                    builderLogBox.setText(body)
                                } catch (e: Exception) {
                                    LogBus.error("Read failed: ${e.message}")
                                }
                            }
                        }
                    }
                    val delBtn = Button(this@MainActivity).apply {
                        text = "Del"
                        isAllCaps = false
                        textSize = 11f
                        setOnClickListener {
                            lifecycleScope.launch {
                                try {
                                    withContext(Dispatchers.IO) { skillSync.deletePath(sk.path, sk.sha) }
                                    LogBus.ok("Deleted ${sk.path}")
                                    refreshLibraryTab()
                                } catch (e: Exception) {
                                    LogBus.error("Delete failed: ${e.message}")
                                }
                            }
                        }
                    }
                    row.addView(tv)
                    row.addView(delBtn)
                    libraryListContainer.addView(row)
                }
                for (item in libItems) {
                    val row = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(6, 6, 6, 6)
                    }
                    val tv = TextView(this@MainActivity).apply {
                        text = "🧰 ${item.name}"
                        setTextColor(fgColor)
                        textSize = 12f
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        setOnClickListener {
                            lifecycleScope.launch {
                                try {
                                    val body = withContext(Dispatchers.IO) { skillSync.readPath(item.path) }
                                    builderKindSpinner.setSelection(if (item.name.endsWith(".sh")) 0 else 1)
                                    builderNameBox.setText(item.name)
                                    builderLogBox.setText(body)
                                } catch (e: Exception) {
                                    LogBus.error("Read failed: ${e.message}")
                                }
                            }
                        }
                    }
                    val delBtn = Button(this@MainActivity).apply {
                        text = "Del"
                        isAllCaps = false
                        textSize = 11f
                        setOnClickListener {
                            lifecycleScope.launch {
                                try {
                                    withContext(Dispatchers.IO) { skillSync.deletePath(item.path, item.sha) }
                                    LogBus.ok("Deleted ${item.path}")
                                    refreshLibraryTab()
                                } catch (e: Exception) {
                                    LogBus.error("Delete failed: ${e.message}")
                                }
                            }
                        }
                    }
                    row.addView(tv)
                    row.addView(delBtn)
                    libraryListContainer.addView(row)
                }
            } catch (e: Exception) {
                LogBus.error("GitHub library load failed: ${e.message}")
            }
        }
    }

    private var currentRepoPath: String = ""

    private fun renderRepoBreadcrumbs(path: String) {
        breadcrumbBar.removeAllViews()
        val rootBtn = Button(this).apply {
            text = "${vault.skillRepo}/"
            isAllCaps = false
            textSize = 11f
            setOnClickListener { loadGitHubRepoInFiles("") }
        }
        breadcrumbBar.addView(rootBtn)
        val parts = path.split("/").filter { it.isNotEmpty() }
        var acc = ""
        for (part in parts) {
            acc = if (acc.isEmpty()) part else "$acc/$part"
            val target = acc
            val chip = Button(this).apply {
                text = part
                isAllCaps = false
                textSize = 11f
                setOnClickListener { loadGitHubRepoInFiles(target) }
            }
            breadcrumbBar.addView(chip)
        }
    }

    private fun loadGitHubRepoInFiles(repoPath: String = currentRepoPath) {
        currentRepoPath = repoPath.trim('/')
        breadcrumbBar.removeAllViews()
        fileListContainer.removeAllViews()
        if (!skillSync.isConfigured()) {
            fileListContainer.addView(TextView(this).apply {
                text = "Configure Skill Repo (owner/repo) in Settings to browse & push here."
                setTextColor(mutedColor)
                textSize = 12f
                setPadding(8, 12, 8, 12)
            })
            return
        }
        renderRepoBreadcrumbs(currentRepoPath)
        lifecycleScope.launch {
            try {
                val entries = withContext(Dispatchers.IO) { skillSync.listPath(currentRepoPath) }
                fileListContainer.removeAllViews()
                if (currentRepoPath.isNotEmpty()) {
                    val parent = currentRepoPath.substringBeforeLast('/', "")
                    fileListContainer.addView(makeFileRow("📁", "..", "up") { loadGitHubRepoInFiles(parent) })
                }
                val defaultKind = when {
                    currentRepoPath.startsWith("library") -> "script"
                    currentRepoPath.startsWith("skills") -> "skill"
                    else -> "skill"
                }
                fileListContainer.addView(makeFileRow("➕", "New file in ${currentRepoPath.ifEmpty { "repo root" }}", "push") {
                    showAiArtifactDialog(defaultKind, if (currentRepoPath.isEmpty()) "new-skill.md" else "$currentRepoPath/new-file.md", "")
                })
                for (entry in entries) {
                    if (entry.isDir) {
                        fileListContainer.addView(makeFileRow("📁", "${entry.name}/", "dir") {
                            loadGitHubRepoInFiles(entry.path)
                        })
                    } else {
                        val row = LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(8, 10, 8, 10)
                        }
                        val nameTv = TextView(this@MainActivity).apply {
                            text = "📄  ${entry.name}"
                            setTextColor(fgColor)
                            textSize = 13f
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            setOnClickListener {
                                lifecycleScope.launch {
                                    try {
                                        val body = withContext(Dispatchers.IO) { skillSync.readPath(entry.path) }
                                        editingGitHubSkill = Skill(entry.name, entry.path, entry.sha)
                                        currentEditingPath = entry.path
                                        fileEditorTitle.text = "github:${entry.path}"
                                        fileEditorView.setText(body)
                                    } catch (e: Exception) {
                                        LogBus.error("Repo read failed: ${e.message}")
                                    }
                                }
                            }
                        }
                        val delBtn = Button(this@MainActivity).apply {
                            text = "Delete"
                            isAllCaps = false
                            textSize = 11f
                            setOnClickListener { confirmDeleteGitHubEntry(entry) }
                        }
                        row.addView(nameTv)
                        row.addView(delBtn)
                        fileListContainer.addView(row)
                    }
                }
            } catch (e: Exception) {
                LogBus.error("Repo list failed: ${e.message}")
            }
        }
    }

    private fun confirmDeleteGitHubEntry(entry: GitHubSkillSync.RepoEntry) {
        AlertDialog.Builder(this)
            .setTitle("Delete from GitHub?")
            .setMessage("Delete ${entry.path} from ${vault.skillRepo}?")
            .setPositiveButton("Delete") { _, _ ->
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) { skillSync.deletePath(entry.path, entry.sha) }
                        LogBus.ok("Deleted ${entry.path} from ${vault.skillRepo}")
                        loadGitHubRepoInFiles(currentRepoPath)
                        if (activeTab == Tab.LIBRARY) refreshLibraryTab()
                    } catch (e: Exception) {
                        LogBus.error("Delete failed: ${e.message}")
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showAiArtifactDialog(defaultKind: String, initialName: String, initialContent: String) {
        builderKindSpinner.setSelection(when (defaultKind) { "snippet" -> 1; "skill" -> 2; else -> 0 })
        builderNameBox.setText(initialName)
        builderLogBox.setText(initialContent)
        switchTab(Tab.LIBRARY)
        return
        @Suppress("UNUSED_EXPRESSION")
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 12)
        }
        val kindEt = EditText(this).apply { hint = "Type: snippet, script, or skill"; setText(defaultKind) }
        val nameEt = EditText(this).apply { hint = "Name (e.g. disk-check.sh or docker-logs.md)"; setText(initialName) }
        val goalEt = EditText(this).apply { hint = "What should the AI write or improve?" }
        val bodyEt = EditText(this).apply {
            hint = "Content (AI will generate or refine this)"
            setText(initialContent)
            typeface = Typeface.MONOSPACE
            minLines = 6
        }
        listOf(kindEt, nameEt, goalEt, bodyEt).forEach { box.addView(it) }

        AlertDialog.Builder(this)
            .setTitle("AI-Assisted Builder")
            .setView(ScrollView(this).apply { addView(box) })
            .setNeutralButton("AI Draft") { _, _ ->
                val kind = kindEt.text.toString().trim().lowercase().ifEmpty { "script" }
                val n = nameEt.text.toString().trim().ifEmpty { "untitled" }
                val g = goalEt.text.toString().trim()
                val cur = bodyEt.text.toString()
                lifecycleScope.launch {
                    try {
                        val draft = withContext(Dispatchers.IO) {
                            val skillCtx = if (vault.useSkills) skillSync.consult(g.ifBlank { n }) else ""
                            gemini.draftOrRefineArtifact(kind, n, g, cur, buildHostContext(), skillCtx)
                        }
                        showAiArtifactDialog(kind, n, draft)
                    } catch (e: Exception) {
                        LogBus.error("AI Draft failed: ${e.message}")
                    }
                }
            }
            .setPositiveButton("Save / Push") { _, _ ->
                val kind = kindEt.text.toString().trim().lowercase().ifEmpty { "script" }
                val n = nameEt.text.toString().trim().ifEmpty { "untitled" }
                val content = bodyEt.text.toString()
                if (kind == "skill") {
                    if (!skillSync.isConfigured()) {
                        LogBus.error("Set Skill Repo in Settings to push skills.")
                        return@setPositiveButton
                    }
                    lifecycleScope.launch {
                        try {
                            val created = withContext(Dispatchers.IO) { skillSync.create(n, content) }
                            LogBus.ok("Pushed skill ${created.path} to GitHub.")
                        } catch (e: Exception) {
                            LogBus.error("Skill push failed: ${e.message}")
                        }
                    }
                } else {
                    val items = vault.loadSnippets().toMutableList()
                    val idx = items.indexOfFirst { it.name == n }
                    if (idx >= 0) items[idx] = Snippet(n, content) else items.add(Snippet(n, content))
                    vault.saveSnippets(items)
                    LogBus.ok("Saved $kind '$n' to Library.")
                    if (activeTab == Tab.LIBRARY) refreshLibraryTab()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun normalizeSkillStem(name: String): String =
        name.lowercase()
            .removeSuffix(".md")
            .removeSuffix(".txt")
            .replace(Regex("""[-_]+(v\d+|fix|new|old|copy|draft|temp)$"""), "")
            .replace(Regex("[^a-z0-9]+"), "")

    private fun maybeProposeNewSkill(
        goal: String,
        stepsTaken: Int,
        summary: String,
        transcript: String,
        skillCheckHits: Int = 0
    ) {
        val minSteps = vault.skillCreationMinSteps
        if (skillCheckHits < 1 && stepsTaken < minSteps) {
            LogBus.system("Skill/toolbox audit skipped: hits=$skillCheckHits, steps=$stepsTaken (gate=$minSteps).")
            return
        }
        if (!skillSync.isConfigured() || vault.githubPat.isBlank()) {
            LogBus.system("Skill/toolbox audit skipped: GitHub repo or PAT not configured.")
            return
        }
        lifecycleScope.launch {
            // ===== Gate Check: Should a skill or script be created/audited? =====
            val shouldRunCycles = try {
                val gateCheck = withContext(Dispatchers.IO) {
                    gemini.evaluateNewSkill(
                        goal = goal,
                        stepsTaken = stepsTaken,
                        summary = summary,
                        transcript = transcript.takeLast(2500),
                        existingSkillNames = emptyList(),
                        hostContext = buildHostContext()
                    )
                }
                val positive = gateCheck.shouldCreate || (gateCheck.filename.isNotBlank() && gateCheck.content.isNotBlank())
                if (!positive) {
                    LogBus.system("Skill/script creation gate declined: ${gateCheck.reason.ifBlank { "not reusable" }}")
                }
                positive
            } catch (e: Exception) {
                LogBus.system("Skill/script gate check failed (${e.message}); skipping cycles.")
                false
            }
            if (!shouldRunCycles) return@launch

            // ===== 5-Step Skill Creation & Pruning Loop =====
            try {
                LogBus.system("[Skill 1/5] Evaluating task content & existing skills (hits=$skillCheckHits)...")
                val existingSkills = withContext(Dispatchers.IO) {
                    try { skillSync.list(force = true) } catch (_: Exception) { emptyList() }
                }
                val existingNames = existingSkills.map { it.name }
                val existingStems = existingNames.map { normalizeSkillStem(it) }.toSet()
                val audit = withContext(Dispatchers.IO) {
                    gemini.evaluateSkillCycle(goal, stepsTaken, summary, transcript, existingNames, buildHostContext())
                }

                LogBus.system("[Skill 2/5] Determining if a skill addition is worthwhile...")
                val prop = audit.proposal
                val shouldCreateSkill = prop != null && prop.filename.isNotBlank() && prop.content.isNotBlank()

                LogBus.system("[Skill 3/5] Checking existing skills for pruning (${audit.pruneCandidates.size} candidates)...")

                LogBus.system("[Skill 4/5] Applying skill pruning...")
                for (cand in audit.pruneCandidates) {
                    val sk = existingSkills.firstOrNull { it.name.equals(cand.filename, ignoreCase = true) } ?: continue
                    when (cand.action) {
                        "archive" -> {
                            try {
                                val body = withContext(Dispatchers.IO) { skillSync.read(sk) }
                                val archived = withContext(Dispatchers.IO) { skillSync.archiveAndDelete(sk, body) }
                                LogBus.ok("Pruned/archived ${sk.name} -> ${archived.path} (${cand.reason})")
                            } catch (e: Exception) {
                                LogBus.error("Skill prune failed for ${sk.name}: ${e.message}")
                            }
                        }
                        "merge" -> {
                            try {
                                val currentBody = withContext(Dispatchers.IO) { skillSync.read(sk) }
                                val merged = withContext(Dispatchers.IO) {
                                    gemini.draftOrRefineArtifact(
                                        "skill",
                                        sk.name,
                                        "Merge improvements from this run: $summary. Reason: ${cand.reason}",
                                        currentBody,
                                        buildHostContext(),
                                        transcript.takeLast(2000)
                                    )
                                }
                                val saved = withContext(Dispatchers.IO) { skillSync.create(sk.name, merged) }
                                LogBus.ok("Merged skill ${saved.path} (${cand.reason})")
                            } catch (e: Exception) {
                                LogBus.error("Skill merge failed for ${sk.name}: ${e.message}")
                            }
                        }
                    }
                }

                LogBus.system("[Skill 5/5] Creating/syncing new skill...")
                if (shouldCreateSkill && prop != null) {
                    val stem = normalizeSkillStem(prop.filename)
                    val targetName = if (existingNames.any { it.equals(prop.filename, ignoreCase = true) }) {
                        prop.filename
                    } else if (stem in existingStems) {
                        existingSkills.firstOrNull { normalizeSkillStem(it.name) == stem }?.name ?: prop.filename
                    } else {
                        prop.filename
                    }
                    try {
                        val hostSlug = vault.sshHost.ifBlank { "host" }
                        val hostCtx = buildHostContext()
                        val tail = transcript.takeLast(2000)
                        val (saved, envSaved) = withContext(Dispatchers.IO) {
                            skillSync.syncSkillAndEnv(targetName, prop.content, hostSlug) { prevEnv ->
                                gemini.draftOrRefineArtifact(
                                    "skill",
                                    "$hostSlug.md",
                                    "Update Terraform-like host environment map after completing goal '$goal' and syncing skill $targetName. Summary: $summary",
                                    prevEnv,
                                    hostCtx,
                                    tail
                                )
                            }
                        }
                        LogBus.ok("Created/synced skill ${saved.path} (${prop.reason})")
                        if (envSaved != null) LogBus.ok("Updated host env map ${envSaved.path}")
                    } catch (e: Exception) {
                        LogBus.error("Skill/env sync failed: ${e.message}")
                    }
                } else {
                    LogBus.system("No new skill warranted for this task.")
                }
            } catch (e: Exception) {
                LogBus.system("Skill cycle audit skipped: ${e.message}")
            }

            // ===== 4-Step Snippet/Script Toolbox Creation & Pruning Loop =====
            try {
                LogBus.system("[Toolbox 1/4] Evaluating commands for reusable scripts/snippets...")
                val existingLib = withContext(Dispatchers.IO) {
                    try { skillSync.listArea(GitHubSkillSync.RepoArea.LIBRARY) } catch (_: Exception) { emptyList() }
                }
                val libNames = existingLib.map { it.name }
                val tbAudit = withContext(Dispatchers.IO) {
                    gemini.evaluateToolboxCycle(goal, stepsTaken, summary, transcript, libNames, buildHostContext())
                }

                LogBus.system("[Toolbox 2/4] Checking existing library items for pruning (${tbAudit.pruneCandidates.size} candidates)...")

                LogBus.system("[Toolbox 3/4] Applying toolbox pruning...")
                for (cand in tbAudit.pruneCandidates) {
                    val item = existingLib.firstOrNull { it.name.equals(cand.filename, ignoreCase = true) } ?: continue
                    if (cand.action == "archive") {
                        try {
                            val body = withContext(Dispatchers.IO) { skillSync.readPath(item.path) }
                            val archived = withContext(Dispatchers.IO) {
                                skillSync.writeAreaItem(GitHubSkillSync.RepoArea.ARCHIVE, item.name, body, ".txt")
                            }
                            withContext(Dispatchers.IO) { skillSync.deletePath(item.path, item.sha) }
                            LogBus.ok("Archived library item ${item.name} -> ${archived.path}")
                        } catch (e: Exception) {
                            LogBus.error("Toolbox archive failed for ${item.name}: ${e.message}")
                        }
                    }
                }

                LogBus.system("[Toolbox 4/4] Saving new script/snippet to toolbox...")
                val tProp = tbAudit.proposal
                if (tProp != null && tProp.filename.isNotBlank() && tProp.content.isNotBlank()) {
                    val ext = if (tProp.kind == "script") ".sh" else ".txt"
                    val clean = tProp.filename.removePrefix("script:").removePrefix("snippet:")
                    val saved = withContext(Dispatchers.IO) {
                        skillSync.writeAreaItem(GitHubSkillSync.RepoArea.LIBRARY, clean, tProp.content, ext)
                    }
                    // Mirror into local snippets cache
                    val localItems = vault.loadSnippets().toMutableList()
                    val storedName = "${tProp.kind}:$clean"
                    val idx = localItems.indexOfFirst { it.name == storedName || it.name == clean }
                    if (idx >= 0) localItems[idx] = Snippet(storedName, tProp.content) else localItems.add(Snippet(storedName, tProp.content))
                    vault.saveSnippets(localItems)
                    LogBus.ok("Added ${tProp.kind} to toolbox: ${saved.path} (${tProp.reason})")
                } else {
                    LogBus.system("No new script/snippet warranted for this task.")
                }
            } catch (e: Exception) {
                LogBus.system("Toolbox cycle audit skipped: ${e.message}")
            }
        }
    }

    private fun showSnippetsDialog() {
        val items = vault.loadSnippets().toMutableList()
        val labels = items.map { "${it.name} (${it.content.length} chars)" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Snippets & Scripts")
            .setNeutralButton("+ New") { _, _ -> showSnippetEditorDialog(null, items) }
            .setNegativeButton("Close", null)
            .apply {
                if (labels.isNotEmpty()) {
                    setItems(labels) { _, which ->
                        val snip = items[which]
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle(snip.name)
                            .setItems(arrayOf("Run on Host", "Load into Editor", "Edit", "Delete")) { _, act ->
                                when (act) {
                                    0 -> {
                                        val svc = service
                                        if (svc == null || svc.state.value != ConnectionState.CONNECTED) {
                                            LogBus.error("Connect over SSH first.")
                                        } else {
                                            LogBus.user("[snippet:${snip.name}]")
                                            switchTab(Tab.RUN)
                                            lifecycleScope.launch {
                                                val res = execCommandWithAskpass(svc, snip.content)
                                                if (res.output.isNotBlank()) {
                                                    if (res.exitCode == 0) LogBus.ok(res.output) else LogBus.error(res.output)
                                                }
                                                LogBus.system("exit=${res.exitCode ?: "unknown"}")
                                            }
                                        }
                                    }
                                    1 -> {
                                        fileEditorView.setText(snip.content)
                                        switchTab(Tab.FILES)
                                        LogBus.system("Loaded snippet ${snip.name} into File Editor.")
                                    }
                                    2 -> showSnippetEditorDialog(snip, items)
                                    3 -> {
                                        items.removeAt(which)
                                        vault.saveSnippets(items)
                                        LogBus.system("Deleted snippet ${snip.name}.")
                                    }
                                }
                            }
                            .show()
                    }
                } else {
                    setMessage("No snippets or scripts saved yet. Tap + New to store reusable commands or scripts.")
                }
            }
            .show()
    }

    private fun showSnippetEditorDialog(existing: Snippet?, items: MutableList<Snippet>) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 12)
        }
        val nameEt = EditText(this).apply { hint = "Name (e.g. tail-logs, deploy)"; setText(existing?.name ?: "") }
        val bodyEt = EditText(this).apply {
            hint = "Command or script body"
            setText(existing?.content ?: "")
            typeface = Typeface.MONOSPACE
            minLines = 6
        }
        box.addView(nameEt)
        box.addView(bodyEt)
        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "New Snippet / Script" else "Edit Snippet")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val n = nameEt.text.toString().trim().ifEmpty { "snippet" }
                val c = bodyEt.text.toString()
                val updated = Snippet(n, c)
                val idx = items.indexOfFirst { it.name == existing?.name }
                if (idx >= 0) items[idx] = updated else items.add(updated)
                vault.saveSnippets(items)
                LogBus.ok("Saved snippet $n.")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSkillsDialog() {
        if (!skillSync.isConfigured()) {
            LogBus.error("Set Skill Repo (owner/repo) in Settings first.")
            return
        }
        lifecycleScope.launch {
            try {
                val skills = withContext(Dispatchers.IO) { skillSync.list(force = true) }
                val labels = skills.map { it.name }.toTypedArray()
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("GitHub Skills (${vault.skillRepo})")
                    .setNeutralButton("+ Save Scratchpad") { _, _ ->
                        val nameInput = EditText(this@MainActivity).apply { hint = "skill-name.md" }
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("Publish Skill to GitHub")
                            .setView(nameInput)
                            .setPositiveButton("Publish") { _, _ ->
                                val n = nameInput.text.toString().trim()
                                val content = fileEditorView.text.toString().ifBlank { vault.scratchpad }
                                lifecycleScope.launch {
                                    try {
                                        val created = withContext(Dispatchers.IO) { skillSync.create(n, content) }
                                        LogBus.ok("Published skill ${created.path}")
                                    } catch (e: Exception) {
                                        LogBus.error("Skill publish failed: ${e.message}")
                                    }
                                }
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                    .setNegativeButton("Close", null)
                    .apply {
                        if (labels.isNotEmpty()) {
                            setItems(labels) { _, which ->
                                val sk = skills[which]
                                lifecycleScope.launch {
                                    try {
                                        val body = withContext(Dispatchers.IO) { skillSync.read(sk) }
                                        AlertDialog.Builder(this@MainActivity)
                                            .setTitle(sk.name)
                                            .setMessage(body.take(2500))
                                            .setPositiveButton("Use in Editor") { _, _ ->
                                                fileEditorView.setText(body)
                                                switchTab(Tab.FILES)
                                            }
                                            .setNegativeButton("Close", null)
                                            .show()
                                    } catch (e: Exception) {
                                        LogBus.error("Skill read failed: ${e.message}")
                                    }
                                }
                            }
                        } else {
                            setMessage("No markdown/text skills found in ${vault.skillFolder}.")
                        }
                    }
                    .show()
            } catch (e: Exception) {
                LogBus.error("Skills list failed: ${e.message}")
            }
        }
    }

    private fun addLabeledField(parent: LinearLayout, label: String, field: EditText) {
        val tv = TextView(this).apply {
            text = label
            setTextColor(mutedColor)
            textSize = 11f
            setPadding(0, 14, 0, 2)
        }
        parent.addView(tv)
        parent.addView(field)
    }

    private fun showSettingsDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 20, 36, 16)
        }
        val hostEt = EditText(this).apply { hint = "SSH Host"; setText(vault.sshHost) }
        val userEt = EditText(this).apply { hint = "SSH User"; setText(vault.sshUser) }
        val passEt = EditText(this).apply {
            hint = "SSH Password"
            setText(vault.sshPassword)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val geminiEt = EditText(this).apply {
            hint = "Gemini API Key"
            setText(vault.geminiKey)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val repoEt = EditText(this).apply { hint = "Skill Repo (owner/repo)"; setText(vault.skillRepo) }
        val patEt = EditText(this).apply {
            hint = "GitHub PAT"
            setText(vault.githubPat)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val maxStepsEt = EditText(this).apply {
            hint = "1 - 200"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(vault.maxSteps.toString())
        }
        val skillIntervalEt = EditText(this).apply {
            hint = "1 - 50"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(vault.skillCheckInterval.toString())
        }
        val skillGateEt = EditText(this).apply {
            hint = "1 - 100"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(vault.skillCreationMinSteps.toString())
        }
        addLabeledField(box, "SSH Host", hostEt)
        addLabeledField(box, "SSH User", userEt)
        addLabeledField(box, "SSH Password", passEt)
        addLabeledField(box, "Gemini API Key", geminiEt)
        addLabeledField(box, "Skill Repo (owner/repo)", repoEt)
        addLabeledField(box, "GitHub PAT", patEt)
        addLabeledField(box, "Agent Max Steps", maxStepsEt)
        addLabeledField(box, "Skill / Toolbox Check Every N Steps", skillIntervalEt)
        addLabeledField(box, "Skill / Script Creation Min Steps", skillGateEt)

        val askpassCb = CheckBox(this).apply {
            text = "SSH_ASKPASS prompt for sudo/auth"
            isChecked = vault.askpassEnabled
            setPadding(0, 16, 0, 4)
        }
        val confirmCb = CheckBox(this).apply {
            text = "Confirm agent steps"
            isChecked = vault.confirmSteps
        }
        val relaxedCb = CheckBox(this).apply {
            text = "Relaxed guardrails (only destructive prompts)"
            isChecked = vault.relaxedGuardrails
        }
        val keepAliveCb = CheckBox(this).apply {
            text = "Keep-Alive wake lock"
            isChecked = vault.keepAlive
        }
        listOf(askpassCb, confirmCb, relaxedCb, keepAliveCb).forEach { box.addView(it) }

        val scroll = ScrollView(this).apply { addView(box) }
        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setView(scroll)
            .setPositiveButton("Save") { _, _ ->
                vault.sshHost = hostEt.text.toString()
                vault.sshUser = userEt.text.toString()
                vault.sshPassword = passEt.text.toString()
                vault.geminiKey = geminiEt.text.toString()
                vault.skillRepo = repoEt.text.toString()
                vault.githubPat = patEt.text.toString()
                val parsedSteps = maxStepsEt.text.toString().trim().toIntOrNull()
                if (parsedSteps != null && parsedSteps >= 1) {
                    vault.maxSteps = parsedSteps.coerceIn(1, 200)
                    stepsButton?.text = "Steps: ${vault.maxSteps}"
                }
                val parsedInterval = skillIntervalEt.text.toString().trim().toIntOrNull()
                if (parsedInterval != null && parsedInterval >= 1) {
                    vault.skillCheckInterval = parsedInterval.coerceIn(1, 50)
                }
                val parsedGate = skillGateEt.text.toString().trim().toIntOrNull()
                if (parsedGate != null && parsedGate >= 1) {
                    vault.skillCreationMinSteps = parsedGate.coerceIn(1, 100)
                }
                vault.askpassEnabled = askpassCb.isChecked
                vault.confirmSteps = confirmCb.isChecked
                vault.relaxedGuardrails = relaxedCb.isChecked
                vault.keepAlive = keepAliveCb.isChecked
                vault.syncActiveHostFromSettings()
                renderConnectionState(service?.state?.value ?: ConnectionState.DISCONNECTED)
                LogBus.system("Settings saved.")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun copyLogsToClipboard() {
        val text = logsFullView.text?.toString().orEmpty()
        if (text.isBlank()) {
            LogBus.system("No logs to copy.")
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("SSH Deck Logs", text))
        LogBus.ok("Copied ${text.length} chars of logs to clipboard.")
    }

    private fun exportConfigJson(): String {
        val hostsArr = org.json.JSONArray()
        for (h in vault.loadHosts()) {
            hostsArr.put(org.json.JSONObject().apply {
                put("id", h.id)
                put("name", h.name)
                put("host", h.host)
                put("port", h.port)
                put("user", h.user)
                put("auth", h.auth)
                put("password", h.password)
                put("key", h.key)
                put("passphrase", h.passphrase)
                put("defaultDir", h.defaultDir)
                put("tags", h.tags)
            })
        }
        val snipsArr = org.json.JSONArray()
        for (s in vault.loadSnippets()) {
            snipsArr.put(org.json.JSONObject().apply {
                put("name", s.name)
                put("content", s.content)
            })
        }
        val root = org.json.JSONObject().apply {
            put("version", 1)
            put("activeHostId", vault.activeHostId)
            put("sshHost", vault.sshHost)
            put("sshPort", vault.sshPort)
            put("sshUser", vault.sshUser)
            put("sshAuth", vault.sshAuth)
            put("sshPassword", vault.sshPassword)
            put("sshKey", vault.sshKey)
            put("sshPassphrase", vault.sshPassphrase)
            put("geminiKey", vault.geminiKey)
            put("githubPat", vault.githubPat)
            put("skillRepo", vault.skillRepo)
            put("skillFolder", vault.skillFolder)
            put("useSkills", vault.useSkills)
            put("askpassEnabled", vault.askpassEnabled)
            put("confirmSteps", vault.confirmSteps)
            put("keepAlive", vault.keepAlive)
            put("maxSteps", vault.maxSteps)
            put("scratchpad", vault.scratchpad)
            put("hosts", hostsArr)
            put("snippets", snipsArr)
        }
        return root.toString(2)
    }

    private fun importConfigJson(raw: String) {
        val root = org.json.JSONObject(raw)
        vault.sshHost = root.optString("sshHost", vault.sshHost)
        vault.sshPort = root.optInt("sshPort", vault.sshPort)
        vault.sshUser = root.optString("sshUser", vault.sshUser)
        vault.sshAuth = root.optString("sshAuth", vault.sshAuth)
        vault.sshPassword = root.optString("sshPassword", vault.sshPassword)
        vault.sshKey = root.optString("sshKey", vault.sshKey)
        vault.sshPassphrase = root.optString("sshPassphrase", vault.sshPassphrase)
        vault.geminiKey = root.optString("geminiKey", vault.geminiKey)
        vault.githubPat = root.optString("githubPat", vault.githubPat)
        vault.skillRepo = root.optString("skillRepo", vault.skillRepo)
        vault.skillFolder = root.optString("skillFolder", vault.skillFolder)
        vault.useSkills = root.optBoolean("useSkills", vault.useSkills)
        vault.askpassEnabled = root.optBoolean("askpassEnabled", vault.askpassEnabled)
        vault.confirmSteps = root.optBoolean("confirmSteps", vault.confirmSteps)
        vault.keepAlive = root.optBoolean("keepAlive", vault.keepAlive)
        vault.maxSteps = root.optInt("maxSteps", vault.maxSteps).coerceIn(1, 200)
        vault.scratchpad = root.optString("scratchpad", vault.scratchpad)

        val hostsArr = root.optJSONArray("hosts")
        if (hostsArr != null) {
            val importedHosts = mutableListOf<HostProfile>()
            for (i in 0 until hostsArr.length()) {
                val o = hostsArr.optJSONObject(i) ?: continue
                val hostVal = o.optString("host", "").trim()
                if (hostVal.isEmpty()) continue
                importedHosts.add(
                    HostProfile(
                        id = o.optString("id", UUID.randomUUID().toString()),
                        name = o.optString("name", hostVal),
                        host = hostVal,
                        port = o.optInt("port", 22).coerceIn(1, 65535),
                        user = o.optString("user", "pi"),
                        auth = o.optString("auth", "password"),
                        password = o.optString("password", ""),
                        key = o.optString("key", ""),
                        passphrase = o.optString("passphrase", ""),
                        defaultDir = o.optString("defaultDir", ""),
                        tags = o.optString("tags", "")
                    )
                )
            }
            vault.saveHosts(importedHosts)
            val activeId = root.optString("activeHostId", "")
            val match = importedHosts.firstOrNull { it.id == activeId } ?: importedHosts.firstOrNull()
            if (match != null) {
                vault.applyHostProfile(match)
            }
        }

        val snipsArr = root.optJSONArray("snippets")
        if (snipsArr != null) {
            val importedSnips = mutableListOf<Snippet>()
            for (i in 0 until snipsArr.length()) {
                val o = snipsArr.optJSONObject(i) ?: continue
                val name = o.optString("name", "").trim()
                if (name.isEmpty()) continue
                importedSnips.add(Snippet(name = name, content = o.optString("content", "")))
            }
            vault.saveSnippets(importedSnips)
        }

        stepsButton?.text = "Steps: ${vault.maxSteps}"
        hostsButton.text = activeHostLabel()
        renderConnectionState(service?.state?.value ?: ConnectionState.DISCONNECTED)
        refreshConfigSummary()
    }

    private fun showExportConfigDialog() {
        val json = exportConfigJson()
        val box = EditText(this).apply {
            setText(json)
            typeface = Typeface.MONOSPACE
            textSize = 11f
            minLines = 10
            setTextIsSelectable(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Export Config (Contains Secrets)")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Copy JSON") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("SSH Deck Config", json))
                LogBus.ok("Config JSON (with secrets & hosts) copied to clipboard.")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showImportConfigDialog() {
        val input = EditText(this).apply {
            hint = "Paste exported Config JSON here…"
            typeface = Typeface.MONOSPACE
            textSize = 11f
            minLines = 10
        }
        AlertDialog.Builder(this)
            .setTitle("Import Config (Overwrites Secrets & Hosts)")
            .setView(ScrollView(this).apply { addView(input) })
            .setPositiveButton("Import") { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.isEmpty()) {
                    LogBus.error("Paste config JSON before importing.")
                    return@setPositiveButton
                }
                try {
                    importConfigJson(raw)
                    LogBus.ok("Imported config, hosts, and secrets.")
                } catch (e: Exception) {
                    LogBus.error("Config import failed: ${e.message}")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}

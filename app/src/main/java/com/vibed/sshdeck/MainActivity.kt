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
import android.os.IBinder
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class MainActivity : AppCompatActivity() {

    private enum class Tab { TERMINAL, FILES, SETTINGS }

    private fun <T : View> bind(id: Int): Lazy<T> = lazy { findViewById<T>(id) }

    // ---------- views ----------
    private val chipStatus by bind<TextView>(R.id.chipStatus)
    private val swKeepAlive by bind<SwitchCompat>(R.id.swKeepAlive)
    private val btnConnect by bind<Button>(R.id.btnConnect)
    private val tabTerminal by bind<Button>(R.id.tabTerminal)
    private val tabFiles by bind<Button>(R.id.tabFiles)
    private val tabSettings by bind<Button>(R.id.tabSettings)
    private val paneTerminal by bind<View>(R.id.paneTerminal)
    private val paneFiles by bind<View>(R.id.paneFiles)
    private val paneSettings by bind<View>(R.id.paneSettings)

    private val consoleScroll by bind<ScrollView>(R.id.consoleScroll)
    private val console by bind<TextView>(R.id.console)
    private val etCommand by bind<EditText>(R.id.etCommand)
    private val cbTmux by bind<CheckBox>(R.id.cbTmux)
    private val btnRun by bind<Button>(R.id.btnRun)
    private val btnTmuxCapture by bind<Button>(R.id.btnTmuxCapture)
    private val btnCopyConsole by bind<Button>(R.id.btnCopyConsole)
    private val btnClearConsole by bind<Button>(R.id.btnClearConsole)
    private val etAiPrompt by bind<EditText>(R.id.etAiPrompt)
    private val btnAiGenerate by bind<Button>(R.id.btnAiGenerate)
    private val etAiResult by bind<EditText>(R.id.etAiResult)
    private val btnAiRun by bind<Button>(R.id.btnAiRun)
    private val swAutoExec by bind<SwitchCompat>(R.id.swAutoExec)
    private val etAgentGoal by bind<EditText>(R.id.etAgentGoal)
    private val etMaxSteps by bind<EditText>(R.id.etMaxSteps)
    private val swConfirm by bind<SwitchCompat>(R.id.swConfirm)
    private val btnAgentStart by bind<Button>(R.id.btnAgentStart)
    private val btnAgentStop by bind<Button>(R.id.btnAgentStop)
    private val btnToggleScratch by bind<Button>(R.id.btnToggleScratch)
    private val scratchPanel by bind<View>(R.id.scratchPanel)
    private val etScratch by bind<EditText>(R.id.etScratch)
    private val btnScratchRun by bind<Button>(R.id.btnScratchRun)
    private val btnScratchToLib by bind<Button>(R.id.btnScratchToLib)
    private val btnScratchClear by bind<Button>(R.id.btnScratchClear)
    private val etSnipName by bind<EditText>(R.id.etSnipName)
    private val btnSnipSave by bind<Button>(R.id.btnSnipSave)
    private val snipList by bind<LinearLayout>(R.id.snipList)
    private val btnPasteRun by bind<Button>(R.id.btnPasteRun)
    private val btnSkillsRefresh by bind<Button>(R.id.btnSkillsRefresh)
    private val btnSkillSave by bind<Button>(R.id.btnSkillSave)
    private val swUseSkills by bind<SwitchCompat>(R.id.swUseSkills)
    private val skillList by bind<LinearLayout>(R.id.skillList)

    private val etPath by bind<EditText>(R.id.etPath)
    private val btnPathGo by bind<Button>(R.id.btnPathGo)
    private val btnUp by bind<Button>(R.id.btnUp)
    private val btnRefreshDir by bind<Button>(R.id.btnRefreshDir)
    private val btnNewFile by bind<Button>(R.id.btnNewFile)
    private val btnNewDir by bind<Button>(R.id.btnNewDir)
    private val tvDir by bind<TextView>(R.id.tvDir)
    private val fileList by bind<LinearLayout>(R.id.fileList)
    private val tvOpenFile by bind<TextView>(R.id.tvOpenFile)
    private val etFileContent by bind<EditText>(R.id.etFileContent)
    private val btnFileSave by bind<Button>(R.id.btnFileSave)
    private val btnFileDelete by bind<Button>(R.id.btnFileDelete)
    private val btnFileClose by bind<Button>(R.id.btnFileClose)

    private val etGeminiKey by bind<EditText>(R.id.etGeminiKey)
    private val btnGeminiValidate by bind<Button>(R.id.btnGeminiValidate)
    private val btnModelsRefresh by bind<Button>(R.id.btnModelsRefresh)
    private val tvGeminiStatus by bind<TextView>(R.id.tvGeminiStatus)
    private val spModel by bind<Spinner>(R.id.spModel)
    private val etGithubPat by bind<EditText>(R.id.etGithubPat)
    private val btnGithubValidate by bind<Button>(R.id.btnGithubValidate)
    private val tvGithubStatus by bind<TextView>(R.id.tvGithubStatus)
    private val etSkillRepo by bind<EditText>(R.id.etSkillRepo)
    private val etSkillFolder by bind<EditText>(R.id.etSkillFolder)
    private val etHost by bind<EditText>(R.id.etHost)
    private val etPort by bind<EditText>(R.id.etPort)
    private val etUser by bind<EditText>(R.id.etUser)
    private val rbPassword by bind<RadioButton>(R.id.rbPassword)
    private val rbKey by bind<RadioButton>(R.id.rbKey)
    private val etPassword by bind<EditText>(R.id.etPassword)
    private val etPrivateKey by bind<EditText>(R.id.etPrivateKey)
    private val etPassphrase by bind<EditText>(R.id.etPassphrase)
    private val etTmux by bind<EditText>(R.id.etTmux)
    private val etHeartbeat by bind<EditText>(R.id.etHeartbeat)
    private val btnSaveSettings by bind<Button>(R.id.btnSaveSettings)
    private val btnForgetHostKey by bind<Button>(R.id.btnForgetHostKey)

    // ---------- state ----------
    private lateinit var vault: CredentialVault
    private lateinit var gemini: GeminiClient
    private lateinit var skills: GitHubSkillSync

    private var service: SshDeckService? = null
    private var serviceJob: Job? = null
    private var agentJob: Job? = null
    private var agentHandle: AgentHandle? = null
    private var scratchSaveJob: Job? = null
    private var suppressKeepAlive = false
    private var currentDir = ""
    private var openFilePath: String? = null
    private var snippets: MutableList<Snippet> = ArrayList()
    private var skillCache: List<Skill> = emptyList()

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                LogBus.system("Notifications are off: the Keep-Alive notification is hidden, but the service still runs.")
            }
        }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = binder as? SshDeckService.LocalBinder ?: return
            service = local.getService()
            observeService()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            serviceJob?.cancel()
            renderState(ConnState.DISCONNECTED)
        }
    }

    // ---------- lifecycle ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.statusBarColor = BG
        window.navigationBarColor = BG

        vault = CredentialVault(applicationContext)
        gemini = GeminiClient(vault)
        skills = GitHubSkillSync(vault)

        applyTheme(findViewById<View>(android.R.id.content))
        spModel.background = rounded(FIELD, 8)

        loadSettingsIntoFields()
        wireTopBar()
        wireTerminal()
        wireAi()
        wireAgent()
        wireScratchAndLibrary()
        wireSkills()
        wireFiles()
        wireSettings()

        renderSnippets()
        showScratch(false)
        setAgentRunning(false)
        showTab(Tab.TERMINAL)
        renderState(ConnState.DISCONNECTED)
        requestNotificationPermission()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                console.text = ""
                for (line in LogBus.snapshot()) appendLine(line)
                LogBus.lines.collect { appendLine(it) }
            }
        }
        LogBus.system("SSH Deck ready. Set the host in Settings, then tap Connect.")
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, SshDeckService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        serviceJob?.cancel()
        service = null
        try {
            unbindService(connection)
        } catch (e: IllegalArgumentException) {
            // was not bound
        }
        super.onStop()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun observeService() {
        val s = service ?: return
        serviceJob?.cancel()
        serviceJob = lifecycleScope.launch {
            launch { s.state.collect { renderState(it) } }
            launch { s.keepAlive.collect { renderKeepAlive(it) } }
        }
    }

    // ---------- theme ----------

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun rounded(color: Int, radiusDp: Int): GradientDrawable {
        val drawable = GradientDrawable()
        drawable.setColor(color)
        drawable.cornerRadius = dp(radiusDp).toFloat()
        return drawable
    }

    private fun applyTheme(view: View) {
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) applyTheme(view.getChildAt(i))
        }
        if (view is CompoundButton) {
            view.setTextColor(TEXT)
            view.typeface = Typeface.MONOSPACE
        } else if (view is Button) {
            styleButton(view)
        } else if (view is EditText) {
            view.setTextColor(TEXT)
            view.setHintTextColor(HINT)
            view.typeface = Typeface.MONOSPACE
            view.background = rounded(FIELD, 8)
            view.setPadding(dp(10), dp(8), dp(10), dp(8))
        }
    }

    private fun styleButton(button: Button) {
        button.isAllCaps = false
        button.setTextColor(TEXT)
        button.textSize = 12f
        button.typeface = Typeface.MONOSPACE
        button.minHeight = 0
        button.minimumHeight = 0
        button.minWidth = 0
        button.minimumWidth = 0
        button.setPadding(dp(10), dp(7), dp(10), dp(7))
        button.background = rounded(BUTTON_BG, 8)
    }

    private fun setChip(state: ConnState) {
        val label: String
        val color: Int
        when (state) {
            ConnState.CONNECTED -> {
                label = "CONNECTED"
                color = OK_COLOR
            }
            ConnState.CONNECTING -> {
                label = "CONNECTING"
                color = WARN_COLOR
            }
            ConnState.RECONNECTING -> {
                label = "RECONNECTING"
                color = WARN_COLOR
            }
            ConnState.DISCONNECTED -> {
                label = "DISCONNECTED"
                color = SLATE
            }
        }
        chipStatus.text = "● $label"
        chipStatus.setTextColor(color)
        chipStatus.background = rounded(CHIP_BG, 12)
    }

    private fun renderState(state: ConnState) {
        setChip(state)
        btnConnect.text = if (state == ConnState.DISCONNECTED) "Connect" else "Disconnect"
    }

    private fun renderKeepAlive(on: Boolean) {
        suppressKeepAlive = true
        swKeepAlive.isChecked = on
        suppressKeepAlive = false
    }

    private fun showTab(tab: Tab) {
        paneTerminal.visibility = if (tab == Tab.TERMINAL) View.VISIBLE else View.GONE
        paneFiles.visibility = if (tab == Tab.FILES) View.VISIBLE else View.GONE
        paneSettings.visibility = if (tab == Tab.SETTINGS) View.VISIBLE else View.GONE
        tabTerminal.background = rounded(if (tab == Tab.TERMINAL) TAB_ACTIVE else BUTTON_BG, 8)
        tabFiles.background = rounded(if (tab == Tab.FILES) TAB_ACTIVE else BUTTON_BG, 8)
        tabSettings.background = rounded(if (tab == Tab.SETTINGS) TAB_ACTIVE else BUTTON_BG, 8)
    }

    // ---------- console ----------

    private fun appendLine(line: LogLine) {
        val text = LogBus.format(line) + "\n"
        val span = SpannableString(text)
        span.setSpan(ForegroundColorSpan(line.role.argb), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        console.append(span)
        val editable = console.editableText
        if (editable != null && editable.length > 60000) {
            editable.delete(0, editable.length - 40000)
        }
        consoleScroll.post { consoleScroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ---------- settings ----------

    private fun populateModels() {
        val names = LinkedHashSet<String>()
        names.addAll(GeminiClient.FALLBACK_MODELS)
        names.addAll(vault.knownModels)
        names.add(gemini.currentModel())
        val list = names.toList()
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, list)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spModel.adapter = adapter
        val index = list.indexOf(gemini.currentModel())
        if (index >= 0) spModel.setSelection(index)
    }

    private fun loadSettingsIntoFields() {
        etGeminiKey.setText(vault.geminiKey)
        populateModels()
        etGithubPat.setText(vault.githubPat)
        etSkillRepo.setText(vault.skillRepo)
        etSkillFolder.setText(vault.skillFolder)
        etHost.setText(vault.sshHost)
        etPort.setText(vault.sshPort.toString())
        etUser.setText(vault.sshUser)
        rbKey.isChecked = vault.sshAuth == "key"
        rbPassword.isChecked = vault.sshAuth != "key"
        etPassword.setText(vault.sshPassword)
        etPrivateKey.setText(vault.sshKey)
        etPassphrase.setText(vault.sshPassphrase)
        etTmux.setText(vault.tmuxSession)
        etHeartbeat.setText(vault.heartbeatSec.toString())
        etMaxSteps.setText(vault.maxSteps.toString())
        swConfirm.isChecked = vault.confirmSteps
        swUseSkills.isChecked = vault.useSkills
        etScratch.setText(vault.scratchpad)
        renderKeepAlive(vault.keepAlive)
        snippets = vault.loadSnippets().toMutableList()
    }

    private fun saveSettings() {
        vault.geminiKey = etGeminiKey.text.toString()
        val selected = spModel.selectedItem as? String
        if (!selected.isNullOrBlank()) vault.geminiModel = selected
        applySkillFields()
        vault.sshHost = etHost.text.toString()
        vault.sshPort = etPort.text.toString().trim().toIntOrNull() ?: 22
        vault.sshUser = etUser.text.toString()
        vault.sshAuth = if (rbKey.isChecked) "key" else "password"
        vault.sshPassword = etPassword.text.toString()
        vault.sshKey = etPrivateKey.text.toString()
        vault.sshPassphrase = etPassphrase.text.toString()
        vault.tmuxSession = etTmux.text.toString()
        vault.heartbeatSec = etHeartbeat.text.toString().trim().toIntOrNull() ?: 25
        vault.useSkills = swUseSkills.isChecked
        vault.confirmSteps = swConfirm.isChecked
    }

    private fun applySkillFields() {
        vault.githubPat = etGithubPat.text.toString()
        vault.skillRepo = etSkillRepo.text.toString()
        vault.skillFolder = etSkillFolder.text.toString()
    }

    private fun setStatus(view: TextView, ok: Boolean, message: String) {
        view.text = message
        view.setTextColor(if (ok) OK_COLOR else ERROR_COLOR)
    }

    private fun wireSettings() {
        btnSaveSettings.setOnClickListener {
            saveSettings()
            LogBus.ok("Settings saved (encrypted).")
        }
        btnForgetHostKey.setOnClickListener {
            vault.clearFingerprints()
            LogBus.system("Pinned host keys cleared. The next connection trusts the host key it sees.")
        }
        btnGeminiValidate.setOnClickListener {
            val key = etGeminiKey.text.toString().trim()
            val model = (spModel.selectedItem as? String) ?: gemini.currentModel()
            tvGeminiStatus.text = "Validating…"
            tvGeminiStatus.setTextColor(SLATE)
            lifecycleScope.launch {
                val result = vault.validateGeminiKey(key, model)
                setStatus(tvGeminiStatus, result.valid, result.message)
                if (result.valid) {
                    vault.geminiKey = key
                    if (result.models.isNotEmpty()) {
                        vault.knownModels = result.models
                        populateModels()
                    }
                    LogBus.ok("Gemini: " + result.message)
                } else {
                    LogBus.error("Gemini: " + result.message)
                }
            }
        }
        btnModelsRefresh.setOnClickListener {
            vault.geminiKey = etGeminiKey.text.toString()
            tvGeminiStatus.text = "Refreshing models…"
            tvGeminiStatus.setTextColor(SLATE)
            lifecycleScope.launch {
                val result = gemini.refreshModels()
                setStatus(tvGeminiStatus, result.valid, result.message)
                if (result.valid) populateModels()
            }
        }
        btnGithubValidate.setOnClickListener {
            val pat = etGithubPat.text.toString().trim()
            tvGithubStatus.text = "Validating…"
            tvGithubStatus.setTextColor(SLATE)
            lifecycleScope.launch {
                val result = vault.validateGitHubToken(pat)
                setStatus(tvGithubStatus, result.valid, result.message)
                if (result.valid) {
                    vault.githubPat = pat
                    LogBus.ok("GitHub: " + result.message)
                } else {
                    LogBus.error("GitHub: " + result.message)
                }
            }
        }
    }

    // ---------- top bar ----------

    private fun wireTopBar() {
        tabTerminal.setOnClickListener { showTab(Tab.TERMINAL) }
        tabFiles.setOnClickListener { showTab(Tab.FILES) }
        tabSettings.setOnClickListener { showTab(Tab.SETTINGS) }

        btnConnect.setOnClickListener {
            val current = service?.state?.value ?: ConnState.DISCONNECTED
            if (current == ConnState.DISCONNECTED) {
                saveSettings()
                val intent = Intent(this, SshDeckService::class.java).setAction(SshDeckService.ACTION_CONNECT)
                ContextCompat.startForegroundService(this, intent)
                LogBus.system("Connecting to " + vault.sshUser + "@" + vault.sshHost + ":" + vault.sshPort + "…")
            } else {
                val s = service
                if (s != null) s.userDisconnect() else LogBus.system("Service is not ready yet, try again.")
            }
        }

        swKeepAlive.setOnCheckedChangeListener { _, checked ->
            if (suppressKeepAlive) return@setOnCheckedChangeListener
            vault.keepAlive = checked
            val s = service
            if (s != null) {
                s.setKeepAlive(checked)
            } else {
                LogBus.system("Keep-Alive " + (if (checked) "ON" else "OFF") + " (applies on the next connection).")
            }
        }
    }

    private fun connectedService(): SshDeckService? {
        val s = service
        if (s == null || s.state.value != ConnState.CONNECTED) {
            LogBus.error("Not connected. Tap Connect first.")
            return null
        }
        return s
    }

    // ---------- terminal ----------

    private fun wireTerminal() {
        consoleScroll.setOnTouchListener { view, _ ->
            view.parent.requestDisallowInterceptTouchEvent(true) // the console scrolls inside the page
            false
        }
        btnRun.setOnClickListener {
            val command = etCommand.text.toString().trim()
            if (command.isEmpty()) return@setOnClickListener
            etCommand.setText("")
            runOnHost(command, cbTmux.isChecked, null)
        }
        etCommand.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                btnRun.performClick()
                true
            } else {
                false
            }
        }
        btnTmuxCapture.setOnClickListener {
            val s = connectedService() ?: return@setOnClickListener
            lifecycleScope.launch {
                try {
                    val result = s.tmuxCapture(80)
                    LogBus.system(if (result.output.isBlank()) "(tmux pane is empty)" else result.output)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogBus.error("tmux capture failed: " + e.message)
                }
            }
        }
        btnCopyConsole.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("SSH Deck console", console.text))
            LogBus.system("Console copied to the clipboard.")
        }
        btnClearConsole.setOnClickListener {
            LogBus.clear()
            console.text = ""
        }
    }

    private fun runOnHost(command: String, useTmux: Boolean, echo: String?) {
        LogBus.user(echo ?: "$ $command")
        val s = connectedService() ?: return
        lifecycleScope.launch {
            try {
                val result = if (useTmux) {
                    s.tmuxRun(command)
                } else {
                    s.exec(command, 120) { line -> LogBus.system(line) }
                }
                if (useTmux && result.output.isNotBlank()) LogBus.system(result.output)
                if (result.timedOut) {
                    LogBus.error("Timed out.")
                } else if (result.exitCode == 0) {
                    LogBus.ok("exit 0")
                } else {
                    LogBus.error("exit " + (result.exitCode ?: "?"))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogBus.error("Command failed: " + e.message)
            }
        }
    }

    private fun runScript(script: String, label: String) {
        if (script.isBlank()) {
            LogBus.error("Nothing to run.")
            return
        }
        val encoded = Base64.encodeToString(script.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        if (encoded.length > 28000) {
            LogBus.error("The script is too long to send in one command (about 20 KB max). Save it from the Files tab and run it there.")
            return
        }
        runOnHost("printf %s '" + encoded + "' | base64 -d | bash", false, "▶ $label")
    }

    // ---------- AI command ----------

    private fun wireAi() {
        btnAiGenerate.setOnClickListener {
            val request = etAiPrompt.text.toString().trim()
            if (request.isEmpty()) {
                LogBus.error("Describe what the command should do first.")
                return@setOnClickListener
            }
            btnAiGenerate.isEnabled = false
            LogBus.user("AI: $request")
            lifecycleScope.launch {
                try {
                    val context = if (swUseSkills.isChecked) skills.consult(request) else ""
                    val command = gemini.commandFromText(request, context)
                    etAiResult.setText(command)
                    LogBus.agent("Generated command:\n$command")
                    if (swAutoExec.isChecked) runOnHost(command, false, null)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogBus.error("AI Command failed: " + e.message)
                } finally {
                    btnAiGenerate.isEnabled = true
                }
            }
        }
        btnAiRun.setOnClickListener {
            val command = etAiResult.text.toString().trim()
            if (command.isEmpty()) {
                LogBus.error("Nothing generated yet.")
                return@setOnClickListener
            }
            runOnHost(command, false, null)
        }
        swAutoExec.setOnCheckedChangeListener { button, checked ->
            if (checked) {
                AlertDialog.Builder(this)
                    .setTitle("Enable Auto-exec?")
                    .setMessage("Commands generated by the AI will run on the host immediately, without review.")
                    .setPositiveButton("Enable", null)
                    .setNegativeButton("Cancel") { _, _ -> button.isChecked = false }
                    .setOnCancelListener { button.isChecked = false }
                    .show()
            }
        }
    }

    // ---------- agent loop ----------

    private fun setAgentRunning(running: Boolean) {
        btnAgentStart.isEnabled = !running
        btnAgentStop.isEnabled = running
    }

    private suspend fun confirmCommand(command: String): Boolean = suspendCancellableCoroutine { cont ->
        val dialog = AlertDialog.Builder(this)
            .setTitle("Run this command on the host?")
            .setMessage(command)
            .setPositiveButton("Run") { _, _ -> if (cont.isActive) cont.resume(true) }
            .setNegativeButton("Skip") { _, _ -> if (cont.isActive) cont.resume(false) }
            .setOnCancelListener { if (cont.isActive) cont.resume(false) }
            .create()
        cont.invokeOnCancellation { runOnUiThread { dialog.dismiss() } }
        dialog.show()
    }

    private fun wireAgent() {
        btnAgentStart.setOnClickListener {
            if (agentJob?.isActive == true) {
                LogBus.system("An agent run is already in progress.")
                return@setOnClickListener
            }
            val goal = etAgentGoal.text.toString().trim()
            if (goal.isEmpty()) {
                LogBus.error("Write a goal for the agent first.")
                return@setOnClickListener
            }
            val s = connectedService() ?: return@setOnClickListener
            val steps = (etMaxSteps.text.toString().trim().toIntOrNull() ?: vault.maxSteps).coerceIn(1, 20)
            vault.maxSteps = steps
            vault.confirmSteps = swConfirm.isChecked
            val handle = AgentHandle()
            agentHandle = handle
            setAgentRunning(true)
            LogBus.user("Agent goal: $goal")
            agentJob = lifecycleScope.launch {
                try {
                    val context = if (swUseSkills.isChecked) skills.consult(goal) else ""
                    gemini.runAgent(
                        goal,
                        steps,
                        context,
                        handle,
                        approve = { command -> if (swConfirm.isChecked) confirmCommand(command) else true },
                        execute = { command -> s.exec(command, 120) { line -> LogBus.system(line) } }
                    )
                } catch (e: CancellationException) {
                    LogBus.system("Agent cancelled.")
                    throw e
                } catch (e: Exception) {
                    LogBus.error("Agent error: " + e.message)
                } finally {
                    setAgentRunning(false)
                }
            }
        }
        btnAgentStop.setOnClickListener {
            agentHandle?.stop()
            agentJob?.cancel()
            LogBus.system("Stop requested.")
        }
    }

    // ---------- scratchpad & script library ----------

    private fun showScratch(show: Boolean) {
        scratchPanel.visibility = if (show) View.VISIBLE else View.GONE
        btnToggleScratch.text = if (show) "Hide" else "Show"
    }

    private fun row(): LinearLayout {
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.HORIZONTAL
        layout.gravity = Gravity.CENTER_VERTICAL
        val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        params.topMargin = dp(4)
        layout.layoutParams = params
        return layout
    }

    private fun nameView(label: String, onClick: () -> Unit): TextView {
        val view = TextView(this)
        view.text = label
        view.setTextColor(ACCENT)
        view.textSize = 13f
        view.typeface = Typeface.MONOSPACE
        view.setPadding(dp(4), dp(8), dp(4), dp(8))
        view.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        view.setOnClickListener { onClick() }
        return view
    }

    private fun smallButton(label: String, onClick: () -> Unit): Button {
        val button = Button(this)
        button.text = label
        styleButton(button)
        val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        params.marginStart = dp(4)
        button.layoutParams = params
        button.setOnClickListener { onClick() }
        return button
    }

    private fun renderSnippets() {
        snipList.removeAllViews()
        for (snippet in snippets) {
            val line = row()
            line.addView(nameView(snippet.name) {
                etScratch.setText(snippet.content)
                etSnipName.setText(snippet.name)
                showScratch(true)
                LogBus.system("Loaded \"" + snippet.name + "\" into the scratchpad.")
            })
            line.addView(smallButton("Run") { runScript(snippet.content, snippet.name) })
            line.addView(smallButton("Del") {
                snippets.remove(snippet)
                vault.saveSnippets(snippets)
                renderSnippets()
            })
            snipList.addView(line)
        }
    }

    private fun saveCurrentAsSnippet() {
        val body = etScratch.text.toString()
        if (body.isBlank()) {
            LogBus.error("The scratchpad is empty.")
            return
        }
        val typed = etSnipName.text.toString().trim()
        val name = if (typed.isEmpty()) "snippet-" + (snippets.size + 1) else typed
        val index = snippets.indexOfFirst { it.name == name }
        if (index >= 0) snippets[index] = Snippet(name, body) else snippets.add(Snippet(name, body))
        vault.saveSnippets(snippets)
        renderSnippets()
        LogBus.ok("Saved \"$name\" to the script library.")
    }

    private fun wireScratchAndLibrary() {
        etScratch.doAfterTextChanged { text ->
            val snapshot = text?.toString().orEmpty()
            scratchSaveJob?.cancel()
            scratchSaveJob = lifecycleScope.launch {
                delay(600)
                vault.scratchpad = snapshot
            }
        }
        btnToggleScratch.setOnClickListener { showScratch(scratchPanel.visibility != View.VISIBLE) }
        btnScratchRun.setOnClickListener { runScript(etScratch.text.toString(), "scratchpad") }
        btnScratchClear.setOnClickListener { etScratch.setText("") }
        btnScratchToLib.setOnClickListener { saveCurrentAsSnippet() }
        btnSnipSave.setOnClickListener { saveCurrentAsSnippet() }
        btnPasteRun.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            if (text.isBlank()) {
                LogBus.error("The clipboard is empty.")
                return@setOnClickListener
            }
            AlertDialog.Builder(this)
                .setTitle("Run the clipboard on the host?")
                .setMessage(text.take(600) + if (text.length > 600) "\n…" else "")
                .setPositiveButton("Paste & Run") { _, _ ->
                    etScratch.setText(text)
                    showScratch(true)
                    runScript(text, "clipboard")
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    // ---------- GitHub skills ----------

    private fun promptText(title: String, hint: String, initial: String, onOk: (String) -> Unit) {
        val input = EditText(this)
        input.hint = hint
        input.setText(initial)
        input.setSingleLine(true)
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("OK") { _, _ ->
                val value = input.text.toString().trim()
                if (value.isNotEmpty()) onOk(value)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renderSkills(list: List<Skill>) {
        skillList.removeAllViews()
        for (skill in list) {
            val line = row()
            line.addView(nameView(skill.name) { openSkill(skill) })
            skillList.addView(line)
        }
    }

    private fun openSkill(skill: Skill) {
        lifecycleScope.launch {
            try {
                val body = skills.read(skill)
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(skill.name)
                    .setMessage(body.take(4000))
                    .setPositiveButton("Load into scratchpad") { _, _ ->
                        etScratch.setText(body)
                        showScratch(true)
                    }
                    .setNegativeButton("Close", null)
                    .show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogBus.error("Could not open skill: " + e.message)
            }
        }
    }

    private fun wireSkills() {
        swUseSkills.setOnCheckedChangeListener { _, checked -> vault.useSkills = checked }
        btnSkillsRefresh.setOnClickListener {
            applySkillFields()
            LogBus.system("Loading skills…")
            lifecycleScope.launch {
                try {
                    val list = skills.list(true)
                    skillCache = list
                    renderSkills(list)
                    LogBus.ok(list.size.toString() + " skill(s) in " + vault.skillRepo + "/" + vault.skillFolder)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogBus.error("Skills: " + e.message)
                }
            }
        }
        btnSkillSave.setOnClickListener {
            val body = etScratch.text.toString()
            if (body.isBlank()) {
                LogBus.error("The scratchpad is empty: write the skill there first.")
                return@setOnClickListener
            }
            applySkillFields()
            val suggestion = etSnipName.text.toString().trim().ifEmpty { "new-skill" }
            promptText("Save scratchpad as a skill", "file name (e.g. restart-service.md)", suggestion) { name ->
                lifecycleScope.launch {
                    try {
                        val created = skills.create(name, body)
                        LogBus.ok("Saved skill " + created.name + " to GitHub.")
                        skillCache = skills.list(true)
                        renderSkills(skillCache)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        LogBus.error("Could not save the skill: " + e.message)
                    }
                }
            }
        }
    }

    // ---------- files ----------

    private fun renderFiles(listing: DirListing) {
        fileList.removeAllViews()
        for (entry in listing.entries) {
            val line = row()
            val label = if (entry.isDir) "▸ " + entry.name + "/" else "  " + entry.name
            val view = nameView(label) {
                if (entry.isDir) loadDir(entry.path) else openFile(entry.path)
            }
            view.setOnLongClickListener {
                confirmDelete(entry.path, entry.isDir)
                true
            }
            line.addView(view)
            fileList.addView(line)
        }
        if (listing.entries.isEmpty()) {
            val empty = TextView(this)
            empty.text = "(empty folder)"
            empty.setTextColor(HINT)
            empty.setPadding(dp(4), dp(8), dp(4), dp(8))
            fileList.addView(empty)
        }
    }

    private fun loadDir(path: String) {
        val s = connectedService() ?: return
        lifecycleScope.launch {
            try {
                val listing = s.listDir(path)
                currentDir = listing.path
                etPath.setText(listing.path)
                tvDir.text = listing.path + "  (long-press an entry to delete it)"
                renderFiles(listing)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogBus.error("List failed: " + e.message)
            }
        }
    }

    private fun openFile(path: String) {
        val s = connectedService() ?: return
        lifecycleScope.launch {
            try {
                val text = s.readFile(path)
                openFilePath = path
                tvOpenFile.text = path
                etFileContent.setText(text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LogBus.error("Open failed: " + e.message)
            }
        }
    }

    private fun closeFile() {
        openFilePath = null
        tvOpenFile.text = "No file open"
        etFileContent.setText("")
    }

    private fun confirmDelete(path: String, isDir: Boolean) {
        AlertDialog.Builder(this)
            .setTitle(if (isDir) "Delete this empty folder?" else "Delete this file?")
            .setMessage(path)
            .setPositiveButton("Delete") { _, _ ->
                val s = connectedService()
                if (s != null) {
                    lifecycleScope.launch {
                        try {
                            s.deletePath(path, isDir)
                            LogBus.ok("Deleted $path")
                            if (openFilePath == path) closeFile()
                            loadDir(currentDir)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            LogBus.error("Delete failed: " + e.message)
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun joinPath(dir: String, name: String): String {
        val base = if (dir.isEmpty()) "." else dir
        return if (base.endsWith("/")) base + name else "$base/$name"
    }

    private fun wireFiles() {
        btnPathGo.setOnClickListener { loadDir(etPath.text.toString().trim().ifEmpty { "." }) }
        btnRefreshDir.setOnClickListener { loadDir(if (currentDir.isEmpty()) "." else currentDir) }
        btnUp.setOnClickListener {
            if (currentDir.isEmpty() || currentDir == "/") return@setOnClickListener
            val parent = currentDir.trimEnd('/').substringBeforeLast('/', "")
            loadDir(if (parent.isEmpty()) "/" else parent)
        }
        btnNewFile.setOnClickListener {
            if (connectedService() == null) return@setOnClickListener
            promptText("New file", "file name", "") { name ->
                val s = connectedService()
                if (s != null) {
                    lifecycleScope.launch {
                        try {
                            val path = joinPath(currentDir, name)
                            s.writeFile(path, "")
                            LogBus.ok("Created $path")
                            loadDir(currentDir)
                            openFile(path)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            LogBus.error("Create failed: " + e.message)
                        }
                    }
                }
            }
        }
        btnNewDir.setOnClickListener {
            if (connectedService() == null) return@setOnClickListener
            promptText("New folder", "folder name", "") { name ->
                val s = connectedService()
                if (s != null) {
                    lifecycleScope.launch {
                        try {
                            s.makeDir(joinPath(currentDir, name))
                            LogBus.ok("Created folder $name")
                            loadDir(currentDir)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            LogBus.error("mkdir failed: " + e.message)
                        }
                    }
                }
            }
        }
        btnFileSave.setOnClickListener {
            val path = openFilePath
            if (path == null) {
                LogBus.error("Open a file first.")
                return@setOnClickListener
            }
            val s = connectedService() ?: return@setOnClickListener
            val text = etFileContent.text.toString()
            lifecycleScope.launch {
                try {
                    s.writeFile(path, text)
                    LogBus.ok("Saved $path")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LogBus.error("Save failed: " + e.message)
                }
            }
        }
        btnFileDelete.setOnClickListener {
            val path = openFilePath
            if (path == null) {
                LogBus.error("Open a file first.")
                return@setOnClickListener
            }
            confirmDelete(path, false)
        }
        btnFileClose.setOnClickListener { closeFile() }
    }

    companion object {
        private val BG = Color.parseColor("#070A0E")
        private val FIELD = Color.parseColor("#101826")
        private val BUTTON_BG = Color.parseColor("#172033")
        private val TAB_ACTIVE = Color.parseColor("#1E3A5F")
        private val CHIP_BG = Color.parseColor("#111827")
        private val TEXT = Color.parseColor("#D6DEEB")
        private val HINT = Color.parseColor("#5B6B82")
        private val ACCENT = Color.parseColor("#38BDF8")
        private val SLATE = Color.parseColor("#94A3B8")
        private val OK_COLOR = Color.parseColor("#34D399")
        private val WARN_COLOR = Color.parseColor("#FBBF24")
        private val ERROR_COLOR = Color.parseColor("#F87171")
    }
}

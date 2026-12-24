package com.vibed.sshdeck

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class MainActivity : AppCompatActivity() {

    private lateinit var vault: CredentialVault
    private lateinit var gemini: GeminiClient
    private lateinit var skillSync: GitHubSkillSync

    private var service: SshDeckService? = null
    private var bound = false
    private var agentJob: Job? = null
    private var agentHandle: AgentHandle? = null

    private lateinit var statusView: TextView
    private lateinit var consoleView: TextView
    private lateinit var consoleScroll: ScrollView
    private lateinit var inputBox: EditText
    private lateinit var modeLabel: TextView

    private var mode = Mode.AI_CMD
    private var stepsButton: Button? = null
    private var sessionAskpassSecret: String? = null

    private enum class Mode(val label: String) {
        AI_CMD("AI Cmd"),
        AGENT("Agent")
    }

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

    private fun buildUi() {
        val bg = 0xFF090C0F.toInt()
        val surface = 0xFF11161C.toInt()
        val fg = 0xFFE2E8F0.toInt()
        val muted = 0xFF94A3B8.toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(20, 20, 20, 20)
        }

        // Top bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusView = TextView(this).apply {
            text = "DISCONNECTED"
            setTextColor(muted)
            textSize = 13f
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val connectBtn = Button(this).apply {
            text = "Connect"
            setOnClickListener { toggleConnect() }
        }
        val filesBtn = Button(this).apply {
            text = "Files"
            setOnClickListener { showFileBrowserDialog() }
        }
        val settingsBtn = Button(this).apply {
            text = "Settings"
            setOnClickListener { showSettingsDialog() }
        }
        topBar.addView(statusView)
        topBar.addView(connectBtn)
        topBar.addView(filesBtn)
        topBar.addView(settingsBtn)
        root.addView(topBar)

        // Mode bar
        val modeScroll = HorizontalScrollView(this).apply {
            setPadding(0, 12, 0, 12)
        }
        val modeBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        Mode.entries.forEach { m ->
            val b = Button(this).apply {
                text = m.label
                setOnClickListener {
                    mode = m
                    modeLabel.text = "Mode: ${m.label}"
                }
            }
            modeBar.addView(b)
        }
        stepsButton = Button(this).apply {
            text = "Steps: ${vault.maxSteps}"
            setOnClickListener { showMaxStepsDialog() }
        }
        val stopBtn = Button(this).apply {
            text = "Stop"
            setOnClickListener {
                agentHandle?.stop()
                agentJob?.cancel()
            }
        }
        modeBar.addView(stepsButton)
        modeBar.addView(stopBtn)
        modeScroll.addView(modeBar)
        root.addView(modeScroll)

        modeLabel = TextView(this).apply {
            text = "Mode: ${mode.label}"
            setTextColor(muted)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setPadding(0, 0, 0, 8)
        }
        root.addView(modeLabel)

        // Console output
        consoleView = TextView(this).apply {
            setBackgroundColor(surface)
            setTextColor(fg)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setPadding(14, 14, 14, 14)
            setTextIsSelectable(true)
        }
        consoleScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            addView(consoleView)
        }
        root.addView(consoleScroll)

        // Input row
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 12, 0, 0)
        }
        inputBox = EditText(this).apply {
            hint = "SSH command or natural-language request…"
            setHintTextColor(muted)
            setTextColor(fg)
            setBackgroundColor(surface)
            setPadding(14, 12, 14, 12)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 3
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val sendBtn = Button(this).apply {
            text = "Run"
            setOnClickListener { submitInput() }
        }
        inputRow.addView(inputBox)
        inputRow.addView(sendBtn)
        root.addView(inputRow)

        setContentView(root)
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
        statusView.text = "${st.name} · ${vault.sshUser}@${vault.sshHost}:${vault.sshPort}"
        statusView.setTextColor(
            when (st) {
                ConnectionState.CONNECTED -> 0xFF34D399.toInt()
                ConnectionState.CONNECTING -> 0xFFFBBF24.toInt()
                ConnectionState.DISCONNECTED -> 0xFF94A3B8.toInt()
            }
        )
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
        for (line in snap) {
            appendColoredLine(sb, line)
        }
        consoleView.text = sb
        scrollConsoleToBottom()
    }

    private fun appendLogLine(line: LogLine) {
        val sb = android.text.SpannableStringBuilder(consoleView.text ?: "")
        appendColoredLine(sb, line)
        consoleView.text = sb
        scrollConsoleToBottom()
    }

    private fun scrollConsoleToBottom() {
        consoleScroll.post {
            consoleScroll.fullScroll(ScrollView.FOCUS_DOWN)
        }
    }

    private fun submitInput() {
        val text = inputBox.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        inputBox.text?.clear()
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
                        val sftpCtx = withContext(Dispatchers.IO) {
                            buildSftpContext(svc, text)
                        }
                                gemini.commandFromText(text, skillCtx)
                            }
                            LogBus.agent("Command: $cmd")
                            if (vault.confirmSteps) {
                                if (!confirmCommand(cmd)) {
                                    LogBus.system("Cancelled.")
                                    return@launch
                                }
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
                        val skillCtx = if (vault.useSkills) skillSync.consult(text) else ""
                        val summary = gemini.runAgent(
                            goal = text,
                            maxSteps = vault.maxSteps,
                            skillContext = skillCtx,
                            sftpContext = sftpCtx,
                            handle = handle,
                            approve = { cmd ->
                                if (vault.confirmSteps) confirmCommand(cmd) else true
                            },
                            execute = { cmd ->
                                execCommandWithAskpass(svc, cmd)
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
        // Explicit raw prefix: "!ls -la"
        if (trimmed.startsWith("!")) {
            return trimmed.removePrefix("!").trim().ifEmpty { null }
        }
        // Shell operators indicate a direct command
        if (listOf("|", "&&", "||", ">>", ">", "$(", ";").any { trimmed.contains(it) }) {
            return trimmed
        }
        val firstToken = trimmed.split(" ", "\t").first().lowercase()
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

    private suspend fun buildSftpContext(svc: SshDeckService, goal: String): String {
        return try {
            val roots = listOf("/home/${vault.sshUser}", "/var/log")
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

    private fun showFileBrowserDialog(startPath: String = "/home/${vault.sshUser}") {
        val svc = service
        if (svc == null || svc.state.value != ConnectionState.CONNECTED) {
            LogBus.error("Connect to SSH first to browse files.")
            return
        }
        val pathInput = EditText(this).apply { setText(startPath) }
        AlertDialog.Builder(this)
            .setTitle("SFTP File Browser")
            .setView(pathInput)
            .setPositiveButton("List") { _, _ ->
                val dir = pathInput.text.toString().trim().ifEmpty { "/" }
                lifecycleScope.launch {
                    try {
                        val entries = svc.listDir(dir)
                            .filter { it.name != "." && it.name != ".." }
                            .sortedWith(compareBy<RemoteEntry> { !it.isDirectory }.thenBy { it.name })
                        val labels = entries.map { e ->
                            if (e.isDirectory) "[DIR] ${e.name}/" else "${e.name} (${e.size}B)"
                        }.toTypedArray()
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle(dir)
                            .setItems(labels) { _, which ->
                                val chosen = entries[which]
                                val full = dir.trimEnd('/') + "/" + chosen.name
                                if (chosen.isDirectory) {
                                    showFileBrowserDialog(full)
                                } else {
                                    openRemoteFileEditor(full)
                                }
                            }
                            .setNegativeButton("Close", null)
                            .show()
                    } catch (e: Exception) {
                        LogBus.error("SFTP list failed: ${e.message}")
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openRemoteFileEditor(remotePath: String) {
        val svc = service ?: return
        lifecycleScope.launch {
            try {
                val content = svc.readFile(remotePath)
                val editor = EditText(this@MainActivity).apply {
                    setText(content)
                    typeface = Typeface.MONOSPACE
                    minLines = 10
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(remotePath)
                    .setView(editor)
                    .setPositiveButton("Save (+x)") { _, _ ->
                        lifecycleScope.launch {
                            val ok = svc.writeFile(remotePath, editor.text.toString(), executable = true)
                            if (ok) LogBus.ok("Saved $remotePath") else LogBus.error("Failed to save $remotePath")
                        }
                    }
                    .setNegativeButton("Close", null)
                    .show()
            } catch (e: Exception) {
                LogBus.error("SFTP read failed: ${e.message}")
            }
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
        if (res.exitCode == 0) return false
        val low = res.output.lowercase()
        return low.contains("sudo: a password is required") ||
            low.contains("sudo: no tty present") ||
            low.contains("password:") ||
            low.contains("passphrase") ||
            low.contains("askpass")
    }

    private suspend fun promptAskpass(promptText: String): String? = suspendCancellableCoroutine { cont ->
        val input = EditText(this).apply {
            hint = "Enter sudo / askpass secret"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("SSH_ASKPASS Prompt")
            .setMessage(promptText)
            .setView(input)
            .setPositiveButton("Send") { _, _ ->
                if (cont.isActive) cont.resume(input.text.toString())
            }
            .setNegativeButton("Cancel") { _, _ ->
                if (cont.isActive) cont.resume(null)
            }
            .setOnCancelListener {
                if (cont.isActive) cont.resume(null)
            }
            .create()
        cont.invokeOnCancellation { dialog.dismiss() }
        dialog.show()
    }

    private suspend fun execCommandWithAskpass(svc: SshDeckService, command: String): ExecResult {
        var res = svc.exec(command)
        if (!vault.askpassEnabled || !needsAskpass(res)) return res

        var secret = sessionAskpassSecret
        if (secret.isNullOrEmpty()) {
            secret = promptAskpass("Command requested authentication:\n$command")
            if (secret.isNullOrEmpty()) return res
            sessionAskpassSecret = secret
        }

        res = svc.execWithAskpass(command, secret)
        if (needsAskpass(res)) {
            sessionAskpassSecret = null
            val retrySecret = promptAskpass("Previous secret was rejected. Retry for:\n$command")
            if (!retrySecret.isNullOrEmpty()) {
                sessionAskpassSecret = retrySecret
                res = svc.execWithAskpass(command, retrySecret)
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

    private fun showSettingsDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 12)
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
        val askpassCb = CheckBox(this).apply {
            text = "SSH_ASKPASS prompt for sudo/auth"
            isChecked = vault.askpassEnabled
        }
        val confirmCb = CheckBox(this).apply {
            text = "Confirm agent steps"
            isChecked = vault.confirmSteps
        }
        val keepAliveCb = CheckBox(this).apply {
            text = "Keep-Alive wake lock"
            isChecked = vault.keepAlive
        }
        val maxStepsEt = EditText(this).apply {
            hint = "Agent Max Steps (1-200)"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(vault.maxSteps.toString())
        }
        listOf(hostEt, userEt, passEt, geminiEt, repoEt, patEt, maxStepsEt, askpassCb, confirmCb, keepAliveCb).forEach { box.addView(it) }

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
                vault.askpassEnabled = askpassCb.isChecked
                vault.confirmSteps = confirmCb.isChecked
                vault.keepAlive = keepAliveCb.isChecked
                renderConnectionState(service?.state?.value ?: ConnectionState.DISCONNECTED)
                LogBus.system("Settings saved.")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}

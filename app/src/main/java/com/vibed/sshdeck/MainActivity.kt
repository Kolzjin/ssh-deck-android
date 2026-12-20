package com.vibed.sshdeck

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.text.method.ScrollingMovementMethod
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var vault: CredentialVault
    private lateinit var gemini: GeminiClient
    private lateinit var skills: GitHubSkillSync
    private var sshService: SshDeckService? = null
    private var bound = false
    private lateinit var content: FrameLayout
    private lateinit var statusChip: TextView
    private lateinit var keepChip: TextView
    private lateinit var console: TextView
    private var agentJob: Job? = null
    private val scripts = linkedMapOf<String, String>()
    private val scratchKey = "scratchpad"
    private val prefs by lazy { getSharedPreferences("ssh_deck_ui", Context.MODE_PRIVATE) }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            sshService = (binder as SshDeckService.LocalBinder).service()
            bound = true
            refreshStatus()
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            sshService = null
            bound = false
            refreshStatus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        vault = CredentialVault(this)
        gemini = GeminiClient(vault)
        skills = GitHubSkillSync(vault)
        setContentView(R.layout.activity_main)
        content = findViewById(R.id.content)
        statusChip = findViewById(R.id.status_chip)
        keepChip = findViewById(R.id.keepalive_chip)
        val tabs = findViewById<LinearLayout>(R.id.tabs)
        listOf("TERMINAL", "FILES", "SETTINGS").forEach { label ->
            val b = button(label) { when (label) {
                "TERMINAL" -> showTerminal()
                "FILES" -> showFiles()
                else -> showSettings()
            } }
            tabs.addView(b, LinearLayout.LayoutParams(0, dp(42), 1f))
        }
        requestNotificationPermission()
        showTerminal()
        lifecycleScope.launch {
            LogBus.events.collect { entry ->
                if (::console.isInitialized) {
                    console.append(entry.styled())
                    val layout = console.layout
                    if (layout != null) console.scrollTo(0, layout.getLineTop(console.lineCount) - console.height)
                }
                refreshStatus()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, SshDeckService::class.java)
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        if (bound) unbindService(connection)
        bound = false
        super.onStop()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 77)
        }
    }

    private fun refreshStatus() {
        val connected = sshService?.isConnected() == true
        statusChip.text = if (connected) "● SSH CONNECTED" else "● DISCONNECTED"
        statusChip.setTextColor(if (connected) Color.rgb(52, 211, 153) else Color.rgb(248, 113, 113))
        keepChip.text = "KEEP-ALIVE: ${if (vault.keepAliveEnabled) "ON" else "OFF"}"
    }

    private fun showTerminal() {
        if (scripts.isEmpty()) {
            prefs.all.filterKeys { it.startsWith("snippet_") }.forEach { (key, value) ->
                if (value is String) scripts[key.removePrefix("snippet_")] = value
            }
        }
        val root = column()
        val actions = row()
        actions.addView(button("CONNECT") {
            startServiceAction(SshDeckService.ACTION_CONNECT)
            LogBus.post(LogRole.USER, "Connect requested")
        })
        actions.addView(button("DISCONNECT") { startServiceAction(SshDeckService.ACTION_DISCONNECT) })
        actions.addView(button(if (vault.keepAliveEnabled) "KEEP-ALIVE ON" else "KEEP-ALIVE OFF") {
            vault.keepAliveEnabled = !vault.keepAliveEnabled
            startServiceAction(if (vault.keepAliveEnabled) SshDeckService.ACTION_KEEPALIVE_ON else SshDeckService.ACTION_KEEPALIVE_OFF)
            refreshStatus()
        })
        root.addView(actions)
        console = TextView(this).apply {
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(Color.rgb(203, 213, 225))
            movementMethod = ScrollingMovementMethod()
            setBackgroundColor(Color.rgb(12, 18, 27))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            LogBus.history().forEach { append(it.styled()) }
        }
        val consoleScroll = ScrollView(this).apply { addView(console) }
        root.addView(consoleScroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val command = edit("Natural language → Bash (e.g. show disk usage)")
        root.addView(command)
        val cmdButtons = row()
        cmdButtons.addView(button("AI COMMAND") {
            lifecycleScope.launch {
                runCatching {
                    val matching = skills.matchingSkills(command.text.toString())
                    gemini.toBash(command.text.toString(), matching)
                }.onSuccess { generated ->
                    LogBus.post(LogRole.AGENT, "Generated Bash:\n$generated")
                    showConfirmCommand(generated)
                }.onFailure { LogBus.post(LogRole.ERROR, it.message ?: "AI command failed") }
            }
        })
        cmdButtons.addView(button("RUN TEXT") {
            val text = command.text.toString()
            lifecycleScope.launch { runRemote(text) }
        })
        root.addView(cmdButtons)

        val agentGoal = edit("Agent goal (bounded multi-step)")
        root.addView(agentGoal)
        val agentButtons = row()
        agentButtons.addView(button("START AGENT") {
            if (agentJob?.isActive == true) return@button
            agentJob = lifecycleScope.launch {
                val transcript = StringBuilder()
                val maxSteps = 6
                try {
                    val skillText = skills.matchingSkills(agentGoal.text.toString())
                    repeat(maxSteps) { index ->
                        val step = gemini.nextAgentStep(agentGoal.text.toString(), transcript.toString(), skillText)
                        if (step.command.equals("DONE", true)) {
                            LogBus.post(LogRole.OK, "Agent reports task complete.")
                            return@launch
                        }
                        LogBus.post(LogRole.AGENT, "Step ${index + 1}: ${step.rationale}\n$ ${step.command}")
                        val output = sshService?.execute(step.command) ?: error("SSH service unavailable")
                        transcript.append("\nCOMMAND: ${step.command}\nOUTPUT:\n${output.take(5000)}\n")
                        LogBus.post(LogRole.SYSTEM, output.take(3000).ifBlank { "(no output)" })
                    }
                    LogBus.post(LogRole.SYSTEM, "Agent reached the $maxSteps-step safety limit.")
                } catch (e: Exception) { LogBus.post(LogRole.ERROR, "Agent stopped: ${e.message}") }
            }
        })
        agentButtons.addView(button("STOP") { agentJob?.cancel(); LogBus.post(LogRole.USER, "Agent stop requested") })
        root.addView(agentButtons)

        val scratch = edit("Scratchpad / notes")
        scratch.setText(prefs.getString(scratchKey, ""))
        root.addView(scratch)
        root.addView(button("SAVE SCRATCHPAD") { prefs.edit().putString(scratchKey, scratch.text.toString()).apply(); LogBus.post(LogRole.OK, "Scratchpad saved") })

        val scriptName = edit("Snippet name")
        val scriptBody = edit("Saved Bash snippet")
        root.addView(scriptName); root.addView(scriptBody)
        val scriptActions = row()
        scriptActions.addView(button("SAVE SNIPPET") {
            if (scriptName.text.isNotBlank() && scriptBody.text.isNotBlank()) {
                scripts[scriptName.text.toString()] = scriptBody.text.toString()
                prefs.edit().putString("snippet_" + scriptName.text.toString(), scriptBody.text.toString()).apply()
                LogBus.post(LogRole.OK, "Snippet saved")
            }
        })
        scriptActions.addView(button("PASTE LAST") { command.setText(scripts.values.lastOrNull().orEmpty()) })
        scriptActions.addView(button("RUN SNIPPET") { lifecycleScope.launch { runRemote(scriptBody.text.toString()) } })
        scriptActions.addView(button("PUBLISH SKILL") {
            lifecycleScope.launch {
                runCatching {
                    skills.saveSkill(
                        scriptName.text.toString().trim().replace(Regex("[^A-Za-z0-9._-]"), "-").let {
                            if (it.endsWith(".md", true)) it else "$it.md"
                        },
                        "# ${scriptName.text.toString()}\\n\\n${scriptBody.text}",
                        "Add/update skill: ${scriptName.text}"
                    )
                }.onSuccess { LogBus.post(LogRole.OK, "Skill published to GitHub") }
                    .onFailure { LogBus.post(LogRole.ERROR, it.message ?: "Skill publish failed") }
            }
        })
        root.addView(scriptActions)
        replace(root)
    }

    private fun showConfirmCommand(command: String) {
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Run generated Bash?")
            .setMessage(command)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Run") { _, _ -> lifecycleScope.launch { runRemote(command) } }
            .create()
        dialog.show()
    }

    private fun runRemote(command: String) {
        if (command.isBlank()) return
        lifecycleScope.launch {
            try {
                LogBus.post(LogRole.USER, "$ $command")
                val output = sshService?.execute(command) ?: error("SSH service not connected")
                LogBus.post(LogRole.OK, output.ifBlank { "(command completed with no output)" }.take(6000))
            } catch (e: Exception) {
                LogBus.post(LogRole.ERROR, e.message ?: "Remote command failed")
            }
        }
    }

    private fun showFiles() {
        val root = column()
        val path = edit("/home/pi")
        root.addView(path)
        val listing = TextView(this).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
            setTextColor(Color.rgb(203, 213, 225))
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val listingScroll = ScrollView(this).apply { addView(listing) }
        root.addView(listingScroll, LinearLayout.LayoutParams(-1, dp(150)))
        root.addView(button("BROWSE") {
            lifecycleScope.launch {
                runCatching { sshService?.listDirectory(path.text.toString()) ?: error("SSH not connected") }
                    .onSuccess { listing.text = it }
                    .onFailure { LogBus.post(LogRole.ERROR, it.message ?: "Browse failed") }
            }
        })
        val filePath = edit("/home/pi/notes.txt")
        val editor = edit("Remote file content", true)
        root.addView(filePath)
        root.addView(editor, LinearLayout.LayoutParams(-1, dp(170)))
        val fileActions = row()
        fileActions.addView(button("OPEN") {
            lifecycleScope.launch {
                runCatching { sshService?.readRemoteFile(filePath.text.toString()) ?: error("SSH not connected") }
                    .onSuccess { editor.setText(it) }
                    .onFailure { LogBus.post(LogRole.ERROR, it.message ?: "Read failed") }
            }
        })
        fileActions.addView(button("SAVE") {
            lifecycleScope.launch {
                runCatching { sshService?.writeRemoteFile(filePath.text.toString(), editor.text.toString()) ?: error("SSH not connected") }
                    .onSuccess { LogBus.post(LogRole.OK, "Remote file saved") }
                    .onFailure { LogBus.post(LogRole.ERROR, it.message ?: "Save failed") }
            }
        })
        fileActions.addView(button("TOUCH") {
            lifecycleScope.launch {
                runCatching { sshService?.createRemoteFile(filePath.text.toString()) ?: error("SSH not connected") }
                    .onSuccess { LogBus.post(LogRole.OK, "Remote file created") }
                    .onFailure { LogBus.post(LogRole.ERROR, it.message ?: "Create failed") }
            }
        })
        fileActions.addView(button("DELETE") {
            android.app.AlertDialog.Builder(this).setTitle("Delete remote path?")
                .setMessage("This removes the selected remote file or directory recursively. This cannot be undone.")
                .setNegativeButton("Cancel", null).setPositiveButton("Continue") { _, _ ->
                    lifecycleScope.launch {
                        runCatching { sshService?.execute("rm -rf -- '${filePath.text.toString().replace("'", "'\\''")}'") ?: error("SSH not connected") }
                            .onSuccess { LogBus.post(LogRole.OK, "Delete command completed") }
                            .onFailure { LogBus.post(LogRole.ERROR, it.message ?: "Delete failed") }
                    }
                }.show()
        })
        root.addView(fileActions)
        replace(root)
    }

    private fun showSettings() {
        val root = column()
        val host = edit("SSH host"); host.setText(vault.sshHost)
        val port = edit("SSH port"); port.setText(vault.sshPort.toString())
        val user = edit("SSH user"); user.setText(vault.sshUser)
        val password = edit("SSH password"); password.inputType = 129; password.setText(vault.sshPassword)
        root.addView(section("SSH TARGET")); root.addView(host); root.addView(port); root.addView(user); root.addView(password)
        root.addView(button("SAVE SSH SETTINGS") {
            vault.sshHost = host.text.toString().trim()
            vault.sshPort = port.text.toString().toIntOrNull()?.coerceIn(1, 65535) ?: 22
            vault.sshUser = user.text.toString().trim()
            vault.sshPassword = password.text.toString()
            LogBus.post(LogRole.OK, "SSH settings saved")
        })

        val gemKey = edit("Gemini API key"); gemKey.inputType = 129; gemKey.setText(vault.geminiKey)
        val model = edit("Gemini model"); model.setText(vault.geminiModel)
        root.addView(section("GEMINI")); root.addView(gemKey); root.addView(model)
        root.addView(button("SAVE + VALIDATE GEMINI") {
            vault.geminiKey = gemKey.text.toString()
            vault.geminiModel = model.text.toString().trim()
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
                    vault.validateGeminiKey(vault.geminiKey, vault.geminiModel)
                }
                LogBus.post(if (result.valid) LogRole.OK else LogRole.ERROR, result.message)
                if (result.models.isNotEmpty()) {
                    val options = result.models.toTypedArray()
                    android.app.AlertDialog.Builder(this@MainActivity).setTitle("Available Gemini models")
                        .setItems(options) { _, which -> model.setText(options[which]); vault.geminiModel = options[which] }.show()
                }
            }
        })

        val pat = edit("GitHub personal access token"); pat.inputType = 129; pat.setText(vault.githubPat)
        val owner = edit("GitHub owner"); owner.setText(vault.githubOwner)
        val repo = edit("GitHub repository"); repo.setText(vault.githubRepo)
        val folder = edit("Skills folder"); folder.setText(vault.githubPath)
        root.addView(section("GITHUB SKILLS")); root.addView(pat); root.addView(owner); root.addView(repo); root.addView(folder)
        root.addView(button("SAVE + VALIDATE GITHUB") {
            vault.githubPat = pat.text.toString()
            vault.githubOwner = owner.text.toString().trim()
            vault.githubRepo = repo.text.toString().trim()
            vault.githubPath = folder.text.toString().trim()
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
                    vault.validateGitHubToken(vault.githubPat)
                }
                LogBus.post(if (result.valid) LogRole.OK else LogRole.ERROR, result.message)
                if (result.valid) runCatching { skills.listSkills() }
                    .onSuccess { LogBus.post(LogRole.SYSTEM, "${it.size} skill files found") }
                    .onFailure { LogBus.post(LogRole.ERROR, it.message ?: "Skill listing failed") }
            }
        })
        val interval = edit("Heartbeat interval seconds (5–300)")
        interval.setText(vault.heartbeatSeconds.toString())
        root.addView(section("CONNECTION")); root.addView(interval)
        root.addView(button("SAVE HEARTBEAT INTERVAL") {
            vault.heartbeatSeconds = interval.text.toString().toIntOrNull() ?: 25
            LogBus.post(LogRole.OK, "Heartbeat interval: ${vault.heartbeatSeconds}s")
        })
        root.addView(button("CONNECT SSH") { startServiceAction(SshDeckService.ACTION_CONNECT) })
        root.addView(button("DISCONNECT SSH") { startServiceAction(SshDeckService.ACTION_DISCONNECT) })
        replace(root)
    }

    private fun startServiceAction(action: String) {
        val intent = Intent(this, SshDeckService::class.java).setAction(action)
        ContextCompat.startForegroundService(this, intent)
        refreshStatus()
    }

    private fun replace(view: View) {
        content.removeAllViews()
        content.addView(view, FrameLayout.LayoutParams(-1, -1))
        refreshStatus()
    }

    private fun column(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(2), dp(6), dp(2), dp(4))
        setBackgroundColor(Color.rgb(7, 10, 14))
    }

    private fun row(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun section(text: String): TextView = TextView(this).apply {
        this.text = "── $text ──"
        setTextColor(Color.rgb(56, 189, 248))
        textSize = 12f
        setPadding(0, dp(12), 0, dp(5))
        typeface = android.graphics.Typeface.MONOSPACE
    }

    private fun edit(hintText: String, multiline: Boolean = false): EditText = EditText(this).apply {
        hint = hintText
        setHintTextColor(Color.rgb(100, 116, 139))
        setTextColor(Color.rgb(226, 232, 240))
        textSize = 13f
        typeface = android.graphics.Typeface.MONOSPACE
        setPadding(dp(9), dp(4), dp(9), dp(4))
        setBackgroundColor(Color.rgb(15, 23, 34))
        if (multiline) {
            minLines = 4
            gravity = Gravity.TOP
            setSingleLine(false)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        } else setSingleLine(true)
    }

    private fun button(label: String, action: () -> Unit): Button = Button(this).apply {
        text = label
        textSize = 10f
        isAllCaps = false
        setTextColor(Color.rgb(226, 232, 240))
        setBackgroundColor(Color.rgb(30, 41, 59))
        setOnClickListener { action() }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}

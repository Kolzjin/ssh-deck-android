package com.vibed.sshdeck

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.IBinder
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList

class MainActivity : AppCompatActivity() {

    private data class UiLogEntry(val role: String, val text: String)

    private lateinit var console: TextView
    private lateinit var scrollView: ScrollView
    private lateinit var promptInput: EditText
    private var sshService: SshDeckService? = null
    private var bound = false

    private val logListener: (UiLogEntry) -> Unit = { entry ->
        runOnUiThread { appendColored(entry) }
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? SshDeckService.LocalBinder
            sshService = binder?.getService()
            bound = true
            emitUi("SYS", "Service bound")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            sshService = null
            bound = false
            emitUi("SYS", "Service unbound")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#090C0F"))
            setPadding(24, 36, 24, 24)
        }

        console = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setTextIsSelectable(true)
        }
        scrollView = ScrollView(this).apply { addView(console) }

        promptInput = EditText(this).apply {
            hint = "Command or vibed goal..."
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }

        val btnRaw = Button(this).apply { text = "SSH Raw" }
        val btnTmuxSnap = Button(this).apply { text = "tmux Log" }
        val btnLoop = Button(this).apply { text = "Agent Stub" }

        root.addView(scrollView, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(promptInput, LinearLayout.LayoutParams(-1, -2))
        root.addView(
            LinearLayout(this).apply {
                addView(btnRaw, LinearLayout.LayoutParams(0, -2, 1f))
                addView(btnTmuxSnap, LinearLayout.LayoutParams(0, -2, 1f))
                addView(btnLoop, LinearLayout.LayoutParams(0, -2, 1f))
            }
        )
        setContentView(root)

        subscribeUiLogs(replayHistory = true, cb = logListener)

        val svcIntent = Intent(this, SshDeckService::class.java).apply {
            putExtra("host", "10.0.0.124")
            putExtra("port", 22)
            putExtra("user", "pi")
        }
        ContextCompat.startForegroundService(this, svcIntent)
        bindService(svcIntent, conn, Context.BIND_AUTO_CREATE)

        btnRaw.setOnClickListener {
            val cmd = promptInput.text.toString().trim()
            if (cmd.isEmpty()) return@setOnClickListener
            emitUi("YOU", cmd)
            lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    runInTmux(cmd)
                }
                emitUi(if (res.exitCode == 0) "SYS" else "ERR", "exit=${res.exitCode}\n${res.output}")
            }
        }

        btnTmuxSnap.setOnClickListener {
            lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    sshService?.exec("tmux capture-pane -t deck -p -S -80 2>/dev/null || echo 'no tmux session'")
                        ?: ExecResult(-1, "Service not bound")
                }
                emitUi(if (res.exitCode == 0) "SYS" else "ERR", res.output)
            }
        }

        btnLoop.setOnClickListener {
            val goal = promptInput.text.toString().trim().ifEmpty { "check host health" }
            lifecycleScope.launch {
                runAgentStub(goal, steps = 3)
            }
        }
    }

    private suspend fun runInTmux(cmd: String): ExecResult {
        val svc = sshService ?: return ExecResult(-1, "Service not bound")
        val escaped = cmd.replace("'", "'\\''")
        val wrapped = "tmux new-session -d -s deck 2>/dev/null; tmux send-keys -t deck '$escaped' Enter; sleep 0.4; tmux capture-pane -t deck -p -S -40"
        return svc.exec(wrapped)
    }

    private suspend fun runAgentStub(goal: String, steps: Int) {
        val probes = listOf("uname -a", "uptime", "df -h /")
        for (i in 1..steps) {
            val cmd = probes[(i - 1) % probes.size]
            emitUi("AI", "[step $i/$steps] goal=\"$goal\" -> $cmd")
            emitUi("YOU", cmd)
            val res = withContext(Dispatchers.IO) {
                sshService?.exec(cmd) ?: ExecResult(-1, "Service not bound")
            }
            emitUi(if (res.exitCode == 0) "SYS" else "ERR", "exit=${res.exitCode}\n${res.output}")
        }
    }

    private fun appendColored(entry: UiLogEntry) {
        val color = when (entry.role) {
            "YOU" -> Color.parseColor("#38BDF8")
            "AI" -> Color.parseColor("#C084FC")
            "ERR" -> Color.parseColor("#F87171")
            else -> Color.parseColor("#94A3B8")
        }
        val text = "[${entry.role}] ${entry.text}\n"
        val span = SpannableString(text).apply {
            setSpan(ForegroundColorSpan(color), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        console.append(span)
        scrollView.post { scrollView.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    override fun onDestroy() {
        unsubscribeUiLogs(logListener)
        if (bound) {
            unbindService(conn)
            bound = false
        }
        super.onDestroy()
    }

    companion object {
        private val history = CopyOnWriteArrayList<UiLogEntry>()
        private val listeners = CopyOnWriteArrayList<(UiLogEntry) -> Unit>()

        private fun emitUi(role: String, text: String) {
            val entry = UiLogEntry(role, text)
            history.add(entry)
            if (role == "ERR") {
                LogBus.error(text)
            } else {
                LogBus.system("[$role] $text")
            }
            for (cb in listeners) cb(entry)
        }

        private fun subscribeUiLogs(replayHistory: Boolean, cb: (UiLogEntry) -> Unit) {
            listeners.add(cb)
            if (replayHistory) {
                for (entry in history) cb(entry)
            }
        }

        private fun unsubscribeUiLogs(cb: (UiLogEntry) -> Unit) {
            listeners.remove(cb)
        }
    }
}

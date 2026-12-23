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

class MainActivity : AppCompatActivity() {

    private lateinit var console: TextView
    private lateinit var scrollView: ScrollView
    private lateinit var promptInput: EditText
    private var sshService: SshDeckService? = null
    private var bound = false

    private val logListener: (LogBus.Entry) -> Unit = { entry ->
        runOnUiThread { appendColored(entry) }
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? SshDeckService.LocalBinder
            sshService = binder?.getService()
            bound = true
            LogBus.emit("SYS", "Service bound")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            sshService = null
            bound = false
            LogBus.emit("SYS", "Service unbound")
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

        LogBus.subscribe(replayHistory = true, cb = logListener)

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
            LogBus.emit("YOU", cmd)
            lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    runInTmux(cmd)
                }
                LogBus.emit(if (res.exitCode == 0) "SYS" else "ERR", "exit=${res.exitCode}\n${res.output}")
            }
        }

        btnTmuxSnap.setOnClickListener {
            lifecycleScope.launch {
                val res = withContext(Dispatchers.IO) {
                    sshService?.exec("tmux capture-pane -t deck -p -S -80 2>/dev/null || echo 'no tmux session'")
                        ?: ExecResult(-1, "Service not bound")
                }
                LogBus.emit(if (res.exitCode == 0) "SYS" else "ERR", res.output)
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
            LogBus.emit("AI", "[step $i/$steps] goal=\"$goal\" -> $cmd")
            LogBus.emit("YOU", cmd)
            val res = withContext(Dispatchers.IO) {
                sshService?.exec(cmd) ?: ExecResult(-1, "Service not bound")
            }
            LogBus.emit(if (res.exitCode == 0) "SYS" else "ERR", "exit=${res.exitCode}\n${res.output}")
        }
    }

    private fun appendColored(entry: LogBus.Entry) {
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
        LogBus.unsubscribe(logListener)
        if (bound) {
            unbindService(conn)
            bound = false
        }
        super.onDestroy()
    }
}

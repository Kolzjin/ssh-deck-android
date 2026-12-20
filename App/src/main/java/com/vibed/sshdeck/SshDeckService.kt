package com.vibed.sshdeck

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.transport.verification.PromiscuousVerifier
import java.io.File

class SshDeckService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): SshDeckService = this@SshDeckService
    }

    private val binder = LocalBinder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var client: SSHClient? = null

    companion object {
        const val CHANNEL_ID = "ssh_deck_channel"
        const val NOTIF_ID = 101
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val host = intent?.getStringExtra("host") ?: "10.0.0.124"
        val port = intent?.getIntExtra("port", 22) ?: 22
        val user = intent?.getStringExtra("user") ?: "pi"
        val password = intent?.getStringExtra("password")
        val keyPath = intent?.getStringExtra("keyPath")

        startForeground(NOTIF_ID, buildNotification("SSH -> $user@$host:$port"))

        scope.launch {
            runCatching {
                connect(host, port, user, password, keyPath)
                LogBus.emit("SYS", "Connected to $user@$host:$port")
            }.onFailure { err ->
                LogBus.emit("ERR", "SSH connect failed: ${err.message}")
            }
        }
        return START_STICKY
    }

    @Synchronized
    private fun connect(host: String, port: Int, user: String, password: String?, keyPath: String?) {
        runCatching { client?.disconnect() }
        val ssh = SSHClient().apply {
            addHostKeyVerifier(PromiscuousVerifier())
            connectTimeout = 8000
            connect(host, port)
            if (!keyPath.isNullOrBlank() && File(keyPath).exists()) {
                val keys = loadKeys(keyPath)
                authPublickey(user, keys)
            } else if (!password.isNullOrEmpty()) {
                authPassword(user, password)
            } else {
                authPublickey(user)
            }
        }
        client = ssh
    }

    fun exec(cmd: String, timeoutSec: Long = 30): Pair<Int, String> {
        val ssh = client ?: return -1 to "No active SSH session"
        if (!ssh.isConnected || !ssh.isAuthenticated) {
            return -1 to "SSH session not authenticated"
        }
        val session = ssh.startSession()
        return try {
            val command = session.exec(cmd)
            val out = command.inputStream.bufferedReader().use { it.readText() }
            val err = command.errorStream.bufferedReader().use { it.readText() }
            command.join(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
            val code = command.exitStatus ?: 0
            val combined = buildString {
                append(out)
                if (err.isNotBlank()) {
                    if (isNotEmpty()) append('\n')
                    append(err)
                }
            }
            code to combined.trimEnd()
        } finally {
            runCatching { session.close() }
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SSH Deck Background Session",
                NotificationManager.IMPORTANCE_LOW
            )
            mgr.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SSH Deck")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        runCatching { client?.disconnect() }
        scope.cancel()
        super.onDestroy()
    }
}

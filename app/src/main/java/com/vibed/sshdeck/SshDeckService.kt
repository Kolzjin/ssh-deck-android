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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.Session
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class SshDeckService : Service() {
    inner class LocalBinder : Binder() { fun service(): SshDeckService = this@SshDeckService }
    private val binder = LocalBinder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    @Volatile private var ssh: SSHClient? = null
    @Volatile private var reconnectJob: Job? = null
    @Volatile private var heartbeatJob: Job? = null
    @Volatile private var desiredConnection = false
    @Volatile private var keepAlive = false
    private val connecting = AtomicBoolean(false)
    private var notificationText = "SSH disconnected"

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "SSH Deck connection", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Must happen synchronously before any coroutine or network work.
        startForeground(NOTIFICATION_ID, buildNotification("SSH disconnected"))
        when (intent?.action) {
            ACTION_CONNECT -> connect()
            ACTION_DISCONNECT -> disconnect()
            ACTION_KEEPALIVE_ON -> setKeepAlive(true)
            ACTION_KEEPALIVE_OFF -> setKeepAlive(false)
        }
        return START_STICKY
    }

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("SSH Deck")
            .setContentText(text)
            .setOngoing(true)
            .build()

    private fun updateNotification(text: String) {
        notificationText = text
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
    }

    fun connect() {
        desiredConnection = true
        reconnectJob?.cancel()
        reconnectJob = scope.launch { reconnectLoop() }
    }

    fun disconnect() {
        desiredConnection = false
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        synchronized(lock) {
            try { ssh?.disconnect() } catch (_: Exception) {}
            ssh = null
        }
        updateNotification("SSH disconnected")
        LogBus.post(LogRole.SYSTEM, "SSH disconnected by user")
    }

    fun setKeepAlive(enabled: Boolean) {
        keepAlive = enabled
        heartbeatJob?.cancel()
        if (enabled && desiredConnection) startHeartbeat()
        LogBus.post(LogRole.SYSTEM, "Keep-alive ${if (enabled) "enabled" else "disabled"}")
    }

    fun isConnected(): Boolean = try {
        val client = ssh
        client != null && client.isConnected && client.isAuthenticated
    } catch (_: Exception) { false }

    suspend fun execute(command: String): String = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val client = ssh ?: throw IOException("SSH is not connected")
        if (!client.isConnected || !client.isAuthenticated) {
            scheduleReconnect()
            throw IOException("SSH connection is unavailable")
        }
        try {
            client.startSession().use { session ->
                val cmd: Session.Command = session.exec(command)
                cmd.join(45, TimeUnit.SECONDS)
                val output = cmd.inputStream.bufferedReader().use { it.readText() }
                val error = cmd.errorStream.bufferedReader().use { it.readText() }
                val status = cmd.exitStatus
                if (status != 0 && status != null) throw IOException("Remote exit $status: ${error.take(1000)}")
                output
            }
        } catch (e: Exception) {
            if (e is IOException || e.javaClass.simpleName.contains("SSH")) scheduleReconnect()
            throw e
        }
    }

    suspend fun listDirectory(path: String): String {
        val safe = shellQuote(path.ifBlank { "~" })
        return execute("ls -la -- $safe")
    }

    suspend fun readRemoteFile(path: String): String {
        val safe = shellQuote(path)
        return execute("if [ -f $safe ]; then base64 -w 0 -- $safe; else echo __SSH_DECK_NOT_FILE__; fi")
            .trim().let {
                if (it == "__SSH_DECK_NOT_FILE__") error("Remote path is not a regular file")
                String(android.util.Base64.decode(it, android.util.Base64.DEFAULT), Charsets.UTF_8)
            }
    }

    suspend fun writeRemoteFile(path: String, content: String) {
        val safe = shellQuote(path)
        val encoded = android.util.Base64.encodeToString(content.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        execute("printf '%s' '${encoded.replace("'", "'\\''")}' | base64 -d > $safe")
    }

    suspend fun createRemoteFile(path: String) { execute("touch -- ${shellQuote(path)}") }
    suspend fun deleteRemotePath(path: String) { execute("rm -i -- ${shellQuote(path)}") }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private suspend fun reconnectLoop() {
        if (!connecting.compareAndSet(false, true)) return
        try {
            var backoff = 2000L
            while (desiredConnection && scope.isActive) {
                try {
                    updateNotification("Connecting to SSH…")
                    val vault = CredentialVault(this)
                    val client = SSHClient()
                    client.addHostKeyVerifier { _, _, _ -> true } // LAN-first convenience; see README security note.
                    client.connect(vault.sshHost, vault.sshPort)
                    client.authPassword(vault.sshUser, vault.sshPassword)
                    synchronized(lock) {
                        try { ssh?.disconnect() } catch (_: Exception) {}
                        ssh = client
                    }
                    updateNotification("SSH connected · ${vault.sshHost}")
                    LogBus.post(LogRole.OK, "SSH connected to ${vault.sshHost}:${vault.sshPort}")
                    backoff = 2000L
                    if (keepAlive) startHeartbeat()
                    return
                } catch (e: Exception) {
                    updateNotification("Reconnecting…")
                    LogBus.post(LogRole.ERROR, "SSH connect failed: ${e.message ?: e.javaClass.simpleName}")
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(30000L)
                }
            }
        } finally {
            connecting.set(false)
        }
    }

    private fun scheduleReconnect() {
        if (desiredConnection && (reconnectJob == null || reconnectJob?.isActive != true)) {
            reconnectJob = scope.launch { reconnectLoop() }
        }
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && keepAlive && desiredConnection) {
                delay(CredentialVault(this@SshDeckService).heartbeatSeconds * 1000L)
                try {
                    if (!isConnected()) throw IOException("SSH transport/authentication lost")
                    // A no-op shell probe is portable across sshj versions and Raspberry Pi OS.
                    execute("echo __ssh_deck_ping__ >/dev/null")
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    LogBus.post(LogRole.ERROR, "Keep-alive failed: ${e.message ?: "connection lost"}")
                    scheduleReconnect()
                    return@launch
                }
            }
        }
    }

    override fun onDestroy() {
        desiredConnection = false
        keepAlive = false
        reconnectJob?.cancel()
        heartbeatJob?.cancel()
        synchronized(lock) {
            try { ssh?.disconnect() } catch (_: Exception) {}
            ssh = null
        }
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_CONNECT = "com.vibed.sshdeck.CONNECT"
        const val ACTION_DISCONNECT = "com.vibed.sshdeck.DISCONNECT"
        const val ACTION_KEEPALIVE_ON = "com.vibed.sshdeck.KEEPALIVE_ON"
        const val ACTION_KEEPALIVE_OFF = "com.vibed.sshdeck.KEEPALIVE_OFF"
        private const val CHANNEL = "ssh_deck_service"
        private const val NOTIFICATION_ID = 44
    }
}

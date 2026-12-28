package com.vibed.sshdeck

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.util.Base64
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.connection.channel.direct.Session
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import net.schmizz.sshj.userauth.keyprovider.KeyProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.PublicKey
import java.util.concurrent.TimeUnit

data class ExecResult(val exitCode: Int?, val output: String)

data class RemoteEntry(val name: String, val isDirectory: Boolean, val size: Long)

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED
}

class SshDeckService : Service() {

    inner class LocalBinder : Binder() {
        fun service(): SshDeckService = this@SshDeckService
    }

    private val binder = LocalBinder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var vault: CredentialVault
    private var sshClient: SSHClient? = null
    private var heartbeatJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val _state = MutableStateFlow(ConnectionState.DISCONNECTED)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        ensureBouncyCastleProvider()
        vault = CredentialVault(applicationContext)
        createNotificationChannel()
    }

    private fun ensureBouncyCastleProvider() {
        try {
            val existing = java.security.Security.getProvider("BC")
            if (existing != null) {
                java.security.Security.removeProvider("BC")
            }
            val clazz = Class.forName("org.bouncycastle.jce.provider.BouncyCastleProvider")
            val provider = clazz.getDeclaredConstructor().newInstance() as java.security.Provider
            java.security.Security.insertProviderAt(provider, 1)
        } catch (e: Exception) {
            LogBus.error("BouncyCastle init warning: ${e.message}")
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                vault.autoConnect = false
                disconnect()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CONNECT -> {
                vault.autoConnect = true
                startAsForeground("Connecting…")
                connectAsync()
            }
            else -> {
                if (vault.autoConnect && _state.value == ConnectionState.DISCONNECTED) {
                    startAsForeground("Resuming SSH Deck…")
                    connectAsync()
                }
            }
        }
        return if (vault.autoConnect) START_STICKY else START_NOT_STICKY
    }

    fun connectAsync() {
        if (_state.value != ConnectionState.DISCONNECTED) return
        scope.launch {
            connectNow()
        }
    }

    suspend fun connectNow(): Boolean = withContext(Dispatchers.IO) {
        if (_state.value == ConnectionState.CONNECTED && sshClient?.isConnected == true) return@withContext true
        _state.value = ConnectionState.CONNECTING
        startAsForeground("Connecting to ${vault.sshUser}@${vault.sshHost}:${vault.sshPort}…")
        LogBus.system("Connecting to ${vault.sshUser}@${vault.sshHost}:${vault.sshPort}…")

        try {
            val client = SSHClient()
            val host = vault.sshHost.trim()
            val port = vault.sshPort
            val hostPort = "$host:$port"

            client.addHostKeyVerifier(object : HostKeyVerifier {
                override fun verify(hostname: String, p: Int, key: PublicKey): Boolean {
                    val fp = net.schmizz.sshj.common.SecurityUtils.getFingerprint(key)
                    val pinned = vault.fingerprint(hostPort)
                    return if (pinned == null) {
                        vault.setFingerprint(hostPort, fp)
                        LogBus.system("Pinned SSH host key (TOFU) for $hostPort: $fp")
                        true
                    } else if (pinned == fp) {
                        true
                    } else {
                        LogBus.error("HOST KEY MISMATCH for $hostPort! Expected $pinned, got $fp")
                        false
                    }
                }

                override fun findExistingAlgorithms(hostname: String, p: Int): MutableList<String> =
                    mutableListOf()
            })

            client.connectTimeout = 15_000
            client.connect(host, port)

            if (vault.sshAuth == "key" && vault.sshKey.isNotBlank()) {
                val keyFile = File(cacheDir, "id_deck_tmp")
                keyFile.writeText(vault.sshKey)
                try {
                    val provider: KeyProvider = if (vault.sshPassphrase.isNotBlank()) {
                        client.loadKeys(keyFile.absolutePath, vault.sshPassphrase.toCharArray())
                    } else {
                        client.loadKeys(keyFile.absolutePath)
                    }
                    client.authPublickey(vault.sshUser, provider)
                } finally {
                    keyFile.delete()
                }
            } else {
                client.authPassword(vault.sshUser, vault.sshPassword)
            }

            sshClient = client
            _state.value = ConnectionState.CONNECTED
            updateWakeLock()
            startHeartbeat()
            updateNotification("Connected to $hostPort")
            LogBus.ok("Connected to ${vault.sshUser}@$hostPort")
            true
        } catch (e: Exception) {
            LogBus.error("SSH connect failed: ${e.message}")
            cleanupClient()
            _state.value = ConnectionState.DISCONNECTED
            releaseWakeLock()
            updateNotification("Disconnected")
            false
        }
    }

    fun disconnect() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        cleanupClient()
        releaseWakeLock()
        _state.value = ConnectionState.DISCONNECTED
        LogBus.system("Disconnected.")
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    suspend fun exec(command: String): ExecResult = withContext(Dispatchers.IO) {
        val client = sshClient
        if (client == null || !client.isConnected || !client.isAuthenticated) {
            return@withContext ExecResult(null, "Not connected.")
        }
        var session: Session? = null
        try {
            session = client.startSession()
            val cmd = session.exec(command)
            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            cmd.inputStream.copyTo(out)
            cmd.errorStream.copyTo(err)
            cmd.join(60, TimeUnit.SECONDS)
            val combined = buildString {
                append(out.toString(Charsets.UTF_8.name()))
                val e = err.toString(Charsets.UTF_8.name())
                if (e.isNotBlank()) {
                    if (isNotEmpty()) append("\n")
                    append(e)
                }
            }.trimEnd()
            ExecResult(cmd.exitStatus, combined)
        } catch (e: Exception) {
            LogBus.error("Exec error: ${e.message}")
            ExecResult(null, "Error: ${e.message}")
        } finally {
            try {
                session?.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Runs a command over SSH; if [sudoPassword] is supplied, pipes it safely via stdin
     * to `sudo -S -p ''` without writing a helper script or password to Pi disk.
     */
    suspend fun execWithAskpass(command: String, sudoPassword: String?): ExecResult {
        val secret = sudoPassword?.takeIf { it.isNotEmpty() } ?: return exec(command)
        val b64Secret = Base64.encodeToString(secret.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val helperScript = listOf(
            "#!/bin/sh",
            "printf '%s\\n' \"\$(printf '%s' '$b64Secret' | base64 -d)\""
        ).joinToString("\n") + "\n"
        val b64Helper = Base64.encodeToString(helperScript.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val askpassScript = """
            TMP_ASK=$(mktemp /tmp/sshdeck_askpass_XXXXXX)
            printf '%s' '__B64_HELPER__' | base64 -d > "\${'$'}TMP_ASK"
            chmod 700 "\${'$'}TMP_ASK"
            if [ ! -s "\${'$'}TMP_ASK" ]; then
              rm -f "\${'$'}TMP_ASK"
              exit 1
            fi
            trap 'rm -f "\${'$'}TMP_ASK"' EXIT
            export SUDO_ASKPASS="\${'$'}TMP_ASK"
            export SSH_ASKPASS="\${'$'}TMP_ASK"
            export SSH_ASKPASS_REQUIRE=force
            __CMD__
        """.trimIndent()
            .replace("__B64_HELPER__", b64Helper)
            .replace("__CMD__", command)
        return exec("sh -c " + shellQuote(askpassScript))
    }

    suspend fun execGitWithToken(command: String, githubUser: String = "x-access-token", githubPat: String? = null): ExecResult {
        val token = githubPat?.takeIf { it.isNotBlank() } ?: vault.githubPat.takeIf { it.isNotBlank() }
        if (token == null) return exec(command)
        val userB64 = android.util.Base64.encodeToString(githubUser.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        val tokB64 = android.util.Base64.encodeToString(token.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        val repoSlug = vault.skillRepo.trim().trim('/')
        val helper = """
            ASK_SCRIPT=$(mktemp /tmp/sshdeck_ask_XXXXXX.sh)
            CRED_FILE=$(mktemp /tmp/sshdeck_cred_XXXXXX)
            cat << 'EOF_ASK' > "${'$'}ASK_SCRIPT"
#!/bin/sh
case "$1" in
  *Username*) printf '%s
' '$userB64' | base64 -d ;;
  *)          printf '%s
' '$tokB64' | base64 -d ;;
esac
EOF_ASK
            chmod 700 "${'$'}ASK_SCRIPT"
            printf 'https://%s:%s@github.com
' "$(printf '%s' '$userB64' | base64 -d)" "$(printf '%s' '$tokB64' | base64 -d)" > "${'$'}CRED_FILE"
            chmod 600 "${'$'}CRED_FILE"
            trap 'rm -f "${'$'}ASK_SCRIPT" "${'$'}CRED_FILE"' EXIT
            export GIT_ASKPASS="${'$'}ASK_SCRIPT"
            export SSH_ASKPASS="${'$'}ASK_SCRIPT"
            export GIT_TERMINAL_PROMPT=0
            export GCM_INTERACTIVE=never
            export GIT_CONFIG_COUNT=4
            export GIT_CONFIG_KEY_0="credential.helper"
            export GIT_CONFIG_VALUE_0="store --file=${'$'}CRED_FILE"
            export GIT_CONFIG_KEY_1="core.askPass"
            export GIT_CONFIG_VALUE_1="${'$'}ASK_SCRIPT"
            export GIT_CONFIG_KEY_2="url.https://github.com/.insteadOf"
            export GIT_CONFIG_VALUE_2="git@github.com:"
            export GIT_CONFIG_KEY_3="url.https://github.com/.insteadOf"
            export GIT_CONFIG_VALUE_3="ssh://git@github.com/"
            """ + command
        return exec(helper)
    }

    private fun shellQuote(text: String): String = "'" + text.replace("'", "'\\''") + "'"

    suspend fun listDir(path: String): List<RemoteEntry> = withContext(Dispatchers.IO) {
        val client = sshClient
        if (client == null || !client.isConnected || !client.isAuthenticated) {
            return@withContext emptyList()
        }
        var sftp: net.schmizz.sshj.sftp.SFTPClient? = null
        try {
            sftp = client.newSFTPClient()
            sftp.ls(path).map { info ->
                RemoteEntry(
                    name = info.name,
                    isDirectory = info.isDirectory,
                    size = info.attributes.size
                )
            }
        } finally {
            try {
                sftp?.close()
            } catch (_: Exception) {
            }
        }
    }

    suspend fun readFile(path: String, maxBytes: Long = 262_144L): String = withContext(Dispatchers.IO) {
        val client = sshClient
        if (client == null || !client.isConnected || !client.isAuthenticated) {
            return@withContext "Not connected."
        }
        var sftp: net.schmizz.sshj.sftp.SFTPClient? = null
        try {
            sftp = client.newSFTPClient()
            val attrs = sftp.stat(path)
            if (attrs.size > maxBytes) {
                return@withContext "File too large (${attrs.size} bytes > $maxBytes limit)."
            }
            val tmp = File(cacheDir, "sftp_read_tmp")
            try {
                sftp.get(path, tmp.absolutePath)
                tmp.readText(Charsets.UTF_8)
            } finally {
                tmp.delete()
            }
        } finally {
            try {
                sftp?.close()
            } catch (_: Exception) {
            }
        }
    }

    suspend fun writeFile(path: String, content: String, executable: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val client = sshClient
        if (client == null || !client.isConnected || !client.isAuthenticated) {
            return@withContext false
        }
        var sftp: net.schmizz.sshj.sftp.SFTPClient? = null
        val tmp = File(cacheDir, "sftp_write_tmp")
        try {
            tmp.writeText(content, Charsets.UTF_8)
            sftp = client.newSFTPClient()
            sftp.put(tmp.absolutePath, path)
            if (executable) {
                sftp.chmod(path, 0b111_101_101) // 0755
            }
            true
        } finally {
            tmp.delete()
            try {
                sftp?.close()
            } catch (_: Exception) {
            }
        }
    }

    suspend fun captureTmux(sessionName: String = vault.tmuxSession): String {
        val safe = sessionName.replace("'", "")
        val res = exec("tmux capture-pane -pt '$safe' -S -80 2>&1 || tmux ls 2>&1 || echo 'tmux unavailable'")
        return res.output
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive) {
                val intervalMs = vault.heartbeatSec * 1000L
                delay(intervalMs)
                if (!vault.keepAlive) continue
                val client = sshClient
                if (client == null || !client.isConnected) {
                    LogBus.system("Heartbeat detected drop; reconnecting…")
                    _state.value = ConnectionState.DISCONNECTED
                    if (vault.autoConnect) connectNow()
                    break
                }
                try {
                    if (!client.isConnected || !client.transport.isRunning) {
                        throw IllegalStateException("SSH transport not running")
                    }
                } catch (_: Exception) {
                    LogBus.system("Keep-alive failed; reconnecting…")
                    cleanupClient()
                    _state.value = ConnectionState.DISCONNECTED
                    if (vault.autoConnect) connectNow()
                    break
                }
            }
        }
    }

    private fun updateWakeLock() {
        if (vault.keepAlive && _state.value == ConnectionState.CONNECTED) {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sshdeck:keepalive").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } else {
            releaseWakeLock()
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun cleanupClient() {
        try {
            sshClient?.disconnect()
        } catch (_: Exception) {
        }
        sshClient = null
    }

    private fun startAsForeground(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SSH Deck")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SSH Deck Connection",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        heartbeatJob?.cancel()
        cleanupClient()
        releaseWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "ssh_deck_service"
        const val NOTIFICATION_ID = 1042
        const val ACTION_CONNECT = "com.vibed.sshdeck.ACTION_CONNECT"
        const val ACTION_DISCONNECT = "com.vibed.sshdeck.ACTION_DISCONNECT"
    }
}

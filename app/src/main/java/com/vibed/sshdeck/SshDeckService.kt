package com.vibed.sshdeck

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Base64
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.transport.verification.PromiscuousVerifier
import net.schmizz.sshj.userauth.password.PasswordFinder
import net.schmizz.sshj.userauth.password.PasswordUtils
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Security
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class ConnState { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING }

/** Outcome of a remote command. stderr is merged into [output]. [exitCode] is null when it timed out. */
data class ExecResult(val exitCode: Int?, val output: String, val timedOut: Boolean = false)

data class RemoteEntry(val name: String, val path: String, val isDir: Boolean)

data class DirListing(val path: String, val entries: List<RemoteEntry>)

internal fun shellQuote(text: String): String = "'" + text.replace("'", "'\"'\"'") + "'"

/** Trust-on-first-use host key check: the first key seen is pinned, a different key later is refused. */
private class TofuVerifier(private val vault: CredentialVault) : PromiscuousVerifier() {
    override fun verify(hostname: String, port: Int, key: PublicKey): Boolean {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.encoded)
        val fingerprint = "SHA256:" + Base64.encodeToString(digest, Base64.NO_WRAP)
        val id = "$hostname:$port"
        val known = vault.fingerprint(id)
        if (known == null) {
            vault.setFingerprint(id, fingerprint)
            LogBus.system("Trusted the host key of $id on first use ($fingerprint).")
            return true
        }
        if (known == fingerprint) return true
        LogBus.error("HOST KEY CHANGED for $id (pinned $known, now $fingerprint). Refusing to connect. If the host was reinstalled, use Settings > Forget host key.")
        return false
    }
}

/**
 * Foreground service that owns the SSH connection. It keeps the link alive with a heartbeat, reconnects with
 * exponential backoff when it drops, and offers command / tmux / file operations to the UI through a binder.
 */
class SshDeckService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): SshDeckService = this@SshDeckService
    }

    private val binder = LocalBinder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectLock = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    private lateinit var vault: CredentialVault

    @Volatile
    private var client: SSHClient? = null

    @Volatile
    private var wantConnected = false

    @Volatile
    private var managerJob: Job? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var bouncyCastleReady = false

    private val _state = MutableStateFlow(ConnState.DISCONNECTED)
    val state: StateFlow<ConnState> = _state.asStateFlow()

    private val _keepAlive = MutableStateFlow(true)
    val keepAlive: StateFlow<Boolean> = _keepAlive.asStateFlow()

    // ---------- Android service plumbing ----------

    override fun onCreate() {
        super.onCreate()
        vault = CredentialVault(applicationContext)
        _keepAlive.value = vault.keepAlive
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android requires startForeground() right after startForegroundService(): do it before any coroutine starts.
        startForegroundCompat(buildNotification(notificationText(_state.value)))
        when (intent?.action) {
            ACTION_CONNECT -> userConnect()
            ACTION_DISCONNECT -> userDisconnect()
            ACTION_KEEPALIVE_ON -> setKeepAlive(true)
            ACTION_KEEPALIVE_OFF -> setKeepAlive(false)
            null -> {
                // The system restarted us after killing the process.
                if (vault.autoConnect) userConnect() else stopSelfNow()
            }
            else -> Unit
        }
        return START_STICKY
    }

    override fun onDestroy() {
        val wasActive = wantConnected
        wantConnected = false
        scope.cancel()
        val c = client
        client = null
        if (c != null) {
            // Disconnecting does network I/O, which is not allowed on the main thread.
            Thread {
                try {
                    c.disconnect()
                } catch (e: Exception) {
                    // already gone
                }
            }.start()
        }
        val lock = wakeLock
        if (lock != null && lock.isHeld) lock.release()
        wakeLock = null
        _state.value = ConnState.DISCONNECTED
        if (wasActive) LogBus.system("Service stopped.")
        super.onDestroy()
    }

    private fun createChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(CHANNEL_ID, "SSH connection", NotificationManager.IMPORTANCE_LOW)
        channel.description = "Keeps the SSH connection to your host alive"
        manager.createNotificationChannel(channel)
    }

    private fun startForegroundCompat(notification: Notification) {
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        ServiceCompat.startForeground(this, NOTIF_ID, notification, type)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SshDeckService::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("SSH Deck")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, "Disconnect", stopIntent)
            .build()
    }

    private fun notificationText(state: ConnState): String {
        return when (state) {
            ConnState.CONNECTED -> "SSH connected · " + vault.sshUser + "@" + vault.sshHost
            ConnState.CONNECTING -> "Connecting…"
            ConnState.RECONNECTING -> "Reconnecting…"
            ConnState.DISCONNECTED -> "Disconnected"
        }
    }

    private fun updateNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIF_ID, buildNotification(notificationText(_state.value)))
    }

    private fun stopSelfNow() {
        stopForeground(Service.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun setState(newState: ConnState) {
        if (_state.value == newState) return
        _state.value = newState
        updateNotification()
        updateWakeLock()
    }

    @Synchronized
    private fun updateWakeLock() {
        val needed = wantConnected && _keepAlive.value
        val current = wakeLock
        if (needed) {
            if (current == null || !current.isHeld) {
                val power = getSystemService(Context.POWER_SERVICE) as PowerManager
                val created = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sshdeck:keepalive")
                created.setReferenceCounted(false)
                created.acquire()
                wakeLock = created
            }
        } else if (current != null && current.isHeld) {
            current.release()
            wakeLock = null
        }
    }

    // ---------- connection control (called by the UI and by notification actions) ----------

    fun userConnect() {
        wantConnected = true
        vault.autoConnect = true
        updateWakeLock()
        ensureManager()
        wake.trySend(Unit)
    }

    fun userDisconnect() {
        wantConnected = false
        vault.autoConnect = false
        wake.trySend(Unit)
        scope.launch {
            closeQuietly()
            setState(ConnState.DISCONNECTED)
            updateWakeLock()
            LogBus.system("Disconnected.")
            Handler(Looper.getMainLooper()).post { stopSelfNow() }
        }
    }

    fun setKeepAlive(on: Boolean) {
        _keepAlive.value = on
        vault.keepAlive = on
        LogBus.system("Keep-Alive " + (if (on) "ON" else "OFF"))
        updateWakeLock()
        if (on && wantConnected) {
            ensureManager()
            wake.trySend(Unit)
        }
    }

    private fun ensureManager() {
        val running = managerJob
        if (running != null && running.isActive) return
        managerJob = scope.launch { manage() }
    }

    /** Connects, then every heartbeat interval checks the link; reconnects with backoff (2s, 4s, 8s, 16s, 30s cap). */
    private suspend fun manage() {
        var attempt = 0
        var lostBefore = false
        try {
            while (wantConnected) {
                if (!isLive()) {
                    setState(if (lostBefore) ConnState.RECONNECTING else ConnState.CONNECTING)
                    try {
                        openConnection()
                        if (!wantConnected) {
                            closeQuietly()
                            break
                        }
                        attempt = 0
                        lostBefore = false
                        setState(ConnState.CONNECTED)
                        LogBus.ok("SSH connected: " + vault.sshUser + "@" + vault.sshHost + ":" + vault.sshPort)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        closeQuietly()
                        LogBus.error("SSH connect failed: " + describe(e))
                        if (!_keepAlive.value) {
                            wantConnected = false
                            vault.autoConnect = false
                            setState(ConnState.DISCONNECTED)
                            break
                        }
                        lostBefore = true
                        val waitMs = backoffMs(attempt)
                        attempt++
                        setState(ConnState.RECONNECTING)
                        LogBus.system("Reconnecting in " + (waitMs / 1000) + "s (attempt " + attempt + ")…")
                        withTimeoutOrNull(waitMs) { wake.receive() }
                        continue
                    }
                }

                // Connected: sleep until the next heartbeat, or until something wakes us (error, toggle, disconnect).
                withTimeoutOrNull(vault.heartbeatSec.coerceIn(5, 300) * 1000L) { wake.receive() }
                if (!wantConnected) break

                if (!_keepAlive.value) {
                    if (!isLive()) {
                        LogBus.error("Connection dropped. Keep-Alive is OFF, so it will not reconnect.")
                        closeQuietly()
                        wantConnected = false
                        vault.autoConnect = false
                        setState(ConnState.DISCONNECTED)
                        break
                    }
                    continue
                }

                if (!isLive() || !heartbeatOk()) {
                    LogBus.error("Connection lost. Reconnecting…")
                    closeQuietly()
                    lostBefore = true
                    setState(ConnState.RECONNECTING)
                }
            }
        } finally {
            if (!wantConnected) setState(ConnState.DISCONNECTED)
            updateWakeLock()
        }
    }

    private fun backoffMs(attempt: Int): Long {
        val shift = if (attempt > 4) 4 else attempt
        val ms = 2000L shl shift
        return if (ms > 30000L) 30000L else ms
    }

    private fun isLive(): Boolean {
        val c = client
        return c != null && c.isConnected && c.isAuthenticated
    }

    /** A tiny no-op command: proves the session layer still answers (not just the TCP socket). Silent when healthy. */
    private fun heartbeatOk(): Boolean {
        val c = client ?: return false
        return try {
            c.startSession().use { session ->
                val command = session.exec("true")
                command.join(8, TimeUnit.SECONDS)
            }
            true
        } catch (e: Exception) {
            LogBus.error("Heartbeat failed: " + describe(e))
            false
        }
    }

    private suspend fun openConnection() {
        connectLock.withLock {
            closeQuietly()
            installBouncyCastle()
            val host = vault.sshHost.trim()
            val user = vault.sshUser.trim()
            if (host.isEmpty() || user.isEmpty()) throw IllegalStateException("Set the host and user in Settings first.")
            val c = SSHClient()
            try {
                c.addHostKeyVerifier(TofuVerifier(vault))
                c.connectTimeout = 10000
                c.timeout = 20000
                c.connect(host, vault.sshPort)
                authenticate(c, user)
                client = c
            } catch (e: Exception) {
                try {
                    c.close()
                } catch (ignored: Exception) {
                    // nothing to close
                }
                throw e
            }
        }
    }

    private fun authenticate(c: SSHClient, user: String) {
        if (vault.sshAuth == "key") {
            val pem = vault.sshKey.replace("\r\n", "\n").trim() + "\n"
            if (pem.isBlank()) throw IllegalStateException("Paste a private key in Settings first.")
            val passphrase = vault.sshPassphrase
            val finder: PasswordFinder? = if (passphrase.isEmpty()) null else PasswordUtils.createOneOff(passphrase.toCharArray())
            val provider = c.loadKeys(pem, null, finder)
            c.authPublickey(user, provider)
        } else {
            c.authPassword(user, vault.sshPassword)
        }
    }

    /** Android ships a cut-down "BC" provider; sshj needs the full BouncyCastle, so swap it in once (via reflection). */
    private fun installBouncyCastle() {
        if (bouncyCastleReady) return
        try {
            Security.removeProvider("BC")
            val provider = Class.forName("org.bouncycastle.jce.provider.BouncyCastleProvider")
                .getDeclaredConstructor()
                .newInstance() as java.security.Provider
            Security.insertProviderAt(provider, 1)
        } catch (e: Throwable) {
            LogBus.error("Could not install BouncyCastle: " + describe(e))
        }
        bouncyCastleReady = true
    }

    private fun closeQuietly() {
        val c = client
        client = null
        if (c != null) {
            try {
                c.disconnect()
            } catch (e: Exception) {
                // already closed
            }
        }
    }

    private fun describe(e: Throwable): String = e.javaClass.simpleName + ": " + (e.message ?: "no details")

    private fun requireClient(): SSHClient {
        val c = client
        if (c == null || !c.isConnected || !c.isAuthenticated) throw IllegalStateException("Not connected to the host.")
        return c
    }

    private fun onConnectionError(e: Exception) {
        LogBus.error("Connection problem: " + describe(e))
        if (wantConnected) {
            closeQuietly()
            if (_keepAlive.value) setState(ConnState.RECONNECTING)
            wake.trySend(Unit) // the manager reconnects when Keep-Alive is ON
        }
    }

    // ---------- remote commands ----------

    /** Runs one command through `sh -c` (stderr merged). [onLine] receives output while it arrives. */
    suspend fun exec(command: String, timeoutSec: Int = 60, onLine: ((String) -> Unit)? = null): ExecResult =
        withContext(Dispatchers.IO) {
            val c = requireClient()
            try {
                runExec(c, command, timeoutSec, onLine)
            } catch (e: IOException) {
                onConnectionError(e)
                throw e
            }
        }

    private fun runExec(c: SSHClient, command: String, timeoutSec: Int, onLine: ((String) -> Unit)?): ExecResult {
        val session = c.startSession()
        val timedOut = AtomicBoolean(false)
        val all = StringBuilder()
        val pending = StringBuilder()
        val watchdog = scope.launch {
            delay(timeoutSec * 1000L)
            timedOut.set(true)
            try {
                session.close()
            } catch (e: Exception) {
                // already closed
            }
        }
        try {
            val cmd = session.exec("sh -c " + shellQuote(command) + " 2>&1")
            val reader = BufferedReader(InputStreamReader(cmd.inputStream, Charsets.UTF_8))
            val buffer = CharArray(2048)
            var truncated = false
            while (true) {
                val n = reader.read(buffer)
                if (n < 0) break
                all.append(buffer, 0, n)
                if (onLine != null) {
                    pending.append(buffer, 0, n)
                    flushLines(pending, onLine, false)
                }
                if (all.length > MAX_OUTPUT_CHARS) {
                    truncated = true
                    break
                }
            }
            if (onLine != null) flushLines(pending, onLine, true)
            if (!truncated) {
                try {
                    cmd.join(5, TimeUnit.SECONDS)
                } catch (e: Exception) {
                    // exit status may stay unknown
                }
            }
            val text = all.toString().trimEnd() + (if (truncated) "\n[output truncated]" else "")
            return ExecResult(if (timedOut.get()) null else cmd.exitStatus, text, timedOut.get())
        } catch (e: IOException) {
            if (timedOut.get()) {
                return ExecResult(null, all.toString().trimEnd() + "\n[timed out after " + timeoutSec + "s]", true)
            }
            throw e
        } finally {
            watchdog.cancel()
            try {
                session.close()
            } catch (e: Exception) {
                // already closed
            }
        }
    }

    private fun flushLines(pending: StringBuilder, onLine: (String) -> Unit, flushAll: Boolean) {
        while (true) {
            val index = pending.indexOf("\n")
            if (index < 0) break
            onLine(pending.substring(0, index).trimEnd('\r'))
            pending.delete(0, index + 1)
        }
        if (flushAll && pending.isNotEmpty()) {
            onLine(pending.toString().trimEnd('\r'))
            pending.setLength(0)
        }
    }

    // ---------- tmux ----------

    private fun tmuxName(): String = shellQuote(if (vault.tmuxSession.isBlank()) "deck" else vault.tmuxSession)

    /** Types the command into the persistent tmux session and returns what the pane shows a moment later. */
    suspend fun tmuxRun(command: String, waitMs: Long = 900L): ExecResult {
        val session = tmuxName()
        val ensure = exec(
            "command -v tmux >/dev/null 2>&1 || { echo 'tmux is not installed on the host (sudo apt install tmux)'; exit 127; }; " +
                "tmux has-session -t " + session + " 2>/dev/null || tmux new-session -d -s " + session,
            20
        )
        if (ensure.exitCode != 0) return ensure
        val send = exec(
            "tmux send-keys -t " + session + " -l " + shellQuote(command) + " && tmux send-keys -t " + session + " Enter",
            20
        )
        if (send.exitCode != 0) return send
        delay(waitMs)
        return tmuxCapture(60)
    }

    suspend fun tmuxCapture(lines: Int = 80): ExecResult =
        exec("tmux capture-pane -p -J -t " + tmuxName() + " -S -" + lines, 20)

    // ---------- files (plain shell commands over the same SSH link) ----------

    suspend fun listDir(path: String): DirListing {
        val target = if (path.isBlank()) "." else path
        val result = exec("cd -- " + shellQuote(target) + " 2>/dev/null && pwd && ls -1Ap --group-directories-first", 30)
        if (result.exitCode != 0) throw IOException("Cannot open directory: $target")
        val lines = result.output.split("\n").map { it.trimEnd('\r') }
        val base = lines.firstOrNull().orEmpty().trim()
        val entries = ArrayList<RemoteEntry>()
        for (line in lines.drop(1)) {
            if (line.isEmpty()) continue
            val isDir = line.endsWith("/")
            val name = line.removeSuffix("/")
            val full = if (base == "/") "/$name" else "$base/$name"
            entries.add(RemoteEntry(name, full, isDir))
        }
        return DirListing(base, entries)
    }

    suspend fun readFile(path: String): String {
        val q = shellQuote(path)
        val result = exec(
            "[ -f " + q + " ] || { echo 'not a regular file'; exit 2; }; " +
                "[ \$(wc -c < " + q + ") -le " + MAX_FILE_BYTES + " ] || { echo 'file is larger than " + (MAX_FILE_BYTES / 1000) + " KB'; exit 3; }; " +
                "base64 < " + q,
            30
        )
        if (result.exitCode != 0) throw IOException(result.output.ifBlank { "Could not read $path" })
        val clean = result.output.filter { !it.isWhitespace() }
        return String(Base64.decode(clean, Base64.DEFAULT), Charsets.UTF_8)
    }

    suspend fun writeFile(path: String, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_FILE_BYTES) throw IOException("The file is larger than " + (MAX_FILE_BYTES / 1000) + " KB.")
        val q = shellQuote(path)
        if (bytes.isEmpty()) {
            val empty = exec(": > $q", 20)
            if (empty.exitCode != 0) throw IOException("Write failed: " + empty.output)
            return
        }
        val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
        var offset = 0
        var first = true
        while (offset < encoded.length) {
            val end = if (offset + CHUNK > encoded.length) encoded.length else offset + CHUNK
            val chunk = encoded.substring(offset, end)
            val redirect = if (first) ">" else ">>"
            val step = exec("printf %s '" + chunk + "' | base64 -d " + redirect + " " + q, 30)
            if (step.exitCode != 0) throw IOException("Write failed: " + step.output)
            first = false
            offset = end
        }
    }

    suspend fun makeDir(path: String) {
        val r = exec("mkdir -p -- " + shellQuote(path), 20)
        if (r.exitCode != 0) throw IOException("mkdir failed: " + r.output)
    }

    suspend fun deletePath(path: String, isDir: Boolean) {
        val r = exec((if (isDir) "rmdir -- " else "rm -- ") + shellQuote(path), 20)
        if (r.exitCode != 0) throw IOException("Delete failed: " + r.output)
    }

    companion object {
        const val ACTION_CONNECT = "com.vibed.sshdeck.action.CONNECT"
        const val ACTION_DISCONNECT = "com.vibed.sshdeck.action.DISCONNECT"
        const val ACTION_KEEPALIVE_ON = "com.vibed.sshdeck.action.KEEPALIVE_ON"
        const val ACTION_KEEPALIVE_OFF = "com.vibed.sshdeck.action.KEEPALIVE_OFF"

        private const val CHANNEL_ID = "ssh_deck_connection"
        private const val NOTIF_ID = 4107
        private const val MAX_OUTPUT_CHARS = 400000
        private const val MAX_FILE_BYTES = 200000
        private const val CHUNK = 12000 // multiple of 4, so every base64 piece decodes on its own
    }
}

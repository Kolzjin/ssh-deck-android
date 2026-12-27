package com.vibed.sshdeck

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Result of an HTTP call: status code plus body text. */
internal data class HttpResult(val code: Int, val body: String) {
    val ok: Boolean get() = code in 200..299
}

/** One shared OkHttp client and a cancellable, coroutine-friendly call helper. */
internal object Http {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    /** Runs the request on the IO dispatcher. Throws IOException on network failure. */
    suspend fun call(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        jsonBody: String? = null
    ): HttpResult = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url)
        for ((name, value) in headers) {
            builder.header(name, value)
        }
        val body = (jsonBody ?: "").toRequestBody(jsonType)
        when (method.uppercase()) {
            "GET" -> builder.get()
            "POST" -> builder.post(body)
            "PUT" -> builder.put(body)
            "DELETE" -> if (jsonBody.isNullOrBlank()) builder.delete() else builder.delete(body)
            else -> throw IllegalArgumentException("Unsupported HTTP method $method")
        }
        client.newCall(builder.build()).awaitResponse().use { response ->
            HttpResult(response.code, response.body?.string().orEmpty())
        }
    }

    /** Pulls a readable message out of a Google- or GitHub-style JSON error body. */
    fun errorText(body: String, limit: Int = 160): String {
        val message: String = try {
            val obj = JSONObject(body)
            val err = obj.opt("error")
            if (err is JSONObject) {
                err.optString("message", body)
            } else if (err is String) {
                err
            } else {
                obj.optString("message", body)
            }
        } catch (e: Exception) {
            body
        }
        return message.take(limit)
    }
}

internal suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (cont.isActive) cont.resume(response) else response.close()
        }
    })
}

data class GeminiValidation(val valid: Boolean, val message: String, val models: List<String>)

data class GitHubValidation(val valid: Boolean, val login: String?, val message: String)

data class HostProfile(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 22,
    val user: String = "pi",
    val auth: String = "password",
    val password: String = "",
    val key: String = "",
    val passphrase: String = "",
    val defaultDir: String = "",
    val tags: String = ""
)

data class Snippet(val name: String, val content: String)

/**
 * Everything sensitive (API keys, tokens, SSH password / private key, notes, scripts) is encrypted with an AES-256-GCM
 * key that lives in the Android Keystore, and only the ciphertext is written to SharedPreferences.
 */
class CredentialVault(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences("ssh_deck_vault", Context.MODE_PRIVATE)

    // ---------- encryption ----------

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore")
        store.load(null)
        val existing = store.getKey(KEY_ALIAS, null)
        if (existing is SecretKey) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val sealed = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(sealed, Base64.NO_WRAP)
    }

    private fun decrypt(token: String): String? {
        return try {
            val parts = token.split(":")
            if (parts.size != 2) return null
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val sealed = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(sealed), Charsets.UTF_8)
        } catch (e: Exception) {
            null // key invalidated or data damaged: behave as if the value was never stored
        }
    }

    fun getString(name: String, default: String = ""): String {
        val raw = prefs.getString(name, null) ?: return default
        return decrypt(raw) ?: default
    }

    fun putString(name: String, value: String) {
        if (value.isEmpty()) {
            prefs.edit().remove(name).apply()
        } else {
            prefs.edit().putString(name, encrypt(value)).apply()
        }
    }

    private fun getBool(name: String, default: Boolean): Boolean {
        val raw = getString(name, if (default) "1" else "0")
        return raw == "1"
    }

    private fun putBool(name: String, value: Boolean) = putString(name, if (value) "1" else "0")

    private fun getInt(name: String, default: Int): Int = getString(name, default.toString()).toIntOrNull() ?: default

    // ---------- settings ----------

    var geminiKey: String
        get() = getString("gemini_key")
        set(value) = putString("gemini_key", value.trim())

    var geminiModel: String
        get() = getString("gemini_model", GeminiClient.DEFAULT_MODEL)
        set(value) = putString("gemini_model", value.trim())

    var githubPat: String
        get() = getString("github_pat")
        set(value) = putString("github_pat", value.trim())

    /** owner/repo that holds the skill files. */
    var skillRepo: String
        get() = getString("skill_repo")
        set(value) = putString("skill_repo", value.trim())

    var skillFolder: String
        get() = getString("skill_folder", "skills")
        set(value) = putString("skill_folder", value.trim())

    var sshHost: String
        get() = getString("ssh_host", "")
        set(value) = putString("ssh_host", value.trim())

    var sshPort: Int
        get() = getInt("ssh_port", 22)
        set(value) = putString("ssh_port", value.toString())

    var sshUser: String
        get() = getString("ssh_user", "pi")
        set(value) = putString("ssh_user", value.trim())

    /** "password" or "key". */
    var sshAuth: String
        get() = getString("ssh_auth", "password")
        set(value) = putString("ssh_auth", value)

    var sshPassword: String
        get() = getString("ssh_password")
        set(value) = putString("ssh_password", value)

    var sshKey: String
        get() = getString("ssh_key")
        set(value) = putString("ssh_key", value)

    var sshPassphrase: String
        get() = getString("ssh_passphrase")
        set(value) = putString("ssh_passphrase", value)

    var tmuxSession: String
        get() = getString("tmux_session", "deck")
        set(value) = putString("tmux_session", value.trim())

    var keepAlive: Boolean
        get() = getBool("keep_alive", true)
        set(value) = putBool("keep_alive", value)

    var heartbeatSec: Int
        get() = getInt("heartbeat_sec", 25)
        set(value) = putString("heartbeat_sec", value.coerceIn(5, 300).toString())

    /** True while the user wants a connection: lets the service resume after the system restarts it. */
    var autoConnect: Boolean
        get() = getBool("auto_connect", false)
        set(value) = putBool("auto_connect", value)

    var skillCheckInterval: Int
        get() = prefs.getInt("skill_check_interval", 5).coerceIn(1, 50)
        set(value) = prefs.edit().putInt("skill_check_interval", value.coerceIn(1, 50)).apply()

    var skillCreationMinSteps: Int
        get() = prefs.getInt("skill_creation_min_steps", 5).coerceIn(1, 100)
        set(value) = prefs.edit().putInt("skill_creation_min_steps", value.coerceIn(1, 100)).apply()

    var maxSteps: Int
        get() = getInt("max_steps", 8)
        set(value) = putString("max_steps", value.coerceIn(1, 200).toString())

    var askpassEnabled: Boolean
        get() = getBool("askpass_enabled", true)
        set(value) = putBool("askpass_enabled", value)

    var relaxedGuardrails: Boolean
        get() = prefs.getBoolean("relaxed_guardrails", false)
        set(value) = prefs.edit().putBoolean("relaxed_guardrails", value).apply()

    var confirmSteps: Boolean
        get() = getBool("confirm_steps", true)
        set(value) = putBool("confirm_steps", value)

    var useSkills: Boolean
        get() = getBool("use_skills", true)
        set(value) = putBool("use_skills", value)

    var scratchpad: String
        get() = getString("scratchpad")
        set(value) = putString("scratchpad", value)

    var knownModels: List<String>
        get() {
            return try {
                val arr = JSONArray(getString("known_models", "[]"))
                val out = ArrayList<String>()
                for (i in 0 until arr.length()) out.add(arr.getString(i))
                out
            } catch (e: Exception) {
                emptyList()
            }
        }
        set(value) {
            val arr = JSONArray()
            for (m in value) arr.put(m)
            putString("known_models", arr.toString())
        }

    var activeHostId: String
        get() = getString("active_host_id", "")
        set(value) = putString("active_host_id", value.trim())

    fun loadHosts(): List<HostProfile> {
        return try {
            val arr = JSONArray(getString("host_profiles", "[]"))
            val out = ArrayList<HostProfile>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    HostProfile(
                        id = o.optString("id"),
                        name = o.optString("name"),
                        host = o.optString("host"),
                        port = o.optInt("port", 22),
                        user = o.optString("user", "pi"),
                        auth = o.optString("auth", "password"),
                        password = o.optString("password"),
                        key = o.optString("key"),
                        passphrase = o.optString("passphrase"),
                        defaultDir = o.optString("defaultDir"),
                        tags = o.optString("tags")
                    )
                )
            }
            if (out.isEmpty() && sshHost.isNotBlank()) {
                listOf(
                    HostProfile(
                        id = "default",
                        name = "Primary Host",
                        host = sshHost,
                        port = sshPort,
                        user = sshUser,
                        auth = sshAuth,
                        password = sshPassword,
                        key = sshKey,
                        passphrase = sshPassphrase,
                        defaultDir = "/home/$sshUser",
                        tags = "migrated"
                    )
                )
            } else {
                out
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveHosts(list: List<HostProfile>) {
        val arr = JSONArray()
        for (h in list) {
            arr.put(
                JSONObject()
                    .put("id", h.id)
                    .put("name", h.name)
                    .put("host", h.host)
                    .put("port", h.port)
                    .put("user", h.user)
                    .put("auth", h.auth)
                    .put("password", h.password)
                    .put("key", h.key)
                    .put("passphrase", h.passphrase)
                    .put("defaultDir", h.defaultDir)
                    .put("tags", h.tags)
            )
        }
        putString("host_profiles", arr.toString())
    }

    fun applyHostProfile(profile: HostProfile) {
        activeHostId = profile.id
        sshHost = profile.host
        sshPort = profile.port
        sshUser = profile.user
        sshAuth = profile.auth
        sshPassword = profile.password
        sshKey = profile.key
        sshPassphrase = profile.passphrase
    }

    fun syncActiveHostFromSettings() {
        val list = loadHosts().toMutableList()
        if (list.isEmpty()) return
        val idx = list.indexOfFirst { it.id == activeHostId }.takeIf { it >= 0 } ?: 0
        val cur = list[idx]
        val updated = cur.copy(
            host = sshHost,
            port = sshPort,
            user = sshUser,
            auth = sshAuth,
            password = sshPassword,
            key = sshKey,
            passphrase = sshPassphrase
        )
        list[idx] = updated
        activeHostId = updated.id
        saveHosts(list)
    }

    fun loadSnippets(): List<Snippet> {
        return try {
            val arr = JSONArray(getString("snippets", "[]"))
            val out = ArrayList<Snippet>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(Snippet(o.optString("name"), o.optString("content")))
            }
            out
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun saveSnippets(list: List<Snippet>) {
        val arr = JSONArray()
        for (s in list) arr.put(JSONObject().put("name", s.name).put("content", s.content))
        putString("snippets", arr.toString())
    }

    // ---------- SSH host key pinning (trust on first use) ----------

    fun fingerprint(hostPort: String): String? {
        return try {
            val obj = JSONObject(getString("fingerprints", "{}"))
            if (obj.has(hostPort)) obj.getString(hostPort) else null
        } catch (e: Exception) {
            null
        }
    }

    fun setFingerprint(hostPort: String, fingerprint: String) {
        val obj = try {
            JSONObject(getString("fingerprints", "{}"))
        } catch (e: Exception) {
            JSONObject()
        }
        obj.put(hostPort, fingerprint)
        putString("fingerprints", obj.toString())
    }

    fun clearFingerprints() = putString("fingerprints", "")

    // ---------- live validation ----------

    /** Lists the models this key can use (this doubles as the key check). */
    suspend fun validateGeminiKey(apiKey: String, model: String): GeminiValidation {
        if (apiKey.isBlank()) return GeminiValidation(false, "Enter an API key first.", emptyList())
        try {
            val names = ArrayList<String>()
            var pageToken = ""
            var pages = 0
            while (pages < 5) {
                var url = "https://generativelanguage.googleapis.com/v1beta/models?pageSize=200"
                if (pageToken.isNotEmpty()) url += "&pageToken=$pageToken"
                val res = Http.call("GET", url, mapOf("x-goog-api-key" to apiKey.trim()))
                if (!res.ok) {
                    return GeminiValidation(false, "Rejected (HTTP ${res.code}): ${Http.errorText(res.body)}", emptyList())
                }
                val root = JSONObject(res.body)
                val models = root.optJSONArray("models")
                if (models != null) {
                    for (i in 0 until models.length()) {
                        val m = models.getJSONObject(i)
                        val methods = m.optJSONArray("supportedGenerationMethods")
                        var canGenerate = false
                        if (methods != null) {
                            for (j in 0 until methods.length()) {
                                if (methods.getString(j) == "generateContent") canGenerate = true
                            }
                        }
                        if (canGenerate) names.add(m.optString("name").removePrefix("models/"))
                    }
                }
                pageToken = root.optString("nextPageToken", "")
                pages++
                if (pageToken.isEmpty()) break
            }
            val sorted = names.filter { it.isNotEmpty() }.distinct().sorted()
            val note = if (model.isNotBlank() && !sorted.contains(model)) {
                " Note: the selected model \"$model\" is not in the list. Pick one below."
            } else {
                ""
            }
            return GeminiValidation(true, "Key valid. ${sorted.size} models available.$note", sorted)
        } catch (e: IOException) {
            return GeminiValidation(false, "Network error: ${e.message}", emptyList())
        } catch (e: Exception) {
            return GeminiValidation(false, "Unexpected answer: ${e.message}", emptyList())
        }
    }

    /** Calls GitHub's /user endpoint with the token. */
    suspend fun validateGitHubToken(pat: String): GitHubValidation {
        if (pat.isBlank()) return GitHubValidation(false, null, "Enter a token first.")
        try {
            val res = Http.call(
                "GET",
                "https://api.github.com/user",
                mapOf(
                    "Authorization" to "Bearer ${pat.trim()}",
                    "Accept" to "application/vnd.github+json",
                    "X-GitHub-Api-Version" to "2022-11-28"
                )
            )
            if (res.code == 401) return GitHubValidation(false, null, "Token rejected (expired, revoked or mistyped).")
            if (!res.ok) return GitHubValidation(false, null, "GitHub answered HTTP ${res.code}: ${Http.errorText(res.body)}")
            val login = JSONObject(res.body).optString("login", "")
            return if (login.isEmpty()) {
                GitHubValidation(false, null, "GitHub answered without a login.")
            } else {
                GitHubValidation(true, "@$login", "Token valid for @$login.")
            }
        } catch (e: IOException) {
            return GitHubValidation(false, null, "Network error: ${e.message}")
        } catch (e: Exception) {
            return GitHubValidation(false, null, "Unexpected answer: ${e.message}")
        }
    }

    companion object {
        private const val KEY_ALIAS = "ssh_deck_vault_key"
    }
}

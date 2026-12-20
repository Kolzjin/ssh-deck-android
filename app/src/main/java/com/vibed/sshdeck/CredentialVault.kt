package com.vibed.sshdeck

import android.content.Context
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class ValidationResult(
    val valid: Boolean,
    val message: String,
    val models: List<String> = emptyList()
)

class CredentialVault(context: Context) {
    private val prefs = context.getSharedPreferences("ssh_deck_secure", Context.MODE_PRIVATE)
    private val alias = "ssh_deck_aes_key"
    private val http = OkHttpClient()

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance("AES", "AndroidKeyStore")
        generator.init(
            android.security.keystore.KeyGenParameterSpec.Builder(
                alias,
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                    android.security.keystore.KeyProperties.PURPOSE_DECRYPT
            ).setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private fun putSecret(name: String, value: String) {
        if (value.isBlank()) {
            prefs.edit().remove(name).apply()
            return
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val packed = cipher.iv + encrypted
        prefs.edit().putString(name, Base64.encodeToString(packed, Base64.NO_WRAP)).apply()
    }

    private fun getSecret(name: String, fallback: String = ""): String {
        val packed = prefs.getString(name, null) ?: return fallback
        return try {
            val bytes = Base64.decode(packed, Base64.NO_WRAP)
            val iv = bytes.copyOfRange(0, 12)
            val encrypted = bytes.copyOfRange(12, bytes.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(encrypted), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    var geminiKey: String
        get() = getSecret("gemini_key")
        set(value) = putSecret("gemini_key", value)

    var githubPat: String
        get() = getSecret("github_pat")
        set(value) = putSecret("github_pat", value)

    var sshPassword: String
        get() = getSecret("ssh_password")
        set(value) = putSecret("ssh_password", value)

    var sshHost: String
        get() = prefs.getString("ssh_host", "10.0.0.124") ?: "10.0.0.124"
        set(value) { prefs.edit().putString("ssh_host", value).apply() }

    var sshPort: Int
        get() = prefs.getInt("ssh_port", 22)
        set(value) { prefs.edit().putInt("ssh_port", value).apply() }

    var sshUser: String
        get() = prefs.getString("ssh_user", "pi") ?: "pi"
        set(value) { prefs.edit().putString("ssh_user", value).apply() }

    var geminiModel: String
        get() = prefs.getString("gemini_model", "gemini-2.5-flash") ?: "gemini-2.5-flash"
        set(value) { prefs.edit().putString("gemini_model", value).apply() }

    var githubOwner: String
        get() = prefs.getString("github_owner", "") ?: ""
        set(value) { prefs.edit().putString("github_owner", value).apply() }

    var githubRepo: String
        get() = prefs.getString("github_repo", "") ?: ""
        set(value) { prefs.edit().putString("github_repo", value).apply() }

    var githubPath: String
        get() = prefs.getString("github_path", "skills") ?: "skills"
        set(value) { prefs.edit().putString("github_path", value).apply() }

    var heartbeatSeconds: Int
        get() = prefs.getInt("heartbeat_seconds", 25)
        set(value) { prefs.edit().putInt("heartbeat_seconds", value.coerceIn(5, 300)).apply() }

    var keepAliveEnabled: Boolean
        get() = prefs.getBoolean("keep_alive", false)
        set(value) { prefs.edit().putBoolean("keep_alive", value).apply() }

    fun validateGeminiKey(apiKey: String, model: String): ValidationResult {
        if (apiKey.isBlank()) return ValidationResult(false, "API key is empty")
        return try {
            val request = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models?key=$apiKey")
                .get().build()
            http.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) return ValidationResult(false, "Gemini HTTP ${response.code}")
                val array = JSONObject(body).optJSONArray("models")
                val models = mutableListOf<String>()
                if (array != null) for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val name = item.optString("name").removePrefix("models/")
                    val methods = item.optJSONArray("supportedGenerationMethods")
                    var supports = false
                    if (methods != null) for (j in 0 until methods.length()) {
                        if (methods.optString(j) == "generateContent") supports = true
                    }
                    if (supports) models.add(name)
                }
                val modelExists = models.any { it == model }
                ValidationResult(true, if (modelExists) "Gemini key valid; model available" else "Gemini key valid; selected model not listed", models)
            }
        } catch (e: Exception) {
            ValidationResult(false, e.message ?: "Gemini validation failed")
        }
    }

    fun validateGitHubToken(pat: String): ValidationResult {
        if (pat.isBlank()) return ValidationResult(false, "GitHub token is empty")
        return try {
            val request = Request.Builder().url("https://api.github.com/user")
                .header("Authorization", "Bearer $pat")
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28").build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) ValidationResult(false, "GitHub HTTP ${response.code}")
                else ValidationResult(true, "@${JSONObject(response.body?.string().orEmpty()).optString("login")} valid")
            }
        } catch (e: Exception) {
            ValidationResult(false, e.message ?: "GitHub validation failed")
        }
    }
}

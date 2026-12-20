package com.vibed.sshdeck

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class SkillFile(val name: String, val path: String, val content: String = "")

class GitHubSkillSync(private val vault: CredentialVault) {
    private val http = OkHttpClient.Builder().callTimeout(45, TimeUnit.SECONDS).build()
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private fun base(): String {
        require(vault.githubOwner.isNotBlank() && vault.githubRepo.isNotBlank()) { "Configure GitHub owner and repository." }
        return "https://api.github.com/repos/${vault.githubOwner}/${vault.githubRepo}/contents"
    }

    private fun request(url: String): Request.Builder = Request.Builder().url(url)
        .header("Authorization", "Bearer ${vault.githubPat}")
        .header("Accept", "application/vnd.github+json")
        .header("X-GitHub-Api-Version", "2022-11-28")

    suspend fun listSkills(): List<SkillFile> = withContext(Dispatchers.IO) {
        val path = vault.githubPath.trim('/')
        val url = base() + if (path.isBlank()) "" else "/$path"
        http.newCall(request(url).build()).execute().use { response ->
            val body = response.body?.string().orEmpty()
            check(response.isSuccessful) { "GitHub list HTTP ${response.code}: $body" }
            val arr = JSONArray(body)
            buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    if (item.optString("type") == "file" && item.optString("name").endsWith(".md", true)) {
                        add(SkillFile(item.optString("name"), item.optString("path")))
                    }
                }
            }
        }
    }

    suspend fun readSkill(path: String): SkillFile = withContext(Dispatchers.IO) {
        http.newCall(request(base() + "/" + path.trimStart('/')).build()).execute().use { response ->
            val body = response.body?.string().orEmpty()
            check(response.isSuccessful) { "GitHub read HTTP ${response.code}: $body" }
            val obj = JSONObject(body)
            val content = String(Base64.decode(obj.optString("content").replace("\n", ""), Base64.DEFAULT), Charsets.UTF_8)
            SkillFile(obj.optString("name"), obj.optString("path"), content)
        }
    }

    suspend fun saveSkill(path: String, content: String, message: String): Unit = withContext(Dispatchers.IO) {
        val fullPath = if (path.startsWith(vault.githubPath.trim('/'))) path else vault.githubPath.trim('/') + "/" + path.trimStart('/')
        val url = base() + "/" + fullPath
        var sha: String? = null
        http.newCall(request(url).build()).execute().use { response ->
            if (response.isSuccessful) sha = JSONObject(response.body?.string().orEmpty()).optString("sha").takeIf { it.isNotBlank() }
        }
        val payload = JSONObject()
            .put("message", message)
            .put("content", Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
        if (sha != null) payload.put("sha", sha)
        val req = request(url).put(payload.toString().toRequestBody(jsonType)).build()
        http.newCall(req).execute().use { response ->
            val body = response.body?.string().orEmpty()
            check(response.isSuccessful) { "GitHub save HTTP ${response.code}: $body" }
        }
    }

    suspend fun matchingSkills(query: String): String {
        return try {
            val terms = query.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length > 3 }.toSet()
            val files = listSkills()
            files.mapNotNull { file ->
                val content = readSkill(file.path).content
                val haystack = (file.name + " " + content).lowercase()
                val score = terms.count { haystack.contains(it) }
                if (score > 0) "## ${file.name}\n$content" else null
            }.take(4).joinToString("\n\n").take(12000)
        } catch (e: Exception) {
            LogBus.post(LogRole.SYSTEM, "Skill lookup skipped: ${e.message}")
            ""
        }
    }
}

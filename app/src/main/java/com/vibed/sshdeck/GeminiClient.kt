package com.vibed.sshdeck

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class AgentStep(val command: String, val rationale: String)

class GeminiClient(private val vault: CredentialVault) {
    private val http = OkHttpClient.Builder()
        .callTimeout(90, TimeUnit.SECONDS)
        .build()
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    suspend fun listModels(): List<String> = withContext(Dispatchers.IO) {
        val key = vault.geminiKey
        require(key.isNotBlank()) { "Save a Gemini API key first." }
        val request = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models?key=$key").build()
        http.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            check(response.isSuccessful) { "Gemini HTTP ${response.code}: $body" }
            val arr = JSONObject(body).optJSONArray("models") ?: JSONArray()
            buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val methods = item.optJSONArray("supportedGenerationMethods") ?: JSONArray()
                    var supported = false
                    for (j in 0 until methods.length()) if (methods.optString(j) == "generateContent") supported = true
                    if (supported) add(item.optString("name").removePrefix("models/"))
                }
            }
        }
    }

    suspend fun generate(prompt: String, system: String = "You are a careful Linux shell assistant. Return concise, safe output.") : String =
        withContext(Dispatchers.IO) {
            val key = vault.geminiKey
            require(key.isNotBlank()) { "Save a Gemini API key first." }
            val payload = JSONObject()
                .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
                .put("contents", JSONArray().put(JSONObject().put("role", "user")
                    .put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
                .put("generationConfig", JSONObject().put("temperature", 0.2))
            val request = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models/${vault.geminiModel}:generateContent?key=$key")
                .post(payload.toString().toRequestBody(jsonType)).build()
            http.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                check(response.isSuccessful) { "Gemini HTTP ${response.code}: $body" }
                val candidates = JSONObject(body).optJSONArray("candidates")
                val parts = candidates?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
                buildString {
                    if (parts != null) for (i in 0 until parts.length()) append(parts.optJSONObject(i)?.optString("text").orEmpty())
                }.ifBlank { error("Gemini returned no text.") }
            }
        }

    suspend fun toBash(naturalLanguage: String, skills: String = ""): String {
        val prompt = """
            Convert the user's request into a single Bash command or a short Bash script.
            Return ONLY executable Bash, no markdown fences and no explanation.
            Do not include destructive commands unless the user explicitly requested the destructive action.
            Prefer safe inspection commands. Do not use sudo unless requested.
            Relevant reusable skills:
            $skills

            User request:
            $naturalLanguage
        """.trimIndent()
        return generate(prompt, "You translate natural language into Bash for a Raspberry Pi OS host. Output only shell code.")
            .trim().removePrefix("```bash").removePrefix("```").removeSuffix("```").trim()
    }

    suspend fun nextAgentStep(goal: String, transcript: String, skills: String): AgentStep {
        val prompt = """
            You are operating a Raspberry Pi through SSH. Plan one small next step toward the goal.
            Return strict JSON with keys "command" and "rationale". If finished, return command "DONE".
            Commands must be bounded, observable and avoid destructive changes unless the goal clearly requires them.
            Never request credentials or print secrets.
            Goal: $goal
            Previous observations:
            $transcript
            Reusable skills:
            $skills
        """.trimIndent()
        val raw = generate(prompt, "Return only a JSON object.").trim()
            .removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val obj = JSONObject(raw)
        AgentStep(obj.optString("command", "DONE"), obj.optString("rationale", ""))
    }
}

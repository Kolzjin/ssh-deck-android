package com.vibed.sshdeck

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

class GeminiException(message: String) : Exception(message)

/** Lets the UI's Stop button end a running agent loop between steps. */
class AgentHandle {
    @Volatile
    var stopRequested: Boolean = false

    fun stop() {
        stopRequested = true
    }
}

data class AgentStep(val thought: String, val command: String, val done: Boolean, val summary: String)

/** Removes accidental markdown fences from a model answer. A fenced block wins over surrounding chatter. */
internal fun stripFences(text: String): String {
    var t = text.replace("\r\n", "\n").trim()
    val block = Regex("""```[A-Za-z0-9_+.-]*[ \t]*\n([\s\S]*?)\n?```""").find(t)
    if (block != null) {
        t = block.groupValues[1]
    } else {
        t = t.replace(Regex("""^```[A-Za-z0-9_+.-]*[ \t]*\n?"""), "")
        t = t.replace(Regex("""\n?```\s*$"""), "")
    }
    return t.trim()
}

private val COMMAND_SYSTEM = """
    You translate the user's request into ONE ready-to-run bash command, or a very short script, for a Raspberry Pi running Raspberry Pi OS (Debian, bash).
    Output ONLY the command text. No markdown code fences, no explanations, no commentary.
    The command must be non-interactive: no editors, no pagers, no prompts (use -y or --no-pager where needed).
    Prefer safe, read-only commands unless the user clearly asks for a change. Do not use sudo unless the task needs it.
""".trimIndent()

private val AGENT_SYSTEM = """
    You are an operations agent controlling a Raspberry Pi (Raspberry Pi OS / Debian, bash) over SSH. Work toward the user's goal in small steps.
    Every reply MUST be a single JSON object and nothing else, with exactly these keys:
    {"thought": "short plan for this step", "command": "ONE non-interactive bash command, or an empty string when finished", "done": false, "summary": ""}
    Rules:
    - One command per step. Commands must be non-interactive (no editors, pagers or prompts; use -y or --no-pager where needed).
    - Prefer read-only inspection first. Never run destructive commands (rm -rf, mkfs, dd, shutdown, reboot, overwriting configuration) unless the goal explicitly requires it.
    - After each command you receive its exit code and output. Use them to decide the next step.
    - When the goal is achieved, or cannot be achieved, set "done" to true, leave "command" empty and explain the outcome in "summary".
""".trimIndent()

class GeminiClient(private val vault: CredentialVault) {

    companion object {
        const val DEFAULT_MODEL = "gemini-2.5-flash"
        val FALLBACK_MODELS: List<String> = listOf("gemini-2.5-flash", "gemini-2.5-pro")
        private const val MAX_OBSERVATION_CHARS = 4000
    }

    fun currentModel(): String {
        val m = vault.geminiModel.trim()
        return if (m.isEmpty()) DEFAULT_MODEL else m
    }

    /** Refreshes the list of usable models from the API (also validates the key). Cached in the vault. */
    suspend fun refreshModels(): GeminiValidation {
        val result = vault.validateGeminiKey(vault.geminiKey, currentModel())
        if (result.valid && result.models.isNotEmpty()) {
            vault.knownModels = result.models
        }
        return result
    }

    // ---------- natural language -> bash ----------

    /** One request, no side effects: returns the command text for the user to review or run. */
    suspend fun commandFromText(request: String, skillContext: String): String {
        var system = COMMAND_SYSTEM
        if (skillContext.isNotBlank()) {
            system += "\n\nReference skills from the user's library (apply them when relevant):\n" + skillContext
        }
        val contents = JSONArray().put(turn("user", request))
        val command = stripFences(generate(system, contents, false))
        if (command.isBlank()) throw GeminiException("Gemini returned an empty command.")
        return command
    }

    // ---------- bounded agent loop: plan -> exec -> observe -> next ----------

    /**
     * Runs at most [maxSteps] steps. [approve] is asked before every command (return false to skip it) and
     * [execute] runs an approved command on the host. Returns the final summary.
     */
    suspend fun runAgent(
        goal: String,
        maxSteps: Int,
        skillContext: String,
        handle: AgentHandle,
        approve: suspend (String) -> Boolean,
        execute: suspend (String) -> ExecResult
    ): String {
        var system = AGENT_SYSTEM
        if (skillContext.isNotBlank()) {
            system += "\n\nReference skills from the user's library (apply them when relevant):\n" + skillContext
        }
        val contents = JSONArray()
        contents.put(turn("user", "Goal: $goal\n\nBegin. Reply with the JSON object only."))

        var step = 0
        while (step < maxSteps) {
            if (handle.stopRequested) {
                LogBus.system("Agent stopped.")
                return "Stopped by user."
            }
            step++
            LogBus.agent("Step $step/$maxSteps: asking ${currentModel()}…")
            val reply = generate(system, contents, true)
            contents.put(turn("model", reply))
            val plan = parseStep(reply)

            if (plan.thought.isNotBlank()) LogBus.agent("Plan: ${plan.thought}")
            if (plan.done || plan.command.isBlank()) {
                val summary = if (plan.summary.isBlank()) "Finished." else plan.summary
                LogBus.ok("Agent finished: $summary")
                return summary
            }

            val command = plan.command
            LogBus.agent("Next command: $command")
            if (handle.stopRequested) {
                LogBus.system("Agent stopped.")
                return "Stopped by user."
            }
            if (!approve(command)) {
                LogBus.system("Command skipped. Asking the agent for another approach.")
                contents.put(turn("user", "The user declined to run that command. Propose a different approach, or finish."))
                continue
            }

            val result = execute(command)
            val code = if (result.exitCode == null) "unknown" else result.exitCode.toString()
            val output = if (result.output.length > MAX_OBSERVATION_CHARS) {
                "[earlier output omitted]\n" + result.output.takeLast(MAX_OBSERVATION_CHARS)
            } else {
                result.output
            }
            contents.put(
                turn(
                    "user",
                    "Command: $command\nExit code: $code\nOutput:\n$output\n\nContinue. Reply with the JSON object only."
                )
            )
        }
        LogBus.system("Agent reached the step limit ($maxSteps).")
        return "Step limit reached."
    }

    // ---------- plumbing ----------

    private fun turn(role: String, text: String): JSONObject {
        return JSONObject()
            .put("role", role)
            .put("parts", JSONArray().put(JSONObject().put("text", text)))
    }

    private fun parseStep(reply: String): AgentStep {
        val cleaned = stripFences(reply)
        var obj: JSONObject? = try {
            JSONObject(cleaned)
        } catch (first: Exception) {
            null
        }
        if (obj == null) {
            val start = cleaned.indexOf('{')
            val end = cleaned.lastIndexOf('}')
            if (start >= 0 && end > start) {
                obj = try {
                    JSONObject(cleaned.substring(start, end + 1))
                } catch (second: Exception) {
                    null
                }
            }
        }
        if (obj == null) {
            // Not JSON: treat the text as the final answer instead of looping forever.
            return AgentStep(cleaned.take(300), "", true, cleaned.take(300))
        }
        val rawCommand = obj.opt("command")
        val command = if (rawCommand is String) rawCommand.trim() else ""
        return AgentStep(
            obj.optString("thought", ""),
            command,
            obj.optBoolean("done", false),
            obj.optString("summary", "")
        )
    }

    private suspend fun generate(system: String?, contents: JSONArray, json: Boolean): String {
        val key = vault.geminiKey.trim()
        if (key.isEmpty()) throw GeminiException("No Gemini API key. Add one in Settings.")
        val body = JSONObject()
        if (system != null) {
            body.put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
        }
        body.put("contents", contents)
        if (json) {
            body.put("generationConfig", JSONObject().put("responseMimeType", "application/json"))
        }
        val url = "https://generativelanguage.googleapis.com/v1beta/models/" + Uri.encode(currentModel()) + ":generateContent"
        val res = try {
            Http.call("POST", url, mapOf("x-goog-api-key" to key), body.toString())
        } catch (e: IOException) {
            throw GeminiException("Network error talking to Gemini: ${e.message}")
        }
        if (!res.ok) throw GeminiException(describeHttp(res.code, res.body))
        return extractText(res.body)
    }

    private fun extractText(body: String): String {
        val root = JSONObject(body)
        val candidates = root.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) {
            val reason = root.optJSONObject("promptFeedback")?.optString("blockReason").orEmpty()
            throw GeminiException(if (reason.isNotEmpty()) "Gemini blocked the request ($reason)." else "Gemini returned no answer.")
        }
        val parts = candidates.getJSONObject(0).optJSONObject("content")?.optJSONArray("parts")
        val text = StringBuilder()
        if (parts != null) {
            for (i in 0 until parts.length()) {
                text.append(parts.getJSONObject(i).optString("text", ""))
            }
        }
        if (text.isBlank()) throw GeminiException("Gemini returned an empty answer.")
        return text.toString()
    }

    private fun describeHttp(code: Int, body: String): String {
        val detail = Http.errorText(body)
        return when (code) {
            400 -> if (detail.contains("API key", ignoreCase = true)) "Gemini rejected the API key." else "Gemini rejected the request: $detail"
            401, 403 -> "Gemini refused access (HTTP $code). Check the API key and that the API is enabled."
            404 -> "Model \"${currentModel()}\" was not found for this key. Refresh the model list in Settings."
            429 -> "Gemini rate limit reached (HTTP $code). Wait a moment and try again."
            in 500..599 -> "Gemini is having trouble (HTTP $code). Try again shortly."
            else -> "Gemini error HTTP $code: $detail"
        }
    }
}

package com.vibed.sshdeck

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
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
    val openIdx = t.indexOf("```")
    if (openIdx >= 0) {
        val lineEnd = t.indexOf('\n', openIdx)
        if (lineEnd >= 0) {
            val closeIdx = t.indexOf("```", lineEnd + 1)
            if (closeIdx >= 0) {
                return t.substring(lineEnd + 1, closeIdx).trim()
            }
            t = t.substring(lineEnd + 1).trim()
        }
    }
    if (t.endsWith("```")) {
        t = t.removeSuffix("```").trim()
    }
    return t.trim()
}
internal fun isRiskyNetworkOrGitCommand(command: String): String? {
    val low = command.lowercase()
    val gitMut = Regex("""\bgit\s+(push|pull|fetch|clone)\b""").containsMatchIn(low)
    if (gitMut) return "Git remote operation (push/pull/fetch/clone)"
    val dl = Regex("""\b(curl|wget|aria2c|scp|rsync)\b""").containsMatchIn(low) &&
        (low.contains("http://") || low.contains("https://") || low.contains("@"))
    if (dl) return "External download/transfer"
    val pkg = Regex("""\b(apt(-get)?|pip3?|npm|pnpm|yarn|cargo|brew)\s+(install|update|upgrade)\b""").containsMatchIn(low)
    if (pkg) return "Package manager network action"
    return null
}

private val COMMAND_SYSTEM = """
    You translate the user's request into ONE ready-to-run bash command, or a very short script, for a Raspberry Pi running Raspberry Pi OS (Debian, bash).
    Output ONLY the command text. No markdown code fences, no explanations, no commentary.
    The command must be non-interactive: no editors, no pagers, no prompts (use -y or --no-pager where needed).
    Prefer safe, read-only commands unless the user clearly asks for a change. Do not use sudo unless the task needs it.
""".trimIndent()

private val AGENT_SYSTEM = """
    You are an operations agent controlling a remote Linux/Unix host over SSH. Work toward the user's goal in small steps.
    Every reply MUST be a single JSON object and nothing else, with exactly these keys:
    {"thought": "short plan for this step", "command": "ONE non-interactive bash command, or an empty string when finished", "done": false, "summary": ""}
    Rules:
    - One command per step. Commands must be non-interactive (no editors, pagers or prompts; use -y or --no-pager where needed).
    - Prefer read-only inspection first. Never run destructive commands (rm -rf, mkfs, dd, shutdown, reboot, overwriting configuration) unless the goal explicitly requires it.
    - After each command you receive its exit code and output. Use them to decide the next step.
    - Non-zero exit codes, missing commands/tools (127), permission denied, or missing paths are NORMAL observations, NOT reasons to quit. Adapt and try fallbacks:
      * Missing command/tool: check `command -v` / `which`, try equivalents (e.g. `ss` vs `netstat`, `ip` vs `ifconfig`, `rg`/`grep`, `python3`, `journalctl` vs `/var/log`), or inspect available binaries in `PATH`.
      * Permission denied: check `id`, file ownership/permissions, read-only mounts, or retry with `sudo -n` / non-privileged alternatives instead of giving up.
      * Missing file/service: check parent dirs, alternate paths, or service managers before concluding.
    - Network downloads & git remote mutations (`git push`, `git pull`, `git fetch`, `git clone`, `curl`/`wget` to external hosts, `pip`/`npm`/`apt` installs) REQUIRE explicit user approval via the normal command flow — never bypass or auto-skip them.
    - Only set "done": true after you have actually tried reasonable alternatives or confirmed the host genuinely cannot fulfill the goal; when doing so, clearly list what failed and what fallback was tried in "summary".
""".trimIndent()

class GeminiClient(private val vault: CredentialVault) {

    companion object {
        const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
        val FALLBACK_MODELS: List<String> = listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite")
        private const val MAX_OBSERVATION_CHARS = 4000
        private const val MAX_RETRIES_PER_MODEL = 3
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
    suspend fun commandFromText(request: String, skillContext: String, sftpContext: String = "", hostContext: String = ""): String {
        var system = COMMAND_SYSTEM
        if (hostContext.isNotBlank()) {
            system += "\n\n[Target Host]\n" + hostContext.take(1000)
        }
        if (sftpContext.isNotBlank()) {
            system += "\n\n[SFTP Snapshot]\n" + sftpContext.take(4000)
        }
        if (skillContext.isNotBlank()) {
            system += "\n\nReference skills from the user's library (apply them when relevant):\n" + skillContext
        }
        val contents = JSONArray().put(turn("user", request))
        val command = stripFences(generate(system, contents, false))
        if (command.isBlank()) throw GeminiException("Gemini returned an empty command.")
        return command
    }

    // ---------- bounded agent loop: plan -> exec -> observe -> next ----------

    suspend fun runAgent(
        goal: String,
        maxSteps: Int,
        skillContext: String,
        sftpContext: String = "",
        hostContext: String = "",
        handle: AgentHandle,
        approve: suspend (String) -> Boolean,
        execute: suspend (String) -> ExecResult
    ): String {
        var system = AGENT_SYSTEM
        if (hostContext.isNotBlank()) {
            system += "\n\n[Target Host]\n" + hostContext.take(1000)
        }
        if (sftpContext.isNotBlank()) {
            system += "\n\n[SFTP Snapshot]\n" + sftpContext.take(4000)
        }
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
            val reply = try {
                generate(system, contents, true)
            } catch (e: GeminiException) {
                if (e.message?.contains("empty answer", ignoreCase = true) == true ||
                    e.message?.contains("no answer", ignoreCase = true) == true
                ) {
                    LogBus.system("Empty model response on step $step; retrying with explicit JSON nudge…")
                    contents.put(
                        turn(
                            "user",
                            "Your previous reply was empty. Reply with a valid JSON object: {\"thought\": \"...\", \"command\": \"...\", \"done\": false, \"summary\": \"\"}."
                        )
                    )
                    try {
                        generate(system, contents, true)
                    } catch (e2: GeminiException) {
                        val fallback = "Agent received repeated empty responses after step ${step - 1}."
                        LogBus.error("$fallback (${e2.message})")
                        return fallback
                    }
                } else {
                    throw e
                }
            }
            contents.put(turn("model", reply))
            val plan = parseStep(reply)

            if (plan.thought.isNotBlank()) LogBus.agent("Plan: ${plan.thought}")
            if (plan.done) {
                val summary = if (plan.summary.isBlank()) "Finished." else plan.summary
                LogBus.ok("Agent finished: $summary")
                return summary
            }
            if (plan.command.isBlank()) {
                if (step < maxSteps) {
                    LogBus.system("Agent returned no command; asking for next action or summary…")
                    contents.put(
                        turn(
                            "user",
                            "No command was provided. Either provide one non-interactive bash command in \"command\" or set \"done\": true with a \"summary\"."
                        )
                    )
                    continue
                }
                val summary = if (plan.summary.isBlank()) "Finished with no further commands." else plan.summary
                LogBus.ok("Agent finished: $summary")
                return summary
            }

            val command = plan.command
            LogBus.agent("Next command: $command")
            if (handle.stopRequested) {
                LogBus.system("Agent stopped.")
                return "Stopped by user."
            }
            val riskReason = isRiskyNetworkOrGitCommand(command)
            val approved = if (riskReason != null) {
                LogBus.system("Guardrail: $riskReason requires explicit approval.")
                approve("[GUARDRAIL: $riskReason]\n$command")
            } else {
                approve(command)
            }
            if (!approved) {
                LogBus.system("Command skipped. Asking the agent for another approach.")
                contents.put(turn("user", "The user declined to run that command (network download or git remote mutation). Propose a local/offline alternative, or finish."))
                continue
            }

            val result = execute(command)
            val code = if (result.exitCode == null) "unknown" else result.exitCode.toString()
            val output = if (result.output.length > MAX_OBSERVATION_CHARS) {
                "[earlier output omitted]\n" + result.output.takeLast(MAX_OBSERVATION_CHARS)
            } else {
                result.output
            }
            val hint = when {
                result.exitCode == 127 || output.contains("not found", ignoreCase = true) ->
                    "Hint: command/tool missing. Probe alternatives (command -v, PATH, equivalent CLI, or python3) and continue."
                output.contains("permission denied", ignoreCase = true) || output.contains("operation not permitted", ignoreCase = true) ->
                    "Hint: permission denied. Inspect permissions/id, try a read-only/alternate path or sudo if appropriate, and continue."
                result.exitCode != null && result.exitCode != 0 ->
                    "Hint: non-zero exit ($code). Diagnose and try a fallback approach before finishing."
                else -> ""
            }
            val obsText = buildString {
                append("Command: ").append(command)
                append("\nExit code: ").append(code)
                append("\nOutput:\n").append(output)
                if (hint.isNotEmpty()) append("\n").append(hint)
                append("\n\nContinue. Reply with the JSON object only.")
            }
            contents.put(turn("user", obsText))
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

    private suspend fun generate(system: String?, contents: JSONArray, json: Boolean): String =
        withContext(Dispatchers.IO) {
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
            val payload = body.toString()

            val primary = currentModel()
            val candidates = buildList {
                add(primary)
                for (fb in FALLBACK_MODELS) {
                    if (fb != primary && !contains(fb)) add(fb)
                }
            }

            var lastError: GeminiException? = null
            for ((modelIdx, model) in candidates.withIndex()) {
                val url = "https://generativelanguage.googleapis.com/v1beta/models/" + Uri.encode(model) + ":generateContent"
                for (attempt in 1..MAX_RETRIES_PER_MODEL) {
                    val res = try {
                        Http.call("POST", url, mapOf("x-goog-api-key" to key), payload)
                    } catch (e: IOException) {
                        lastError = GeminiException("Network error talking to Gemini ($model): ${e.message}")
                        if (attempt < MAX_RETRIES_PER_MODEL) {
                            val backoffMs = 800L * (1L shl (attempt - 1))
                            LogBus.system("Gemini network error on $model (attempt $attempt/$MAX_RETRIES_PER_MODEL), retrying in ${backoffMs}ms…")
                            delay(backoffMs)
                            continue
                        }
                        break
                    }

                    if (res.ok) {
                        if (modelIdx > 0) {
                            LogBus.system("Gemini recovered using fallback model $model.")
                        }
                        return@withContext extractText(res.body)
                    }

                    val retryable = res.code == 429 || res.code in 500..599
                    lastError = GeminiException(describeHttp(res.code, res.body, model))
                    if (retryable && attempt < MAX_RETRIES_PER_MODEL) {
                        val backoffMs = 1200L * (1L shl (attempt - 1))
                        LogBus.system("Gemini HTTP ${res.code} on $model (attempt $attempt/$MAX_RETRIES_PER_MODEL), retrying in ${backoffMs}ms…")
                        delay(backoffMs)
                        continue
                    }
                    break
                }
                if (modelIdx < candidates.lastIndex) {
                    LogBus.system("Switching Gemini model from $model to ${candidates[modelIdx + 1]}…")
                }
            }

            throw lastError ?: GeminiException("Gemini request failed.")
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

    private fun describeHttp(code: Int, body: String, model: String = currentModel()): String {
        val detail = Http.errorText(body)
        return when (code) {
            400 -> if (detail.contains("API key", ignoreCase = true)) "Gemini rejected the API key." else "Gemini rejected the request: $detail"
            401, 403 -> "Gemini refused access (HTTP $code). Check the API key and that the API is enabled."
            404 -> "Model \"$model\" was not found for this key. Refresh the model list in Settings."
            429 -> "Gemini rate limit reached (HTTP 429) on $model."
            503 -> "Gemini overloaded/unavailable (HTTP 503) on $model."
            in 500..599 -> "Gemini temporary error (HTTP $code) on $model."
            else -> "Gemini error HTTP $code: $detail"
        }
    }
}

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

data class KnowledgeAction(
    val type: String, // "save_skill" | "save_library" | "push_host_to_git" | "pull_git_to_host"
    val name: String,
    val remotePath: String = "",
    val content: String = ""
)

data class AgentStep(
    val thought: String,
    val command: String,
    val done: Boolean,
    val summary: String,
    val kbAction: KnowledgeAction? = null
)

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
internal fun destructiveCommandReason(command: String): String? {
    val low = command.lowercase()
    if (Regex("""\b(rm|rmdir|dd|mkfs|fdisk|parted|wipefs|shutdown|reboot|poweroff|halt|systemctl\s+(stop|restart|reload|disable|mask)|service\s+\S+\s+(stop|restart|reload)|pkill|killall|chmod\s+(-r\s+)?777|chown\s+-r|truncate|shred)\b""").containsMatchIn(low)) {
        return "Destructive or system-state change"
    }
    return null
}

internal fun commandApprovalReason(command: String, allowedRepo: String = "", relaxedGuardrails: Boolean = false): String? {
    destructiveCommandReason(command)?.let { return it }
    if (relaxedGuardrails) return null
    isRiskyNetworkOrGitCommand(command, allowedRepo)?.let { return "Guardrail: $it" }
    val low = command.lowercase()
    if (Regex("""\bsudo\b""").containsMatchIn(low)) return "Privileged execution (sudo)"
    if (Regex("""(^|[;&|]\s*)(>|>>)\s*/(etc|boot|usr|var|sys|proc|dev)/""").containsMatchIn(low) ||
        Regex("""\b(tee|sed\s+-i|perl\s+-pi|python3?\s+-c.*open\()""").containsMatchIn(low)) {
        return "File or config mutation"
    }
    return null
}

internal fun isRiskyNetworkOrGitCommand(command: String, allowedRepo: String = ""): String? {
    val low = command.lowercase()
    val repoSlug = allowedRepo.trim().trim('/').lowercase()
    val gitMut = Regex("""\bgit\s+(push|pull|fetch|clone)\b""").containsMatchIn(low)
    if (gitMut) {
        val matchesSelectedRepo = repoSlug.isNotEmpty() && (
            low.contains("github.com/$repoSlug") ||
            low.contains("github.com:$repoSlug") ||
            low.contains("origin")
        )
        if (!matchesSelectedRepo) return "Git remote operation (push/pull/fetch/clone)"
    }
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
    Every reply MUST be a single JSON object and nothing else, with these keys:
    {"thought": "short plan for this step", "command": "ONE non-interactive bash command, or empty if doing a kb_action or done", "done": false, "summary": "", "kb_action": null}
    Optional "kb_action" lets you maintain the Git knowledge base (skills/, library/, env/) directly:
    - List available skills, Git library items, and local toolbox snippets: {"type": "list_library", "name": "all"}
    - Read a skill, Git library item, or local toolbox snippet: {"type": "read_library", "name": "disk-check.sh"}
    - Save/update a skill: {"type": "save_skill", "name": "kebab-name.md", "content": "..."}
    - Save/update a script or snippet: {"type": "save_library", "name": "script.sh", "content": "..."}
    - Push a remote host file into Git library: {"type": "push_host_to_git", "name": "script.sh", "remote_path": "/opt/app/script.sh"}
    - Deploy a Git library script/skill onto the host: {"type": "pull_git_to_host", "name": "script.sh", "remote_path": "/opt/app/script.sh"}
    Rules:
    - One command per step. Commands must be non-interactive (no editors, pagers or prompts; use -y or --no-pager where needed).
    - Prefer read-only inspection first. Never run destructive commands (rm -rf, mkfs, dd, shutdown, reboot, overwriting configuration) unless the goal explicitly requires it.
    - After each command you receive its exit code and output. Use them to decide the next step.
    - Non-zero exit codes, missing commands/tools (127), permission denied, or missing paths are NORMAL observations, NOT reasons to quit. Adapt and try fallbacks:
      * Missing command/tool: check `command -v` / `which`, try equivalents (e.g. `ss` vs `netstat`, `ip` vs `ifconfig`, `rg`/`grep`, `python3`, `journalctl` vs `/var/log`), or inspect available binaries in `PATH`.
* Permission denied: check `id`, file ownership/permissions, read-only mounts, or use `sudo -A` (never `sudo -n` or `sudo -S`) when askpass is enabled or non-privileged alternatives. NEVER echo a user-supplied password into any command, NEVER guess passwords, NEVER run `echo ... | sudo -S`, NEVER inspect `~/.env`, `~/.netrc`, `~/.git-credentials`, `~/.bash_history`, or `~/.ssh` for credentials. If `sudo -A` or `sudo -n` fails due to missing auth, stop and ask the user.
      * Missing file/service: check parent dirs, alternate paths, or service managers before concluding.
    - Network downloads & git remote mutations (`git push`, `git pull`, `git fetch`, `git clone`, `curl`/`wget` to external hosts, `pip`/`npm`/`apt` installs) REQUIRE explicit user approval via the normal command flow — never bypass or auto-skip them.
    - Seamless GitHub KB & repo usage: you may consult, read, write, archive, or sync skills/library/env inside the configured GitHub repository via `kb_action` whenever helpful, without waiting for extra permission beyond the normal command approval flow.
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

    // ---------- AI-assisted script / snippet / skill authoring ----------

    suspend fun draftOrRefineArtifact(
        kind: String, // "snippet", "script", or "skill"
        name: String,
        goal: String,
        existingContent: String,
        hostContext: String = "",
        skillContext: String = ""
    ): String {
        val system = """
            You are an expert Linux/DevOps assistant embedded inside SSH Deck.
            The user wants to create or refine a reusable $kind named "${name.ifBlank { "untitled" }}".
            Rules:
            - Output ONLY the final $kind body (no markdown code fences around the whole reply, no chatter).
            - For "script" or "snippet": write clean, safe, non-interactive bash/shell code with brief inline comments where helpful.
            - For "skill": write a crisp, actionable Markdown playbook (title, when to use, step-by-step commands, gotchas/fallbacks) that an autonomous SSH agent can follow directly.
            - Respect the target host context when provided.
        """.trimIndent()
        val prompt = buildString {
            append("Goal / instruction: ").append(goal.ifBlank { "Improve and harden this $kind." }).append("\n")
            if (hostContext.isNotBlank()) append("Target host: ").append(hostContext).append("\n")
            if (skillContext.isNotBlank()) append("Related skills:\n").append(skillContext.take(2500)).append("\n")
            if (existingContent.isNotBlank()) {
                append("\nCurrent content:\n").append(existingContent)
            }
        }
        val contents = JSONArray().put(turn("user", prompt))
        val out = stripFences(generate(system, contents, false))
        if (out.isBlank()) throw GeminiException("Gemini returned an empty $kind.")
        return out
    }

    data class SkillProposal(val shouldCreate: Boolean, val filename: String, val content: String, val reason: String)

    data class SkillPruneCandidate(
        val filename: String,
        val action: String, // "archive" | "merge" | "keep"
        val reason: String
    )

    
data class ToolboxProposal(
    val shouldCreate: Boolean,
    val kind: String, // "script" | "snippet"
    val filename: String,
    val reason: String,
    val content: String
)

data class ToolboxPruneCandidate(
    val filename: String,
    val action: String, // "archive" | "merge" | "keep"
    val reason: String
)

data class ToolboxCycleAudit(
    val proposal: ToolboxProposal?,
    val pruneCandidates: List<ToolboxPruneCandidate>
)

data class SkillCycleAudit(
        val proposal: SkillProposal?,
        val pruneCandidates: List<SkillPruneCandidate>
    )

    /**
     * Called after an agent run finishes in >= threshold steps.
     * Evaluates whether the completed workflow is reusable enough to save as a new Markdown skill.
     */
    suspend fun evaluateNewSkill(
        goal: String,
        stepsTaken: Int,
        summary: String,
        transcript: String,
        existingSkillNames: List<String>,
        hostContext: String = ""
    ): SkillProposal {
        val system = """
            You review a completed multi-step SSH agent session and decide whether it warrants saving a reusable Markdown skill to GitHub.
            Reply ONLY with a single JSON object:
            {"shouldCreate": true, "filename": "short-kebab-case.md", "reason": "one sentence why", "content": "# Title\n..."}
            Rules:
            - Only set shouldCreate=true if the task required non-obvious steps, fallbacks, or a repeatable procedure not already covered by existing skills.
            - Keep content concise, actionable, and host-agnostic where possible.
            - If not worth saving, set shouldCreate=false and leave filename/content empty.
        """.trimIndent()
        val prompt = buildString {
            append("Goal: ").append(goal).append("\n")
            append("Steps taken: ").append(stepsTaken).append("\n")
            append("Summary: ").append(summary).append("\n")
            if (hostContext.isNotBlank()) append("Host: ").append(hostContext).append("\n")
            if (existingSkillNames.isNotEmpty()) {
                append("Existing skills: ").append(existingSkillNames.joinToString(", ")).append("\n")
            }
            append("\nSession trace (truncated):\n").append(transcript.takeLast(5000))
        }
        val contents = JSONArray().put(turn("user", prompt))
        val reply = generate(system, contents, true)
        val cleaned = stripFences(reply)
        val obj = try {
            JSONObject(cleaned)
        } catch (_: Exception) {
            val s = cleaned.indexOf('{')
            val e = cleaned.lastIndexOf('}')
            if (s >= 0 && e > s) JSONObject(cleaned.substring(s, e + 1)) else null
        } ?: return SkillProposal(false, "", "", "Could not parse skill evaluation.")
        return SkillProposal(
            shouldCreate = obj.optBoolean("shouldCreate", false),
            filename = obj.optString("filename", "").trim(),
            content = obj.optString("content", "").trim(),
            reason = obj.optString("reason", "").trim()
        )
    }


    /**
     * Unified post-task skill lifecycle audit:
     * - Decides whether to create a new skill (deduplicated against existing/archived names)
     * - Flags stale, broken, or redundant skills as archive/merge/keep candidates
     */
    suspend fun evaluateSkillCycle(
        goal: String,
        stepsTaken: Int,
        summary: String,
        transcript: String,
        existingSkillNames: List<String>,
        hostContext: String = ""
    ): SkillCycleAudit {
        val system = """
            You manage the Markdown skill library for an SSH operations agent.
            Review the completed multi-step session and return ONLY a single JSON object:
            {
              "proposal": {"shouldCreate": false, "filename": "", "reason": "", "content": ""},
              "pruneCandidates": [
                {"filename": "old-skill.md", "action": "archive", "reason": "one sentence why"}
              ]
            }
            Rules:
            - Only set proposal.shouldCreate=true if the workflow is genuinely reusable and NOT already covered by existing skills.
            - Prefer merging/updating or archiving over creating near-duplicates.
            - action must be one of "archive", "merge", or "keep". Only include skills in pruneCandidates if there is a clear reason (broken commands, superseded, or duplicate).
            - Consider hostContext so host-specific skills aren't falsely flagged for archiving just because a different host lacked a tool.
        """.trimIndent()
        val prompt = buildString {
            append("Goal: ").append(goal).append("\n")
            append("Steps taken: ").append(stepsTaken).append("\n")
            append("Summary: ").append(summary).append("\n")
            if (hostContext.isNotBlank()) append("Host: ").append(hostContext).append("\n")
            if (existingSkillNames.isNotEmpty()) {
                append("Existing skills: ").append(existingSkillNames.joinToString(", ")).append("\n")
            }
            append("\nSession trace (truncated):\n").append(transcript.takeLast(5000))
        }
        val contents = JSONArray().put(turn("user", prompt))
        val reply = generate(system, contents, true)
        val cleaned = stripFences(reply)
        val obj = try {
            JSONObject(cleaned)
        } catch (_: Exception) {
            val s = cleaned.indexOf('{')
            val e = cleaned.lastIndexOf('}')
            if (s >= 0 && e > s) JSONObject(cleaned.substring(s, e + 1)) else null
        } ?: return SkillCycleAudit(null, emptyList())

        val propObj = obj.optJSONObject("proposal")
        val proposal = if (propObj != null && propObj.optBoolean("shouldCreate", false)) {
            SkillProposal(
                shouldCreate = true,
                filename = propObj.optString("filename", "").trim(),
                content = propObj.optString("content", "").trim(),
                reason = propObj.optString("reason", "").trim()
            )
        } else null

        val prunes = mutableListOf<SkillPruneCandidate>()
        val arr = obj.optJSONArray("pruneCandidates")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val fn = item.optString("filename", "").trim()
                val act = item.optString("action", "keep").trim().lowercase()
                val reason = item.optString("reason", "").trim()
                if (fn.isNotBlank() && act in setOf("archive", "merge")) {
                    prunes.add(SkillPruneCandidate(fn, act, reason))
                }
            }
        }
        return SkillCycleAudit(proposal, prunes)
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
        execute: suspend (String) -> ExecResult,
        onComplete: ((stepsTaken: Int, transcript: String) -> Unit)? = null,
        skillLookup: (suspend (goal: String, recentTrace: String) -> String)? = null,
        onKnowledgeAction: (suspend (KnowledgeAction) -> String)? = null,
        onSkillCheckCount: ((hits: Int) -> Unit)? = null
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
        var skillCheckHits = 0
        while (step < maxSteps) {
            if (handle.stopRequested) {
                LogBus.system("Agent stopped.")
                return "Stopped by user."
            }
            step++
            val checkInterval = vault.skillCheckInterval.coerceAtLeast(1)
            if (step > 0 && step % checkInterval == 0 && skillLookup != null) {
                val extraSkills = try {
                    skillLookup(goal, contents.toString().takeLast(2000))
                } catch (_: Exception) { "" }
                if (extraSkills.isNotBlank()) {
                    skillCheckHits += 1
                    LogBus.system("Step $step: periodic skill check (hit #$skillCheckHits) — consulting skills library for additional playbooks…")
                    contents.put(
                        turn(
                            "user",
                            "[Skill Check at step $step — still unresolved]\nRelevant skills found:\n$extraSkills\nUse these playbooks to adapt your next command."
                        )
                    )
                }
            }
            LogBus.agent("Step $step/$maxSteps: asking ${currentModel()}…")
            val reply = try {
                generate(system, contents, true)
            } catch (e: GeminiException) {
                val isEmpty = e.message?.contains("empty answer", ignoreCase = true) == true ||
                    e.message?.contains("no answer", ignoreCase = true) == true
                if (isEmpty) {
                    LogBus.system("Empty model response on step $step; retrying with explicit JSON nudge…")
                    contents.put(
                        turn(
                            "user",
                            "Your previous reply was empty. Reply with a valid JSON object: {\"thought\": \"...\", \"command\": \"...\", \"done\": false, \"summary\": \"...\"}."
                        )
                    )
                    try {
                        generate(system, contents, true)
                    } catch (_: GeminiException) {
                        LogBus.system("Retry still empty on step $step; trying plain-text JSON fallback…")
                        try {
                            generate(system, contents, false)
                        } catch (e3: GeminiException) {
                            val fallback = "Agent received repeated empty responses after step ${step - 1}."
                            LogBus.error("$fallback (${e3.message})")
                            return fallback
                        }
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
                onSkillCheckCount?.invoke(skillCheckHits)
                    onComplete?.invoke(step, contents.toString())
                return summary
            }
            if (plan.kbAction != null && onKnowledgeAction != null) {
                LogBus.agent("KB action: ${plan.kbAction.type} -> ${plan.kbAction.name}")
                val kbResult = try {
                    onKnowledgeAction(plan.kbAction)
                } catch (e: Exception) {
                    "KB action failed: ${e.message}"
                }
                LogBus.system(kbResult)
                contents.put(turn("user", "Knowledge base action result:\\n$kbResult\\n\\nContinue. Reply with the JSON object only."))
                continue
            }
            if (plan.command.isBlank()) {
                if (step < maxSteps) {
                    LogBus.system("Agent returned no command; asking for next action or summary…")
                    contents.put(
                        turn(
                            "user",
                            "No command was provided. Either provide one non-interactive bash command in \"command\", a \"kb_action\", or set \"done\": true with a \"summary\"."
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
            val approvalReason = commandApprovalReason(command, vault.skillRepo, vault.relaxedGuardrails)
            val approved = if (vault.confirmSteps) {
                if (approvalReason != null) {
                    LogBus.system("$approvalReason requires approval.")
                    approve("[$approvalReason]\n$command")
                } else {
                    approve(command)
                }
            } else if (approvalReason != null) {
                LogBus.system("$approvalReason requires approval.")
                approve("[$approvalReason]\n$command")
            } else {
                true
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
        val kbObj = obj.optJSONObject("kb_action")
        val kbAction = if (kbObj != null) {
            val t = kbObj.optString("type", "").trim()
            val n = kbObj.optString("name", "").trim()
            if (t.isNotEmpty() && n.isNotEmpty()) {
                KnowledgeAction(
                    type = t,
                    name = n,
                    remotePath = kbObj.optString("remote_path", "").trim(),
                    content = kbObj.optString("content", "")
                )
            } else null
        } else null
        val thought = obj.optString("thought", "")
        if (command.isBlank() && thought.trimStart().startsWith("{") && thought.contains("\"command\"")) {
            val inner = try { JSONObject(stripFences(thought)) } catch (_: Exception) { null }
            if (inner != null) {
                val innerCmd = inner.optString("command", "").trim()
                if (innerCmd.isNotBlank()) {
                    return AgentStep(
                        inner.optString("thought", thought),
                        innerCmd,
                        inner.optBoolean("done", false),
                        inner.optString("summary", ""),
                        kbAction
                    )
                }
            }
        }
        return AgentStep(
            thought,
            command,
            obj.optBoolean("done", false),
            obj.optString("summary", ""),
            kbAction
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

    /**
     * Post-task toolbox audit for reusable scripts (.sh) and snippets (.txt):
     * - Evaluates whether commands from the run should become a reusable script/snippet
     * - Flags stale or duplicate library items for archive/merge
     */
    suspend fun evaluateToolboxCycle(
        goal: String,
        stepsTaken: Int,
        summary: String,
        transcript: String,
        existingLibraryNames: List<String>,
        hostContext: String = ""
    ): ToolboxCycleAudit {
        val system = """
            You manage the reusable scripts (.sh) and command snippets (.txt) toolbox for an SSH operations agent.
            Review the completed session and return ONLY a single JSON object:
            {
              "proposal": {"shouldCreate": false, "kind": "script", "filename": "", "reason": "", "content": ""},
              "pruneCandidates": [
                {"filename": "old-tool.sh", "action": "archive", "reason": "superseded or duplicate"}
              ]
            }
            Rules:
            - Only set shouldCreate=true if the run used reusable commands/pipelines worth keeping in the toolbox.
            - NEVER include secrets, passwords, tokens, or API keys in content.
            - Use kebab-case filenames ending in .sh (for scripts) or .txt (for snippets).
        """.trimIndent()
        val user = buildString {
            appendLine("Goal: $goal")
            appendLine("Steps taken: $stepsTaken")
            appendLine("Summary: $summary")
            if (hostContext.isNotBlank()) appendLine("Host: ${hostContext.take(400)}")
            appendLine("Existing library items: ${existingLibraryNames.joinToString(", ").ifBlank { "(none)" }}")
            appendLine("Session transcript tail:")
            appendLine(transcript.takeLast(3000))
        }
        val raw = generate(system, JSONArray().put(turn("user", user)), true)
        val obj = try { JSONObject(stripFences(raw)) } catch (_: Exception) { return ToolboxCycleAudit(null, emptyList()) }
        val pObj = obj.optJSONObject("proposal")
        val proposal = if (pObj != null && pObj.optBoolean("shouldCreate", false)) {
            val fn = pObj.optString("filename", "").trim()
            val body = pObj.optString("content", "")
            val kind = pObj.optString("kind", "script").trim().lowercase().let { if (it == "snippet") "snippet" else "script" }
            if (fn.isNotEmpty() && body.isNotBlank()) {
                ToolboxProposal(true, kind, fn, pObj.optString("reason", ""), body)
            } else null
        } else null
        val pruneArr = obj.optJSONArray("pruneCandidates")
        val pruneList = mutableListOf<ToolboxPruneCandidate>()
        if (pruneArr != null) {
            for (i in 0 until pruneArr.length()) {
                val item = pruneArr.optJSONObject(i) ?: continue
                val fn = item.optString("filename", "").trim()
                val act = item.optString("action", "keep").trim().lowercase()
                if (fn.isNotEmpty() && (act == "archive" || act == "merge")) {
                    pruneList.add(ToolboxPruneCandidate(fn, act, item.optString("reason", "")))
                }
            }
        }
        return ToolboxCycleAudit(proposal, pruneList)
    }

}

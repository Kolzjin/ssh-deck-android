package com.vibed.sshdeck

import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class Skill(val name: String, val path: String, val sha: String)

/**
 * Skills are small markdown / text files in a GitHub folder. They can be listed, read and created (GitHub Contents API),
 * and the ones that match a prompt are handed to the AI Command / Agent Loop as extra context.
 */
class GitHubSkillSync(private val vault: CredentialVault) {

    private val contentCache = HashMap<String, String>() // blob sha -> text
    private val gitSyncMutex = Mutex()
    private var listCache: List<Skill> = emptyList()
    private var listFetchedAt: Long = 0L

    private val repoPattern = Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+\$")
    private val wordPattern = Regex("[a-z0-9]{3,}")

    private fun repo(): String = vault.skillRepo.trim().trim('/')

    enum class RepoArea(val dirName: String) {
        SKILLS("skills"),
        ARCHIVE("archive"),
        ENV("env"),
        LIBRARY("library")
    }

    private fun folder(): String = vault.skillFolder.trim().trim('/')

    fun areaPath(area: RepoArea): String {
        val base = folder()
        return if (base.isEmpty()) area.dirName else "$base/${area.dirName}"
    }

    private fun envFolder(): String = areaPath(RepoArea.ENV)
    private fun libraryFolder(): String = areaPath(RepoArea.LIBRARY)
    private fun archiveFolder(): String = areaPath(RepoArea.ARCHIVE)

    fun isReservedPath(path: String): Boolean {
        val norm = path.trim('/').lowercase()
        val reservedPrefixes = RepoArea.entries
            .filter { it != RepoArea.SKILLS }
            .map { area -> areaPath(area).trim('/').lowercase() }
            .filter { it.isNotEmpty() }
        return reservedPrefixes.any { prefix ->
            norm == prefix || norm.startsWith("$prefix/") || norm.contains("/${prefix}/")
        }
    }

    private fun isReservedEntryName(name: String): Boolean {
        val low = name.trim('/').lowercase()
        return low == "archive" || low == "env" || low == "library"
    }

    fun isConfigured(): Boolean = repoPattern.matches(repo())

    private fun headers(raw: Boolean): Map<String, String> {
        val h = HashMap<String, String>()
        h["Accept"] = if (raw) "application/vnd.github.raw+json" else "application/vnd.github+json"
        h["X-GitHub-Api-Version"] = "2022-11-28"
        val pat = vault.githubPat
        if (pat.isNotBlank()) h["Authorization"] = "Bearer $pat"
        return h
    }

    private fun contentsUrl(path: String): String {
        val encoded = path.split("/").filter { it.isNotEmpty() }.joinToString("/") { Uri.encode(it) }
        return "https://api.github.com/repos/" + repo() + "/contents/" + encoded
    }

    suspend fun list(force: Boolean = false): List<Skill> {
        if (!isConfigured()) throw IOException("Set the skill repo as owner/repo in Settings.")
        val now = System.currentTimeMillis()
        if (!force && listCache.isNotEmpty() && now - listFetchedAt < 60_000L) return listCache
        val targetFolder = folder()
        val res = Http.call("GET", contentsUrl(targetFolder), headers(false))
        if (res.code == 404) throw IOException("Folder \"$targetFolder\" not found in ${repo()} (or the token cannot see that repo).")
        if (res.code == 401) throw IOException("GitHub rejected the token.")
        if (!res.ok) throw IOException("GitHub HTTP ${res.code}: ${Http.errorText(res.body)}")
        val arr = try {
            JSONArray(res.body)
        } catch (e: Exception) {
            throw IOException("\"$targetFolder\" is a file, not a folder.")
        }
        val out = ArrayList<Skill>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val name = o.optString("name")
            if (o.optString("type") == "file" && (name.endsWith(".md") || name.endsWith(".txt"))) {
                out.add(Skill(name, o.optString("path"), o.optString("sha")))
            }
        }
        out.sortBy { it.name.lowercase() }
        listCache = out
        listFetchedAt = now
        return out
    }

    suspend fun listArea(area: RepoArea): List<Skill> {
        if (!isConfigured()) throw IOException("Set the skill repo as owner/repo in Settings.")
        val target = areaPath(area)
        val res = Http.call("GET", contentsUrl(target), headers(false))
        if (res.code == 404) return emptyList()
        if (!res.ok) throw IOException("GitHub HTTP ${res.code}: ${Http.errorText(res.body)}")
        val arr = try { JSONArray(res.body) } catch (_: Exception) { return emptyList() }
        val out = ArrayList<Skill>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val name = o.optString("name")
            if (o.optString("type") == "file" && (name.endsWith(".md") || name.endsWith(".txt") || name.endsWith(".sh"))) {
                out.add(Skill(name, o.optString("path"), o.optString("sha")))
            }
        }
        out.sortBy { it.name.lowercase() }
        return out
    }

    suspend fun read(skill: Skill): String {
        val cached = contentCache[skill.sha]
        if (cached != null) return cached
        val res = Http.call("GET", contentsUrl(skill.path), headers(true))
        if (!res.ok) throw IOException("Could not read ${skill.name}: HTTP ${res.code}")
        contentCache[skill.sha] = res.body
        return res.body
    }

    /** Creates the skill file, or updates it when the name already exists. Needs a token with contents:write. */
    suspend fun create(name: String, content: String): Skill {
        if (!isConfigured()) throw IOException("Set the skill repo as owner/repo in Settings.")
        if (vault.githubPat.isBlank()) throw IOException("A GitHub token with contents:write is needed to create skills.")
        if (content.isBlank()) throw IOException("The scratchpad is empty: nothing to save as a skill.")
        val file = safeFileName(name)
        val path = if (folder().isEmpty()) file else folder() + "/" + file

        var sha = ""
        val existing = Http.call("GET", contentsUrl(path), headers(false))
        if (existing.ok) {
            sha = try {
                JSONObject(existing.body).optString("sha", "")
            } catch (e: Exception) {
                ""
            }
        }
        val body = JSONObject()
        body.put("message", "Add skill $file from SSH Deck")
        body.put("content", Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
        if (sha.isNotEmpty()) body.put("sha", sha)

        val res = Http.call("PUT", contentsUrl(path), headers(false), body.toString())
        if (!res.ok) throw IOException("GitHub refused the write (HTTP ${res.code}): ${Http.errorText(res.body)}")
        listFetchedAt = 0L
        val newSha = try {
            JSONObject(res.body).getJSONObject("content").optString("sha", "")
        } catch (e: Exception) {
            ""
        }
        if (newSha.isNotEmpty()) contentCache[newSha] = content
        return Skill(file, path, newSha)
    }

    /** Deletes a skill file from the dedicated skills repo using its blob SHA. */
    suspend fun delete(skill: Skill) {
        if (!isConfigured()) throw IOException("Set the skill repo as owner/repo in Settings.")
        if (vault.githubPat.isBlank()) throw IOException("A GitHub token with contents:write is needed to delete skills.")
        val body = JSONObject()
        body.put("message", "Prune skill ${skill.name} from SSH Deck")
        body.put("sha", skill.sha)
        val res = Http.call("DELETE", contentsUrl(skill.path), headers(false), body.toString())
        if (!res.ok) throw IOException("GitHub refused delete (HTTP ${res.code}): ${Http.errorText(res.body)}")
        contentCache.remove(skill.sha)
        listFetchedAt = 0L
    }

    /** Moves a skill into <folder>/archive/<name> and deletes the original so consult() no longer matches it. */
    suspend fun archiveAndDelete(skill: Skill, content: String): Skill {
        val rel = if (skill.path.startsWith(folder() + "/")) skill.path.removePrefix(folder() + "/") else skill.name
        val cleanRel = rel.removePrefix("archive/")
        val archived = putAtPath(
            "${archiveFolder()}/${safeFileName(cleanRel)}",
            content,
            "Archive skill ${skill.name} from SSH Deck"
        )
        delete(skill)
        return archived
    }

    /** Returns the text of the best-matching skills (or an empty string) to append to a prompt. */
    suspend fun consult(prompt: String, maxSkills: Int = 3, maxChars: Int = 6000): String {
        if (!isConfigured()) return ""
        val skills: List<Skill> = try {
            list()
        } catch (e: Exception) {
            LogBus.error("Skills unavailable: ${e.message}")
            return ""
        }
        val promptWords = wordPattern.findAll(prompt.lowercase()).map { it.value }.toSet()
        if (promptWords.isEmpty()) return ""

        val activeSkills = skills.filterNot { isReservedPath(it.path) || isReservedEntryName(it.name) }
        if (activeSkills.isEmpty()) return ""

        val ranked = activeSkills.map { skill ->
            val nameWords = wordPattern.findAll(skill.name.lowercase()).map { it.value }.toSet()
            var score = nameWords.count { promptWords.contains(it) } * 3
            val cached = contentCache[skill.sha]
            if (cached != null) {
                val head = cached.lowercase().take(600)
                score += promptWords.count { head.contains(it) }
            }
            Pair(skill, score)
        }.filter { it.second > 0 }.sortedByDescending { it.second }.take(maxSkills)
        if (ranked.isEmpty()) return ""

        val text = StringBuilder()
        val used = ArrayList<String>()
        for (entry in ranked) {
            val skill = entry.first
            val body: String = try {
                read(skill)
            } catch (e: Exception) {
                LogBus.error("Could not read skill ${skill.name}: ${e.message}")
                continue
            }
            text.append("### Skill: ").append(skill.name).append('\n')
            text.append(body.trim().take(maxChars)).append("\n\n")
            used.add(skill.name)
            if (text.length >= maxChars) break
        }
        if (used.isNotEmpty()) LogBus.system("Using skills: " + used.joinToString(", "))
        return text.toString().take(maxChars * 2)
    }

    private suspend fun putAtPath(path: String, content: String, commitMsg: String): Skill {
        if (!isConfigured()) throw IOException("Set the skill repo as owner/repo in Settings.")
        if (vault.githubPat.isBlank()) throw IOException("A GitHub token with contents:write is needed.")
        val cleanPath = path.trim('/')
        var sha = ""
        val existing = Http.call("GET", contentsUrl(cleanPath), headers(false))
        if (existing.ok) {
            sha = try {
                JSONObject(existing.body).optString("sha", "")
            } catch (_: Exception) {
                ""
            }
        }
        val body = JSONObject()
        body.put("message", commitMsg)
        body.put("content", Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
        if (sha.isNotEmpty()) body.put("sha", sha)

        var res = Http.call("PUT", contentsUrl(cleanPath), headers(false), body.toString())
        if (res.code == 409 || res.code == 422 || res.code == 429) {
            delay(400L)
            val refreshed = Http.call("GET", contentsUrl(cleanPath), headers(false))
            val retryBody = JSONObject()
            retryBody.put("message", commitMsg)
            retryBody.put("content", Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
            if (refreshed.ok) {
                val freshSha = try { JSONObject(refreshed.body).optString("sha", "") } catch (_: Exception) { "" }
                if (freshSha.isNotEmpty()) retryBody.put("sha", freshSha)
            }
            res = Http.call("PUT", contentsUrl(cleanPath), headers(false), retryBody.toString())
        }
        if (!res.ok) throw IOException("GitHub refused write to $cleanPath (HTTP ${res.code}): ${Http.errorText(res.body)}")
        val newSha = try {
            JSONObject(res.body).getJSONObject("content").optString("sha", "")
        } catch (_: Exception) {
            ""
        }
        val fileName = cleanPath.substringAfterLast('/')
        if (newSha.isNotEmpty()) contentCache[newSha] = content
        return Skill(fileName, cleanPath, newSha)
    }

    suspend fun readHostEnv(hostSlug: String): String {
        if (!isConfigured()) return ""
        val file = safeFileName(hostSlug).removeSuffix(".txt") + ".md"
        val path = envFolder() + "/" + file
        val res = Http.call("GET", contentsUrl(path), headers(true))
        return if (res.ok) res.body else ""
    }

    suspend fun writeHostEnv(hostSlug: String, content: String): Skill {
        val file = safeFileName(hostSlug).removeSuffix(".txt") + ".md"
        val path = envFolder() + "/" + file
        return putAtPath(path, content, "Update env map for $file from SSH Deck")
    }

    suspend fun syncSkillAndEnv(
        targetName: String,
        content: String,
        hostSlug: String,
        buildEnvContent: suspend (previousEnv: String) -> String
    ): Pair<Skill, Skill?> = gitSyncMutex.withLock {
        val savedSkill = create(targetName, content)
        val prevEnv = readHostEnv(hostSlug)
        val nextEnv = buildEnvContent(prevEnv)
        val savedEnv = if (nextEnv.isNotBlank() && nextEnv != prevEnv) {
            writeHostEnv(hostSlug, nextEnv)
        } else {
            null
        }
        savedSkill to savedEnv
    }

    suspend fun writeLibraryItem(name: String, content: String): Skill {
        val file = safeFileName(name)
        val path = libraryFolder() + "/" + file
        return putAtPath(path, content, "Sync library item $file from SSH Deck")
    }


    data class RepoEntry(val name: String, val path: String, val sha: String, val isDir: Boolean)

    suspend fun listPath(path: String = ""): List<RepoEntry> {
        if (!isConfigured()) throw IOException("Set the skill repo as owner/repo in Settings.")
        val clean = path.trim('/')
        val res = Http.call("GET", contentsUrl(clean), headers(false))
        if (res.code == 404) return emptyList()
        if (!res.ok) throw IOException("GitHub HTTP ${res.code}: ${Http.errorText(res.body)}")
        val arr = try { JSONArray(res.body) } catch (_: Exception) { return emptyList() }
        val out = ArrayList<RepoEntry>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val type = o.optString("type")
            val isDir = type == "dir"
            if (isDir || type == "file") {
                out.add(
                    RepoEntry(
                        name = o.optString("name"),
                        path = o.optString("path"),
                        sha = o.optString("sha"),
                        isDir = isDir
                    )
                )
            }
        }
        out.sortWith(compareBy<RepoEntry> { !it.isDir }.thenBy { it.name.lowercase() })
        return out
    }

    suspend fun readPath(path: String): String {
        if (!isConfigured()) throw IOException("Set the skill repo as owner/repo in Settings.")
        val res = Http.call("GET", contentsUrl(path.trim('/')), headers(true))
        if (!res.ok) throw IOException("Could not read $path: HTTP ${res.code}")
        return res.body
    }

    suspend fun deletePath(path: String, sha: String = "", message: String = "Delete from SSH Deck") {
        if (!isConfigured()) throw IOException("Set the skill repo as owner/repo in Settings.")
        if (vault.githubPat.isBlank()) throw IOException("A GitHub token with contents:write is needed to delete.")
        val clean = path.trim('/')
        var targetSha = sha
        if (targetSha.isBlank()) {
            val existing = Http.call("GET", contentsUrl(clean), headers(false))
            if (existing.ok) {
                targetSha = try { JSONObject(existing.body).optString("sha", "") } catch (_: Exception) { "" }
            }
        }
        val body = JSONObject()
        body.put("message", message)
        if (targetSha.isNotEmpty()) body.put("sha", targetSha)
        val res = Http.call("DELETE", contentsUrl(clean), headers(false), body.toString())
        if (!res.ok) throw IOException("GitHub refused delete of $clean (HTTP ${res.code}): ${Http.errorText(res.body)}")
        if (targetSha.isNotEmpty()) contentCache.remove(targetSha)
        listFetchedAt = 0L
    }

    suspend fun writeAreaItem(area: RepoArea, name: String, content: String, defaultExt: String = ".md"): Skill {
        val raw = name.trim().trim('/')
        val areaPrefix = "${area.dirName}/"
        val stripped = if (raw.startsWith(areaPrefix)) raw.removePrefix(areaPrefix) else raw
        val sanitized = safeFileName(stripped)
        val file = if (sanitized.endsWith(".md") || sanitized.endsWith(".txt") || sanitized.endsWith(".sh")) {
            sanitized
        } else {
            "$sanitized$defaultExt"
        }
        val baseArea = areaPath(area).trim('/')
        val path = if (baseArea.endsWith("/${area.dirName}") || baseArea == area.dirName) {
            "$baseArea/$file"
        } else {
            "$baseArea/$file"
        }
        val saved = putAtPath(path, content, "Sync ${area.dirName}/$file from SSH Deck")
        listFetchedAt = 0L
        return saved
    }


    suspend fun readAreaItem(area: RepoArea, name: String): String {
        if (!isConfigured()) return ""
        val cleanName = name.trim().trim('/')
        val path = if (cleanName.startsWith("${area.dirName}/")) {
            val base = folder()
            if (base.isEmpty()) cleanName else "$base/$cleanName"
        } else {
            "${areaPath(area)}/${safeFileName(cleanName)}"
        }
        val res = Http.call("GET", contentsUrl(path), headers(true))
        return if (res.ok) res.body else ""
    }

    suspend fun consultLibrary(prompt: String, maxItems: Int = 3, maxChars: Int = 3000): String {
        if (!isConfigured()) return ""
        val items = try { listArea(RepoArea.LIBRARY) } catch (_: Exception) { emptyList() }
        if (items.isEmpty()) return ""
        val promptWords = wordPattern.findAll(prompt.lowercase()).map { it.value }.toSet()
        if (promptWords.isEmpty()) return ""
        val ranked = items.map { item ->
            val nameWords = wordPattern.findAll(item.name.lowercase()).map { it.value }.toSet()
            val score = nameWords.count { promptWords.contains(it) } * 3
            Pair(item, score)
        }.filter { it.second > 0 }.sortedByDescending { it.second }.take(maxItems)
        if (ranked.isEmpty()) return ""
        val sb = StringBuilder()
        for ((item, _) in ranked) {
            val body = try { readPath(item.path) } catch (_: Exception) { continue }
            sb.append("### Library Item: ").append(item.name).append('\n')
            sb.append(body.trim().take(maxChars)).append("\n\n")
        }
        return sb.toString().take(maxChars * 2)
    }

    suspend fun buildKnowledgeIndex(hostSlug: String = ""): String {
        if (!isConfigured()) return ""
        val sb = StringBuilder()
        val skills = try { list() } catch (_: Exception) { emptyList() }
        val lib = try { listArea(RepoArea.LIBRARY) } catch (_: Exception) { emptyList() }
        val env = try { listArea(RepoArea.ENV) } catch (_: Exception) { emptyList() }
        if (skills.isNotEmpty()) {
            sb.append("skills: ").append(skills.joinToString(", ") { it.name }).append('\n')
        }
        if (lib.isNotEmpty()) {
            sb.append("library: ").append(lib.joinToString(", ") { it.name }).append('\n')
        }
        if (env.isNotEmpty()) {
            sb.append("env: ").append(env.joinToString(", ") { it.name }).append('\n')
        }
        if (hostSlug.isNotBlank()) {
            val envBody = try { readHostEnv(hostSlug) } catch (_: Exception) { "" }
            if (envBody.isNotBlank()) {
                sb.append("[Host Env Map: ").append(hostSlug).append("]\n")
                sb.append(envBody.trim().take(2000)).append("\n")
            }
        }
        return sb.toString().trim()
    }

    private fun safeFileName(name: String): String {
        val parts = name.trim().split("/").filter { it.isNotEmpty() }
        val sanitized = parts.map { part ->
            part.replace(Regex("[^A-Za-z0-9._-]+"), "-").trim('-', '.')
        }.filter { it.isNotEmpty() }
        val joined = if (sanitized.isEmpty()) "skill" else sanitized.joinToString("/")
        return if (joined.endsWith(".md") || joined.endsWith(".txt") || joined.endsWith(".sh")) joined else "$joined.md"
    }

    fun envTargetPath(hostSlug: String): String {
        val clean = hostSlug.trim().lowercase().replace(Regex("[^a-z0-9._-]+"), "-").trim('-')
        val slug = if (clean.isEmpty()) "host" else clean
        return "env/$slug.target.md"
    }

    fun envStatePath(hostSlug: String): String {
        val clean = hostSlug.trim().lowercase().replace(Regex("[^a-z0-9._-]+"), "-").trim('-')
        val slug = if (clean.isEmpty()) "host" else clean
        return "env/$slug.state.md"
    }

    suspend fun readEnvTarget(hostSlug: String): String {
        val p = envTargetPath(hostSlug)
        val body = readPath(p)
        if (body.isNotBlank()) return body
        val slug = hostSlug.trim().lowercase().replace(Regex("[^a-z0-9._-]+"), "-").trim('-').ifEmpty { "host" }
        return readPath("env/$slug.md")
    }

    suspend fun readEnvState(hostSlug: String): String {
        val p = envStatePath(hostSlug)
        val body = readPath(p)
        if (body.isNotBlank()) return body
        val slug = hostSlug.trim().lowercase().replace(Regex("[^a-z0-9._-]+"), "-").trim('-').ifEmpty { "host" }
        return readPath("env/$slug.md")
    }

    suspend fun writeEnvTarget(hostSlug: String, content: String): Skill {
        val slug = hostSlug.trim().lowercase().replace(Regex("[^a-z0-9._-]+"), "-").trim('-').ifEmpty { "host" }
        return writeAreaItem(RepoArea.ENV, "$slug.target", content, ".md")
    }

    suspend fun writeEnvState(hostSlug: String, content: String): Skill {
        val slug = hostSlug.trim().lowercase().replace(Regex("[^a-z0-9._-]+"), "-").trim('-').ifEmpty { "host" }
        return writeAreaItem(RepoArea.ENV, "$slug.state", content, ".md")
    }
}

package com.iqoo.aioperator.memory

import android.content.Context
import com.iqoo.aioperator.security.VaultCrypto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

enum class MemoryCategory(val banglaLabel: String, val badgeCode: String) {
    STANDING_RULE("স্থায়ী নিয়ম", "RULE"),
    CUSTOM_WORKFLOW("ভয়েস শর্টকাট", "WORKFLOW"),
    CORRECTION("সংশোধন", "FIX")
}

data class AgentMemoryItem(
    val id: String = UUID.randomUUID().toString(),
    val category: MemoryCategory,
    val title: String,
    val triggerPhrase: String = "",
    val content: String,
    val enabled: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val macroSteps: List<RecordedMacroStep> = emptyList()
)

class AgentMemoryRepository(context: Context) {
    private val appContext = context.applicationContext
    private val storageFile = File(appContext.filesDir, FILE_NAME)
    private val navHintsFile = File(appContext.filesDir, NAV_HINTS_FILE_NAME)
    private val lock = Any()

    private val _memories = MutableStateFlow<List<AgentMemoryItem>>(emptyList())
    val memories: StateFlow<List<AgentMemoryItem>> = _memories.asStateFlow()

    private val navHintsMap = mutableMapOf<String, MutableList<String>>()

    init {
        _memories.value = loadFromDisk()
        loadNavHints()
    }

    /**
     * Non-destructive append: never alters or removes existing memories.
     */
    fun addMemory(
        category: MemoryCategory,
        title: String,
        content: String,
        triggerPhrase: String = "",
        enabled: Boolean = true,
        macroSteps: List<RecordedMacroStep> = emptyList()
    ): AgentMemoryItem {
        val cleanContent = content.trim()
        val cleanTrigger = triggerPhrase.trim()
        val cleanTitle = title.trim().ifBlank {
            when (category) {
                MemoryCategory.CUSTOM_WORKFLOW -> cleanTrigger.ifBlank { cleanContent.take(36) }
                MemoryCategory.CORRECTION -> "সংশোধন: ${cleanContent.take(32)}"
                MemoryCategory.STANDING_RULE -> cleanContent.take(36)
            }
        }
        val item = AgentMemoryItem(
            id = UUID.randomUUID().toString(),
            category = category,
            title = cleanTitle,
            triggerPhrase = cleanTrigger,
            content = cleanContent,
            enabled = enabled,
            macroSteps = macroSteps
        )
        synchronized(lock) {
            val next = _memories.value + item
            persistLocked(next)
            _memories.value = next
        }
        return item
    }

    /**
     * Updates ONLY the targeted memory item by ID; all other rules stay untouched.
     */
    fun updateMemory(updated: AgentMemoryItem): Boolean {
        synchronized(lock) {
            val current = _memories.value
            val idx = current.indexOfFirst { it.id == updated.id }
            if (idx < 0) return false
            val next = current.toMutableList()
            next[idx] = updated.copy(updatedAt = System.currentTimeMillis())
            persistLocked(next)
            _memories.value = next
            return true
        }
    }

    fun toggleMemory(id: String, enabled: Boolean): Boolean {
        synchronized(lock) {
            val current = _memories.value
            val idx = current.indexOfFirst { it.id == id }
            if (idx < 0) return false
            val next = current.toMutableList()
            next[idx] = next[idx].copy(enabled = enabled, updatedAt = System.currentTimeMillis())
            persistLocked(next)
            _memories.value = next
            return true
        }
    }

    fun deleteMemory(id: String): Boolean {
        synchronized(lock) {
            val current = _memories.value
            val next = current.filterNot { it.id == id }
            if (next.size == current.size) return false
            persistLocked(next)
            _memories.value = next
            return true
        }
    }

    /**
     * Parses spoken or typed natural Bangla teaching commands without overwriting other memories.
     * Supports:
     * - "মনে রাখবে..." / "এখন থেকে..." / "শিখে রাখো..."
     * - "সংশোধন করো: [X] এর বদলে [Y] করবে"
     */
    fun parseAndSaveTeachingCommand(rawText: String): AgentMemoryItem? {
        val text = rawText.trim()
        if (text.length < 6) return null
        val lower = text.lowercase()

        // 1) Explicit targeted correction: "সংশোধন করো: [X] এর বদলে [Y] করবে"
        val correctionRegex = Regex(
            pattern = """^(?:সংশোধন করো|সংশোধন কর|সংশোধন|fix rule|correction)\s*[:：\-]?\s*(.+?)\s*(?:এর বদলে|এর পরিবর্তে|না বলে|instead of)\s*(.+)$""",
            option = RegexOption.IGNORE_CASE
        )
        correctionRegex.find(text)?.let { match ->
            val oldBehavior = match.groupValues[1].trim()
            val newBehavior = match.groupValues[2].trim()
            val formatted = "$oldBehavior এর বদলে $newBehavior"
            synchronized(lock) {
                val existing = _memories.value.firstOrNull {
                    it.category == MemoryCategory.CORRECTION &&
                        it.triggerPhrase.equals(oldBehavior, ignoreCase = true)
                }
                if (existing != null) {
                    val patched = existing.copy(
                        title = "সংশোধন: ${oldBehavior.take(28)}",
                        content = formatted,
                        enabled = true,
                        updatedAt = System.currentTimeMillis()
                    )
                    updateMemory(patched)
                    return patched
                }
            }
            return addMemory(
                category = MemoryCategory.CORRECTION,
                title = "সংশোধন: ${oldBehavior.take(28)}",
                triggerPhrase = oldBehavior,
                content = formatted
            )
        }

        // 2) Prefix-based standing rule teaching
        val prefixes = listOf(
            "মনে রাখবে যে", "মনে রাখবে", "মনে রাখো", "মনে রেখো",
            "এখন থেকে", "শিখে রাখো যে", "শিখে রাখো", "শিখে রাখবে",
            "নিয়ম হলো", "নিয়ম হলো", "নিয়ম:", "নিয়ম:",
            "remember that", "remember:"
        )
        val matchedPrefix = prefixes.firstOrNull { lower.startsWith(it.lowercase()) }
        if (matchedPrefix != null) {
            val body = text.substring(matchedPrefix.length).trim(' ', ':', '：', '-', '—', ',', '।')
            if (body.length < 3) return null
            val isCorrection = body.contains("এর বদলে") || body.contains("এর পরিবর্তে")
            return addMemory(
                category = if (isCorrection) MemoryCategory.CORRECTION else MemoryCategory.STANDING_RULE,
                title = body.take(36),
                triggerPhrase = if (isCorrection) body.substringBefore("এর বদলে").substringBefore("এর পরিবর্তে").trim() else "",
                content = body
            )
        }

        return null
    }

    /**
     * Checks active user-trained custom workflows FIRST (Priority 0).
     */
    fun findMatchingWorkflow(input: String): AgentMemoryItem? {
        val normInput = normalizeForMatch(input)
        if (normInput.isEmpty()) return null

        val activeWorkflows = _memories.value.filter {
            it.enabled && it.category == MemoryCategory.CUSTOM_WORKFLOW && it.triggerPhrase.isNotBlank()
        }
        if (activeWorkflows.isEmpty()) return null

        // Exact match first, then longest substring trigger match
        val exact = activeWorkflows.firstOrNull { normalizeForMatch(it.triggerPhrase) == normInput }
        if (exact != null) return exact

        return activeWorkflows
            .filter {
                val trig = normalizeForMatch(it.triggerPhrase)
                trig.length >= 2 && normInput.contains(trig)
            }
            .maxByOrNull { it.triggerPhrase.length }
    }

    /**
     * Formats active memories to inject into every planner & conversational system instruction.
     */
    fun buildPromptInjectionBlock(goalOrQuery: String = ""): String {
        val active = _memories.value.filter { it.enabled }
        if (active.isEmpty()) return ""

        val rules = active.filter { it.category == MemoryCategory.STANDING_RULE }
        val corrections = active.filter { it.category == MemoryCategory.CORRECTION }
        val workflows = active.filter { it.category == MemoryCategory.CUSTOM_WORKFLOW }

        val normQuery = normalizeForMatch(goalOrQuery)
        val relevantWorkflows = if (normQuery.isNotEmpty()) {
            workflows.filter {
                val t = normalizeForMatch(it.triggerPhrase)
                t.isNotEmpty() && (normQuery.contains(t) || t.contains(normQuery))
            }
        } else {
            workflows.take(8)
        }

        return buildString {
            appendLine("=== ইউজারের স্থায়ী ট্রেইনিং ও মেমোরি (সর্বোচ্চ অগ্রাধিকার দিয়ে মেনে চলবে) ===")
            if (corrections.isNotEmpty()) {
                appendLine("[সংশোধন নিয়ম / Corrections]:")
                corrections.forEachIndexed { idx, item ->
                    appendLine("${idx + 1}. ${item.content}")
                }
            }
            if (rules.isNotEmpty()) {
                appendLine("[স্থায়ী নিয়ম ও তথ্য / Standing Rules]:")
                rules.forEachIndexed { idx, item ->
                    appendLine("${idx + 1}. ${item.content}")
                }
            }
            if (relevantWorkflows.isNotEmpty()) {
                appendLine("[কাস্টম ওয়ার্কফ্লো / Shortcuts]:")
                relevantWorkflows.forEach { wf ->
                    appendLine("- যখন বলা হবে \"${wf.triggerPhrase}\" → করবে: ${wf.content}")
                }
            }
            appendLine("=== ট্রেইনিং নির্দেশ শেষ ===")
        }.trim()
    }

    fun exportToJson(): String {
        val arr = JSONArray()
        _memories.value.forEach { item ->
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("category", item.category.name)
                    put("title", item.title)
                    put("triggerPhrase", item.triggerPhrase)
                    put("content", item.content)
                    put("enabled", item.enabled)
                    put("createdAt", item.createdAt)
                    put("updatedAt", item.updatedAt)
                    if (item.macroSteps.isNotEmpty()) {
                        put("macroSteps", RecordedMacroStep.listToJson(item.macroSteps))
                    }
                }
            )
        }
        return JSONObject().apply {
            put("app", "AI Mobile Operator")
            put("schemaVersion", 2)
            put("exportedAt", System.currentTimeMillis())
            put("memories", arr)
        }.toString(2)
    }

    /**
     * Non-destructive JSON import (merge = true keeps existing rules intact).
     * Returns number of new/updated items imported.
     */
    fun importFromJson(rawJson: String, merge: Boolean = true): Int {
        val parsed = runCatching {
            val trimmed = rawJson.trim()
            val arr = if (trimmed.startsWith("[")) {
                JSONArray(trimmed)
            } else {
                JSONObject(trimmed).getJSONArray("memories")
            }
            val list = mutableListOf<AgentMemoryItem>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val catName = obj.optString("category", MemoryCategory.STANDING_RULE.name)
                val cat = runCatching { MemoryCategory.valueOf(catName) }
                    .getOrDefault(MemoryCategory.STANDING_RULE)
                val content = obj.optString("content").trim()
                if (content.isBlank()) continue
                list.add(
                    AgentMemoryItem(
                        id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                        category = cat,
                        title = obj.optString("title").ifBlank { content.take(36) },
                        triggerPhrase = obj.optString("triggerPhrase"),
                        content = content,
                        enabled = obj.optBoolean("enabled", true),
                        createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                        updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
                        macroSteps = RecordedMacroStep.listFromJson(obj.optJSONArray("macroSteps"))
                    )
                )
            }
            list
        }.getOrElse { return 0 }

        if (parsed.isEmpty()) return 0

        synchronized(lock) {
            val next = if (merge) {
                val byId = _memories.value.associateBy { it.id }.toMutableMap()
                val existingSignatures = _memories.value.map {
                    "${it.category.name}|${it.triggerPhrase.trim().lowercase()}|${it.content.trim().lowercase()}"
                }.toMutableSet()
                var added = 0
                parsed.forEach { item ->
                    val sig = "${item.category.name}|${item.triggerPhrase.trim().lowercase()}|${item.content.trim().lowercase()}"
                    if (byId.containsKey(item.id)) {
                        byId[item.id] = item
                        added++
                    } else if (existingSignatures.add(sig)) {
                        byId[item.id] = item
                        added++
                    }
                }
                val mergedList = byId.values.sortedBy { it.createdAt }
                persistLocked(mergedList)
                _memories.value = mergedList
                return added
            } else {
                persistLocked(parsed)
                _memories.value = parsed
                return parsed.size
            }
        }
    }

    private fun normalizeForMatch(raw: String): String {
        return raw.lowercase()
            .replace(Regex("""[।,!?;:'"`~\-—()\[\]{}]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun persistLocked(items: List<AgentMemoryItem>) {
        runCatching {
            val arr = JSONArray()
            items.forEach { item ->
                arr.put(
                    JSONObject().apply {
                        put("id", item.id)
                        put("category", item.category.name)
                        put("title", item.title)
                        put("triggerPhrase", item.triggerPhrase)
                        put("content", item.content)
                        put("enabled", item.enabled)
                        put("createdAt", item.createdAt)
                        put("updatedAt", item.updatedAt)
                        if (item.macroSteps.isNotEmpty()) {
                            put("macroSteps", RecordedMacroStep.listToJson(item.macroSteps))
                        }
                    }
                )
            }
            val encrypted = VaultCrypto.encrypt(arr.toString())
            if (encrypted.isNotBlank()) {
                storageFile.writeText(encrypted, Charsets.UTF_8)
            } else {
                // Fallback plaintext only if Keystore unexpectedly fails
                storageFile.writeText("PLAIN:${arr}", Charsets.UTF_8)
            }
        }
    }

    private fun loadFromDisk(): List<AgentMemoryItem> {
        if (!storageFile.exists()) return emptyList()
        return runCatching {
            val raw = storageFile.readText(Charsets.UTF_8)
            val jsonStr = if (raw.startsWith("PLAIN:")) {
                raw.removePrefix("PLAIN:")
            } else {
                VaultCrypto.decrypt(raw)
            }
            if (jsonStr.isBlank()) return emptyList()
            val arr = JSONArray(jsonStr)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val cat = runCatching {
                        MemoryCategory.valueOf(obj.optString("category", MemoryCategory.STANDING_RULE.name))
                    }.getOrDefault(MemoryCategory.STANDING_RULE)
                    val content = obj.optString("content").trim()
                    if (content.isBlank()) continue
                    add(
                        AgentMemoryItem(
                            id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                            category = cat,
                            title = obj.optString("title").ifBlank { content.take(36) },
                            triggerPhrase = obj.optString("triggerPhrase"),
                            content = content,
                            enabled = obj.optBoolean("enabled", true),
                            createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                            updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
                            macroSteps = RecordedMacroStep.listFromJson(obj.optJSONArray("macroSteps"))
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    /**
     * Caches successful autonomous UI navigation hints per app package for self-healing speedups.
     */
    fun recordNavHint(packageName: String, summary: String) {
        val pkg = packageName.trim()
        val hint = summary.trim().take(120)
        if (pkg.isBlank() || hint.isBlank()) return
        synchronized(lock) {
            val list = navHintsMap.getOrPut(pkg) { mutableListOf() }
            list.remove(hint)
            list.add(0, hint)
            if (list.size > 10) list.subList(10, list.size).clear()
            saveNavHintsLocked()
        }
    }

    fun getNavHintsForApp(packageName: String): List<String> {
        val pkg = packageName.trim()
        if (pkg.isBlank()) return emptyList()
        synchronized(lock) {
            return navHintsMap[pkg]?.toList().orEmpty()
        }
    }

    private fun saveNavHintsLocked() {
        runCatching {
            val root = JSONObject()
            navHintsMap.forEach { (pkg, hints) ->
                val arr = JSONArray()
                hints.forEach { arr.put(it) }
                root.put(pkg, arr)
            }
            val enc = VaultCrypto.encrypt(root.toString())
            navHintsFile.writeText(if (enc.isNotBlank()) enc else "PLAIN:$root", Charsets.UTF_8)
        }
    }

    private fun loadNavHints() {
        if (!navHintsFile.exists()) return
        runCatching {
            val raw = navHintsFile.readText(Charsets.UTF_8)
            val jsonStr = if (raw.startsWith("PLAIN:")) raw.removePrefix("PLAIN:") else VaultCrypto.decrypt(raw)
            if (jsonStr.isBlank()) return
            val root = JSONObject(jsonStr)
            val keys = root.keys()
            while (keys.hasNext()) {
                val pkg = keys.next()
                val arr = root.optJSONArray(pkg) ?: continue
                val list = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotBlank() }?.let { list.add(it) }
                }
                if (list.isNotEmpty()) navHintsMap[pkg] = list
            }
        }
    }

    companion object {
        private const val FILE_NAME = "agent_memory_vault.enc"
        private const val NAV_HINTS_FILE_NAME = "nav_hints_vault.enc"
    }
}

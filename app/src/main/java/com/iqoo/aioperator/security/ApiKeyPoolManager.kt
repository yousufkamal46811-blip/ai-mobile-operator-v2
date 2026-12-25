package com.iqoo.aioperator.security

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

enum class ApiKeyHealthState { READY, COOLDOWN, DEAD }

data class ApiKeyEntry(
    val number: Int,
    val rawKey: String,
    val maskedKey: String,
    val state: ApiKeyHealthState
)

data class ApiKeyPoolStats(
    val total: Int = 0,
    val ready: Int = 0,
    val cooldown: Int = 0,
    val dead: Int = 0
)

class ApiKeyPoolManager(initialKeys: List<String> = emptyList()) {
    private data class KeyMeta(
        val state: ApiKeyHealthState = ApiKeyHealthState.READY,
        val cooldownUntilMs: Long = 0L
    )

    private val lock = Any()
    private val roundRobin = AtomicInteger(0)
    private var orderedKeys: List<String> = emptyList()
    private val metaMap = ConcurrentHashMap<String, KeyMeta>()

    private val _stats = MutableStateFlow(ApiKeyPoolStats())
    val stats: StateFlow<ApiKeyPoolStats> = _stats.asStateFlow()

    private val _keyEntries = MutableStateFlow<List<ApiKeyEntry>>(emptyList())
    val keyEntries: StateFlow<List<ApiKeyEntry>> = _keyEntries.asStateFlow()

    init {
        replaceKeys(initialKeys)
    }

    /**
     * Replaces the pool ordering/membership while preserving existing health state
     * for keys that remain in the pool.
     */
    fun setKeys(keys: List<String>) {
        synchronized(lock) {
            val cleaned = keys.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            val prevMeta = HashMap(metaMap)
            orderedKeys = cleaned
            metaMap.clear()
            cleaned.forEach { key ->
                metaMap[key] = prevMeta[key] ?: KeyMeta(ApiKeyHealthState.READY, 0L)
            }
            recomputeStatsLocked()
        }
    }

    fun replaceKeys(keys: List<String>) {
        synchronized(lock) {
            val cleaned = keys.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            orderedKeys = cleaned
            metaMap.clear()
            cleaned.forEach { metaMap[it] = KeyMeta(ApiKeyHealthState.READY, 0L) }
            recomputeStatsLocked()
        }
    }

    fun appendKeys(keys: List<String>): Int {
        synchronized(lock) {
            val currentSet = orderedKeys.toMutableSet()
            var added = 0
            val next = orderedKeys.toMutableList()
            keys.map { it.trim() }.filter { it.isNotEmpty() }.forEach { key ->
                if (currentSet.add(key)) {
                    next.add(key)
                    metaMap[key] = KeyMeta(ApiKeyHealthState.READY, 0L)
                    added++
                }
            }
            orderedKeys = next
            recomputeStatsLocked()
            return added
        }
    }

    fun removeKey(key: String): Boolean {
        synchronized(lock) {
            val trimmed = key.trim()
            if (trimmed !in orderedKeys) return false
            orderedKeys = orderedKeys.filterNot { it == trimmed }
            metaMap.remove(trimmed)
            recomputeStatsLocked()
            return true
        }
    }

    fun getAllKeys(): List<String> = synchronized(lock) { orderedKeys.toList() }

    fun clearAll() {
        synchronized(lock) {
            orderedKeys = emptyList()
            metaMap.clear()
            recomputeStatsLocked()
        }
    }

    fun resetCooldownsAndDead() {
        synchronized(lock) {
            orderedKeys.forEach { metaMap[it] = KeyMeta(ApiKeyHealthState.READY, 0L) }
            recomputeStatsLocked()
        }
    }

    fun acquireNextHealthyKey(exclude: Set<String> = emptySet()): String? {
        synchronized(lock) {
            if (orderedKeys.isEmpty()) return null
            val now = System.currentTimeMillis()
            releaseExpiredCooldownsLocked(now)

            val size = orderedKeys.size
            val startIdx = (roundRobin.getAndIncrement() and Int.MAX_VALUE) % size

            // First pass: READY keys not excluded
            for (offset in 0 until size) {
                val key = orderedKeys[(startIdx + offset) % size]
                if (key in exclude) continue
                val meta = metaMap[key] ?: KeyMeta()
                if (meta.state == ApiKeyHealthState.READY) {
                    return key
                }
            }

            // Second pass: earliest-expiring COOLDOWN key if all healthy keys are exhausted
            val fallbackCooldown = orderedKeys
                .filter { it !in exclude }
                .mapNotNull { k ->
                    val m = metaMap[k]
                    if (m != null && m.state == ApiKeyHealthState.COOLDOWN) k to m.cooldownUntilMs else null
                }
                .minByOrNull { it.second }
                ?.first

            return fallbackCooldown
        }
    }

    fun reportRateLimit(key: String, cooldownMs: Long = DEFAULT_COOLDOWN_MS) {
        synchronized(lock) {
            if (!metaMap.containsKey(key)) return
            metaMap[key] = KeyMeta(ApiKeyHealthState.COOLDOWN, System.currentTimeMillis() + cooldownMs)
            recomputeStatsLocked()
        }
    }

    fun reportInvalidKey(key: String) {
        synchronized(lock) {
            if (!metaMap.containsKey(key)) return
            metaMap[key] = KeyMeta(ApiKeyHealthState.DEAD, Long.MAX_VALUE)
            recomputeStatsLocked()
        }
    }

    fun reportSuccess(key: String) {
        synchronized(lock) {
            if (!metaMap.containsKey(key)) return
            val existing = metaMap[key]
            if (existing == null || existing.state != ApiKeyHealthState.READY) {
                metaMap[key] = KeyMeta(ApiKeyHealthState.READY, 0L)
                recomputeStatsLocked()
            }
        }
    }

    fun refreshStats() {
        synchronized(lock) {
            releaseExpiredCooldownsLocked(System.currentTimeMillis())
            recomputeStatsLocked()
        }
    }

    private fun releaseExpiredCooldownsLocked(now: Long) {
        orderedKeys.forEach { key ->
            val m = metaMap[key]
            if (m != null && m.state == ApiKeyHealthState.COOLDOWN && now >= m.cooldownUntilMs) {
                metaMap[key] = KeyMeta(ApiKeyHealthState.READY, 0L)
            }
        }
    }

    private fun recomputeStatsLocked() {
        var ready = 0
        var cooldown = 0
        var dead = 0
        val now = System.currentTimeMillis()
        val entries = ArrayList<ApiKeyEntry>(orderedKeys.size)
        orderedKeys.forEachIndexed { idx, key ->
            val m = metaMap[key] ?: KeyMeta()
            val effectiveState = when {
                m.state == ApiKeyHealthState.DEAD -> {
                    dead++
                    ApiKeyHealthState.DEAD
                }
                m.state == ApiKeyHealthState.COOLDOWN && now < m.cooldownUntilMs -> {
                    cooldown++
                    ApiKeyHealthState.COOLDOWN
                }
                else -> {
                    ready++
                    ApiKeyHealthState.READY
                }
            }
            entries.add(
                ApiKeyEntry(
                    number = idx + 1,
                    rawKey = key,
                    maskedKey = maskKey(key),
                    state = effectiveState
                )
            )
        }
        _stats.value = ApiKeyPoolStats(
            total = orderedKeys.size,
            ready = ready,
            cooldown = cooldown,
            dead = dead
        )
        _keyEntries.value = entries
    }

    companion object {
        const val DEFAULT_COOLDOWN_MS = 60_000L
        // Supports classic AIza... keys and newer AQ.... keys (dots, underscores, hyphens, up to 140 chars).
        private val GEMINI_KEY_REGEX = Regex("""(?:AIza[A-Za-z0-9_-]{20,80}|AQ\.[A-Za-z0-9._-]{20,140})""")
        private val KEY_BOUNDARY_SPLIT = Regex("""(?=AIza)|(?=AQ\.)""")

        fun isBearerFormat(token: String): Boolean {
            val t = token.trim()
            return t.startsWith("ya29.") || t.startsWith("AQ.")
        }

        fun maskKey(key: String): String {
            val clean = key.trim()
            return if (clean.length > 10) {
                "${clean.take(6)}...${clean.takeLast(4)}"
            } else {
                "${clean.take(4)}..."
            }
        }

        fun extractKeysFromBulkText(rawText: String, allowSingleFallback: Boolean = false): List<String> {
            val normalized = rawText
                .replace("\"", " ")
                .replace("'", " ")
                .replace("`", " ")
                .replace(",", " ")
                .replace(";", " ")
                .replace(Regex("""[\r\n\t]+"""), " ")
                .trim()
            if (normalized.isEmpty()) return emptyList()
            val results = mutableListOf<String>()
            // Split even back-to-back pasted tokens using positive lookahead (?=AIza)|(?=AQ\.)
            normalized.split(Regex("""\s+""")).forEach { chunk ->
                if (chunk.isBlank()) return@forEach
                chunk.split(KEY_BOUNDARY_SPLIT).forEach { segment ->
                    val segTrim = segment.trim()
                    if (segTrim.isEmpty()) return@forEach
                    GEMINI_KEY_REGEX.findAll(segTrim).forEach { match ->
                        val token = match.value.trim()
                        if (token.isNotEmpty()) {
                            results.add(token)
                        }
                    }
                }
            }
            if (results.isEmpty() && allowSingleFallback) {
                val single = normalized.trim()
                if (single.length >= 25 && !single.any { it.isWhitespace() }) {
                    results.add(single)
                }
            }
            return results.distinct()
        }
    }
}

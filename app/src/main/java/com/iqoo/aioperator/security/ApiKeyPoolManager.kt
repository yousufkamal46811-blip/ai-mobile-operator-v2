package com.iqoo.aioperator.security

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class ApiKeyPoolStats(
    val total: Int = 0,
    val ready: Int = 0,
    val cooldown: Int = 0,
    val dead: Int = 0
)

class ApiKeyPoolManager(initialKeys: List<String> = emptyList()) {
    private enum class KeyState { READY, COOLDOWN, DEAD }

    private data class KeyMeta(
        val state: KeyState = KeyState.READY,
        val cooldownUntilMs: Long = 0L
    )

    private val lock = Any()
    private val roundRobin = AtomicInteger(0)
    private var orderedKeys: List<String> = emptyList()
    private val metaMap = ConcurrentHashMap<String, KeyMeta>()

    private val _stats = MutableStateFlow(ApiKeyPoolStats())
    val stats: StateFlow<ApiKeyPoolStats> = _stats.asStateFlow()

    init {
        replaceKeys(initialKeys)
    }

    fun replaceKeys(keys: List<String>) {
        synchronized(lock) {
            val cleaned = keys.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            orderedKeys = cleaned
            metaMap.clear()
            cleaned.forEach { metaMap[it] = KeyMeta(KeyState.READY, 0L) }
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
                    metaMap[key] = KeyMeta(KeyState.READY, 0L)
                    added++
                }
            }
            orderedKeys = next
            recomputeStatsLocked()
            return added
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
            orderedKeys.forEach { metaMap[it] = KeyMeta(KeyState.READY, 0L) }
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
                if (meta.state == KeyState.READY) {
                    return key
                }
            }

            // Second pass: earliest-expiring COOLDOWN key if all healthy keys are exhausted
            val fallbackCooldown = orderedKeys
                .filter { it !in exclude }
                .mapNotNull { k ->
                    val m = metaMap[k]
                    if (m != null && m.state == KeyState.COOLDOWN) k to m.cooldownUntilMs else null
                }
                .minByOrNull { it.second }
                ?.first

            return fallbackCooldown
        }
    }

    fun reportRateLimit(key: String, cooldownMs: Long = DEFAULT_COOLDOWN_MS) {
        synchronized(lock) {
            if (!metaMap.containsKey(key)) return
            metaMap[key] = KeyMeta(KeyState.COOLDOWN, System.currentTimeMillis() + cooldownMs)
            recomputeStatsLocked()
        }
    }

    fun reportInvalidKey(key: String) {
        synchronized(lock) {
            if (!metaMap.containsKey(key)) return
            metaMap[key] = KeyMeta(KeyState.DEAD, Long.MAX_VALUE)
            recomputeStatsLocked()
        }
    }

    fun reportSuccess(key: String) {
        synchronized(lock) {
            if (!metaMap.containsKey(key)) return
            val existing = metaMap[key]
            if (existing == null || existing.state != KeyState.READY) {
                metaMap[key] = KeyMeta(KeyState.READY, 0L)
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
            if (m != null && m.state == KeyState.COOLDOWN && now >= m.cooldownUntilMs) {
                metaMap[key] = KeyMeta(KeyState.READY, 0L)
            }
        }
    }

    private fun recomputeStatsLocked() {
        var ready = 0
        var cooldown = 0
        var dead = 0
        val now = System.currentTimeMillis()
        orderedKeys.forEach { key ->
            val m = metaMap[key] ?: KeyMeta()
            when {
                m.state == KeyState.DEAD -> dead++
                m.state == KeyState.COOLDOWN && now < m.cooldownUntilMs -> cooldown++
                else -> ready++
            }
        }
        _stats.value = ApiKeyPoolStats(
            total = orderedKeys.size,
            ready = ready,
            cooldown = cooldown,
            dead = dead
        )
    }

    companion object {
        const val DEFAULT_COOLDOWN_MS = 60_000L
        private val GEMINI_KEY_REGEX = Regex("""AIzaSy[A-Za-z0-9_-]{33}""")

        fun extractKeysFromBulkText(rawText: String): List<String> {
            val regexMatches = GEMINI_KEY_REGEX.findAll(rawText).map { it.value }.toList()
            if (regexMatches.isNotEmpty()) {
                return regexMatches.distinct()
            }
            // Allow single custom/test key if user didn't match standard AIzaSy length strictly
            val single = rawText.trim()
            return if (single.length >= 20 && !single.contains('\n') && !single.contains(' ')) {
                listOf(single)
            } else {
                emptyList()
            }
        }
    }
}

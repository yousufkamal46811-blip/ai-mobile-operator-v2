package com.iqoo.aioperator.data

import android.content.Context
import android.content.SharedPreferences
import com.iqoo.aioperator.security.VaultCrypto
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Calendar

class OperatorPreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<OperatorSettings> = _settings.asStateFlow()

    private fun loadSettings(): OperatorSettings {
        val hasKey = getAllApiKeys().isNotEmpty()
        val pkgs = prefs.getStringSet(KEY_MONITORED_PKGS, null)
            ?: OperatorSettings.DEFAULT_MONITORED_PACKAGES
        return OperatorSettings(
            liveModel = prefs.getString(KEY_LIVE_MODEL, OperatorSettings.DEFAULT_LIVE_MODEL)
                ?.trim().orEmpty().ifBlank { OperatorSettings.DEFAULT_LIVE_MODEL },
            liveFallbackModel = prefs.getString(KEY_LIVE_FALLBACK_MODEL, OperatorSettings.FALLBACK_LIVE_MODEL)
                ?.trim().orEmpty().ifBlank { OperatorSettings.FALLBACK_LIVE_MODEL },
            plannerModel = prefs.getString(KEY_PLANNER_MODEL, OperatorSettings.DEFAULT_PLANNER_MODEL)
                ?.trim().orEmpty().ifBlank { OperatorSettings.DEFAULT_PLANNER_MODEL },
            plannerFallbackModel = prefs.getString(KEY_PLANNER_FALLBACK_MODEL, OperatorSettings.FALLBACK_PLANNER_MODEL)
                ?.trim().orEmpty().ifBlank { OperatorSettings.FALLBACK_PLANNER_MODEL },
            voiceName = prefs.getString(KEY_VOICE_NAME, "Aoede") ?: "Aoede",
            wakeWord = prefs.getString(KEY_WAKE_WORD, "জিনি")?.trim().orEmpty().ifBlank { "জিনি" },
            alwaysAwakeEnabled = prefs.getBoolean(KEY_ALWAYS_AWAKE, false),
            maxSteps = prefs.getInt(KEY_MAX_STEPS, 25).coerceIn(3, 50),
            streamScreenFrames = prefs.getBoolean(KEY_STREAM_FRAMES, false),
            useHybridVoiceMode = prefs.getBoolean(KEY_USE_HYBRID_VOICE, true),
            directAudioRecordMode = prefs.getBoolean(KEY_DIRECT_AUDIO_RECORD, false),
            safetyCheckpointEnabled = if (prefs.getBoolean(KEY_UNLOCKED_V2_MIGRATED, false)) {
                prefs.getBoolean(KEY_SAFETY_CHECKPOINT, false)
            } else {
                prefs.edit()
                    .putBoolean(KEY_UNLOCKED_V2_MIGRATED, true)
                    .putBoolean(KEY_SAFETY_CHECKPOINT, false)
                    .putInt(KEY_MAX_STEPS, prefs.getInt(KEY_MAX_STEPS, 25).coerceAtLeast(25))
                    .apply()
                false
            },
            handsFreeReplyConfirm = prefs.getBoolean(KEY_HANDS_FREE_CONFIRM, true),
            semiAutoFaqMode = prefs.getBoolean(KEY_SEMI_AUTO_FAQ, true),
            bgAutoOperatorEnabled = prefs.getBoolean(KEY_BG_AUTO_OP, false),
            bgVoiceAnnounceEnabled = prefs.getBoolean(KEY_BG_VOICE_ANNOUNCE, true),
            bgAutoReplyEnabled = prefs.getBoolean(KEY_BG_AUTO_REPLY, false),
            homeLauncherEnabled = prefs.getBoolean(KEY_HOME_LAUNCHER_ENABLED, false),
            accessibilityWatchdogEnabled = prefs.getBoolean(KEY_A11Y_WATCHDOG, true),
            screenCopyFloatingEnabled = prefs.getBoolean(KEY_SCREEN_COPY_FLOATING, false),
            quietHoursEnabled = prefs.getBoolean(KEY_QUIET_ENABLED, false),
            quietStartHour = prefs.getInt(KEY_QUIET_START, 23),
            quietEndHour = prefs.getInt(KEY_QUIET_END, 7),
            monitoredPackages = pkgs.toSet(),
            hasApiKey = hasKey
        )
    }

    /**
     * Loads unlimited AES-GCM encrypted API keys across chunks (40 keys/chunk)
     * and migrates any legacy single key cleanly.
     */
    fun getAllApiKeys(): List<String> {
        val result = mutableListOf<String>()
        val chunkCount = prefs.getInt(KEY_API_POOL_CHUNK_COUNT, 0)
        if (chunkCount > 0) {
            for (i in 0 until chunkCount) {
                val enc = prefs.getString("${KEY_API_POOL_CHUNK_PREFIX}$i", "").orEmpty()
                if (enc.isNotBlank()) {
                    val plain = VaultCrypto.decrypt(enc)
                    if (plain.isNotBlank()) {
                        plain.split('\n')
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .forEach { result.add(it) }
                    }
                }
            }
        } else {
            // Legacy single-key migration
            val legacyEnc = prefs.getString(KEY_API_ENCRYPTED, "").orEmpty()
            if (legacyEnc.isNotBlank()) {
                val single = VaultCrypto.decrypt(legacyEnc).trim()
                if (single.isNotEmpty()) {
                    result.add(single)
                }
            }
        }
        return result.distinct()
    }

    fun getApiKey(): String = getAllApiKeys().firstOrNull().orEmpty()

    fun saveApiKeyPool(keys: List<String>) {
        val cleaned = keys.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val editor = prefs.edit()
        val oldChunks = prefs.getInt(KEY_API_POOL_CHUNK_COUNT, 0)
        for (i in 0 until oldChunks) {
            editor.remove("${KEY_API_POOL_CHUNK_PREFIX}$i")
        }
        editor.remove(KEY_API_ENCRYPTED)

        if (cleaned.isEmpty()) {
            editor.putInt(KEY_API_POOL_CHUNK_COUNT, 0).apply()
        } else {
            val chunks = cleaned.chunked(KEYS_PER_CHUNK)
            chunks.forEachIndexed { idx, chunk ->
                val encrypted = VaultCrypto.encrypt(chunk.joinToString("\n"))
                editor.putString("${KEY_API_POOL_CHUNK_PREFIX}$idx", encrypted)
            }
            editor.putInt(KEY_API_POOL_CHUNK_COUNT, chunks.size).apply()
        }
        _settings.value = _settings.value.copy(hasApiKey = cleaned.isNotEmpty())
    }

    fun appendApiKeys(newKeys: List<String>): List<String> {
        val existing = getAllApiKeys()
        val updated = (existing + newKeys.map { it.trim() }.filter { it.isNotEmpty() }).distinct()
        saveApiKeyPool(updated)
        return updated
    }

    fun saveApiKey(rawKey: String) {
        val trimmed = rawKey.trim()
        if (trimmed.isNotEmpty()) {
            appendApiKeys(listOf(trimmed))
        }
    }

    fun clearApiKey() {
        saveApiKeyPool(emptyList())
    }

    fun updateSettings(transform: (OperatorSettings) -> OperatorSettings) {
        val next = transform(_settings.value)
        prefs.edit()
            .putString(KEY_LIVE_MODEL, next.liveModel.trim().ifBlank { OperatorSettings.DEFAULT_LIVE_MODEL })
            .putString(KEY_LIVE_FALLBACK_MODEL, next.liveFallbackModel.trim().ifBlank { OperatorSettings.FALLBACK_LIVE_MODEL })
            .putString(KEY_PLANNER_MODEL, next.plannerModel.trim().ifBlank { OperatorSettings.DEFAULT_PLANNER_MODEL })
            .putString(KEY_PLANNER_FALLBACK_MODEL, next.plannerFallbackModel.trim().ifBlank { OperatorSettings.FALLBACK_PLANNER_MODEL })
            .putString(KEY_VOICE_NAME, next.voiceName)
            .putString(KEY_WAKE_WORD, next.wakeWord.trim().ifBlank { "জিনি" })
            .putBoolean(KEY_ALWAYS_AWAKE, next.alwaysAwakeEnabled)
            .putInt(KEY_MAX_STEPS, next.maxSteps.coerceIn(3, 50))
            .putBoolean(KEY_STREAM_FRAMES, next.streamScreenFrames)
            .putBoolean(KEY_USE_HYBRID_VOICE, next.useHybridVoiceMode)
            .putBoolean(KEY_DIRECT_AUDIO_RECORD, next.directAudioRecordMode)
            .putBoolean(KEY_SAFETY_CHECKPOINT, next.safetyCheckpointEnabled)
            .putBoolean(KEY_UNLOCKED_V2_MIGRATED, true)
            .putBoolean(KEY_HANDS_FREE_CONFIRM, next.handsFreeReplyConfirm)
            .putBoolean(KEY_SEMI_AUTO_FAQ, next.semiAutoFaqMode)
            .putBoolean(KEY_BG_AUTO_OP, next.bgAutoOperatorEnabled)
            .putBoolean(KEY_BG_VOICE_ANNOUNCE, next.bgVoiceAnnounceEnabled)
            .putBoolean(KEY_BG_AUTO_REPLY, next.bgAutoReplyEnabled)
            .putBoolean(KEY_HOME_LAUNCHER_ENABLED, next.homeLauncherEnabled)
            .putBoolean(KEY_A11Y_WATCHDOG, next.accessibilityWatchdogEnabled)
            .putBoolean(KEY_SCREEN_COPY_FLOATING, next.screenCopyFloatingEnabled)
            .putBoolean(KEY_QUIET_ENABLED, next.quietHoursEnabled)
            .putInt(KEY_QUIET_START, next.quietStartHour)
            .putInt(KEY_QUIET_END, next.quietEndHour)
            .putStringSet(KEY_MONITORED_PKGS, next.monitoredPackages)
            .apply()
        _settings.value = next.copy(hasApiKey = getAllApiKeys().isNotEmpty())
    }

    fun isInQuietHours(): Boolean {
        val s = _settings.value
        if (!s.quietHoursEnabled) return false
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return if (s.quietStartHour > s.quietEndHour) {
            hour >= s.quietStartHour || hour < s.quietEndHour
        } else {
            hour in s.quietStartHour until s.quietEndHour
        }
    }

    companion object {
        private const val PREFS_NAME = "ai_operator_prefs"
        private const val KEYS_PER_CHUNK = 40
        private const val KEY_API_ENCRYPTED = "gemini_api_key_enc"
        private const val KEY_API_POOL_CHUNK_COUNT = "gemini_api_pool_chunks"
        private const val KEY_API_POOL_CHUNK_PREFIX = "gemini_api_pool_enc_"
        private const val KEY_LIVE_MODEL = "live_model"
        private const val KEY_LIVE_FALLBACK_MODEL = "live_fallback_model"
        private const val KEY_PLANNER_MODEL = "planner_model"
        private const val KEY_PLANNER_FALLBACK_MODEL = "planner_fallback_model"
        private const val KEY_VOICE_NAME = "voice_name"
        private const val KEY_WAKE_WORD = "wake_word"
        private const val KEY_ALWAYS_AWAKE = "always_awake_enabled"
        private const val KEY_UNLOCKED_V2_MIGRATED = "unlocked_v2_migrated"
        private const val KEY_MAX_STEPS = "max_steps"
        private const val KEY_STREAM_FRAMES = "stream_screen_frames"
        private const val KEY_USE_HYBRID_VOICE = "use_hybrid_voice"
        private const val KEY_DIRECT_AUDIO_RECORD = "direct_audio_record_mode"
        private const val KEY_SAFETY_CHECKPOINT = "safety_checkpoint_enabled"
        private const val KEY_HANDS_FREE_CONFIRM = "hands_free_confirm"
        private const val KEY_SEMI_AUTO_FAQ = "semi_auto_faq"
        private const val KEY_BG_AUTO_OP = "bg_auto_operator_enabled"
        private const val KEY_BG_VOICE_ANNOUNCE = "bg_voice_announce_enabled"
        private const val KEY_BG_AUTO_REPLY = "bg_auto_reply_enabled"
        private const val KEY_HOME_LAUNCHER_ENABLED = "home_launcher_enabled"
        private const val KEY_A11Y_WATCHDOG = "accessibility_watchdog_enabled"
        private const val KEY_SCREEN_COPY_FLOATING = "screen_copy_floating_enabled"
        private const val KEY_QUIET_ENABLED = "quiet_enabled"
        private const val KEY_QUIET_START = "quiet_start"
        private const val KEY_QUIET_END = "quiet_end"
        private const val KEY_MONITORED_PKGS = "monitored_pkgs"
    }
}

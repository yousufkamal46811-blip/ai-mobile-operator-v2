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
        val storedKey = prefs.getString(KEY_API_ENCRYPTED, "").orEmpty()
        val hasKey = storedKey.isNotBlank() && VaultCrypto.decrypt(storedKey).isNotBlank()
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
            maxSteps = prefs.getInt(KEY_MAX_STEPS, 12).coerceIn(3, 30),
            streamScreenFrames = prefs.getBoolean(KEY_STREAM_FRAMES, false),
            handsFreeReplyConfirm = prefs.getBoolean(KEY_HANDS_FREE_CONFIRM, true),
            semiAutoFaqMode = prefs.getBoolean(KEY_SEMI_AUTO_FAQ, true),
            quietHoursEnabled = prefs.getBoolean(KEY_QUIET_ENABLED, false),
            quietStartHour = prefs.getInt(KEY_QUIET_START, 23),
            quietEndHour = prefs.getInt(KEY_QUIET_END, 7),
            monitoredPackages = pkgs.toSet(),
            hasApiKey = hasKey
        )
    }

    fun getApiKey(): String {
        val encrypted = prefs.getString(KEY_API_ENCRYPTED, "").orEmpty()
        return if (encrypted.isNotBlank()) VaultCrypto.decrypt(encrypted).trim() else ""
    }

    fun saveApiKey(rawKey: String) {
        val trimmed = rawKey.trim()
        val encrypted = if (trimmed.isEmpty()) "" else VaultCrypto.encrypt(trimmed)
        prefs.edit().putString(KEY_API_ENCRYPTED, encrypted).apply()
        _settings.value = loadSettings()
    }

    fun clearApiKey() {
        prefs.edit().remove(KEY_API_ENCRYPTED).apply()
        _settings.value = loadSettings()
    }

    fun updateSettings(transform: (OperatorSettings) -> OperatorSettings) {
        val next = transform(_settings.value)
        prefs.edit()
            .putString(KEY_LIVE_MODEL, next.liveModel.trim().ifBlank { OperatorSettings.DEFAULT_LIVE_MODEL })
            .putString(KEY_LIVE_FALLBACK_MODEL, next.liveFallbackModel.trim().ifBlank { OperatorSettings.FALLBACK_LIVE_MODEL })
            .putString(KEY_PLANNER_MODEL, next.plannerModel.trim().ifBlank { OperatorSettings.DEFAULT_PLANNER_MODEL })
            .putString(KEY_PLANNER_FALLBACK_MODEL, next.plannerFallbackModel.trim().ifBlank { OperatorSettings.FALLBACK_PLANNER_MODEL })
            .putString(KEY_VOICE_NAME, next.voiceName)
            .putInt(KEY_MAX_STEPS, next.maxSteps.coerceIn(3, 30))
            .putBoolean(KEY_STREAM_FRAMES, next.streamScreenFrames)
            .putBoolean(KEY_HANDS_FREE_CONFIRM, next.handsFreeReplyConfirm)
            .putBoolean(KEY_SEMI_AUTO_FAQ, next.semiAutoFaqMode)
            .putBoolean(KEY_QUIET_ENABLED, next.quietHoursEnabled)
            .putInt(KEY_QUIET_START, next.quietStartHour)
            .putInt(KEY_QUIET_END, next.quietEndHour)
            .putStringSet(KEY_MONITORED_PKGS, next.monitoredPackages)
            .apply()
        _settings.value = next.copy(hasApiKey = getApiKey().isNotBlank())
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
        private const val KEY_API_ENCRYPTED = "gemini_api_key_enc"
        private const val KEY_LIVE_MODEL = "live_model"
        private const val KEY_LIVE_FALLBACK_MODEL = "live_fallback_model"
        private const val KEY_PLANNER_MODEL = "planner_model"
        private const val KEY_PLANNER_FALLBACK_MODEL = "planner_fallback_model"
        private const val KEY_VOICE_NAME = "voice_name"
        private const val KEY_MAX_STEPS = "max_steps"
        private const val KEY_STREAM_FRAMES = "stream_screen_frames"
        private const val KEY_HANDS_FREE_CONFIRM = "hands_free_confirm"
        private const val KEY_SEMI_AUTO_FAQ = "semi_auto_faq"
        private const val KEY_QUIET_ENABLED = "quiet_enabled"
        private const val KEY_QUIET_START = "quiet_start"
        private const val KEY_QUIET_END = "quiet_end"
        private const val KEY_MONITORED_PKGS = "monitored_pkgs"
    }
}

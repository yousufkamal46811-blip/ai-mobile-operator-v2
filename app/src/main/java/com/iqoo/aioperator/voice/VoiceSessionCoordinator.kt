package com.iqoo.aioperator.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Single shared microphone ownership coordinator.
 * Prevents OriginOS / iQOO mic collisions between Live Call WebSocket,
 * Always-Awake "জিনি" listener, direct tap-to-listen, and Ghost HUD orb.
 */
object VoiceSessionCoordinator {
    enum class MicOwner { NONE, HYBRID_ENGINE, LIVE_WEBSOCKET }

    private val lock = Any()

    @Volatile
    private var currentOwner: MicOwner = MicOwner.NONE

    @Volatile
    private var activeEvictCallback: (() -> Unit)? = null

    private val _owner = MutableStateFlow(MicOwner.NONE)
    val owner: StateFlow<MicOwner> = _owner.asStateFlow()

    private val foregroundCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val _isAppInForeground = MutableStateFlow(false)
    val isAppInForeground: StateFlow<Boolean> = _isAppInForeground.asStateFlow()

    fun onActivityStarted() {
        if (foregroundCount.incrementAndGet() > 0) {
            _isAppInForeground.value = true
        }
    }

    fun onActivityStopped() {
        val next = foregroundCount.decrementAndGet().coerceAtLeast(0)
        foregroundCount.set(next)
        _isAppInForeground.value = next > 0
    }

    /**
     * Smart Wake-Word Bypass:
     * Bypass "জিনি" whenever:
     * - the AI Mobile Operator app screen is visible in the foreground, OR
     * - Live Call WebSocket is active, OR
     * - user directly tapped Orb / "কথা বলুন" / Ghost HUD / Assist Overlay (!requireWakeWordFlag), OR
     * - still inside the 45-second active conversation window after waking/replying.
     */
    fun shouldBypassWakeWord(
        explicitBypass: Boolean,
        requireWakeWordFlag: Boolean,
        activeWindowUntilMs: Long
    ): Boolean {
        if (explicitBypass) return true
        if (!requireWakeWordFlag) return true
        if (_isAppInForeground.value) return true
        if (currentOwner == MicOwner.LIVE_WEBSOCKET) return true
        return System.currentTimeMillis() <= activeWindowUntilMs
    }

    /**
     * Atomically acquires microphone ownership.
     * If a different owner currently holds the mic, its eviction callback runs immediately
     * so two AudioRecord / SpeechRecognizer instances never overlap.
     */
    fun acquire(newOwner: MicOwner, onEvict: () -> Unit) {
        val toEvict: (() -> Unit)?
        synchronized(lock) {
            toEvict = if (currentOwner != MicOwner.NONE && currentOwner != newOwner) {
                activeEvictCallback
            } else {
                null
            }
            currentOwner = newOwner
            activeEvictCallback = onEvict
            _owner.value = newOwner
        }
        runCatching { toEvict?.invoke() }
    }

    fun release(releasingOwner: MicOwner) {
        synchronized(lock) {
            if (currentOwner == releasingOwner) {
                currentOwner = MicOwner.NONE
                activeEvictCallback = null
                _owner.value = MicOwner.NONE
            }
        }
    }

    fun current(): MicOwner = currentOwner
}

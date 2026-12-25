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

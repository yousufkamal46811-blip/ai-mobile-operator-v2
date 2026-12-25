package com.example

import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.fragment.app.FragmentActivity
import com.iqoo.aioperator.ui.MainOperatorApp
import com.iqoo.aioperator.voice.VoiceSessionCoordinator

class MainActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        setContent {
            MainOperatorApp()
        }
    }

    override fun onStart() {
        super.onStart()
        VoiceSessionCoordinator.onActivityStarted()
    }

    override fun onStop() {
        VoiceSessionCoordinator.onActivityStopped()
        super.onStop()
    }
}

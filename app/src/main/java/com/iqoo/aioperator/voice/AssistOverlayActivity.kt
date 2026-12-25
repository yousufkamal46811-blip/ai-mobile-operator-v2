package com.iqoo.aioperator.voice

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.iqoo.aioperator.core.OperatorContainer
import com.iqoo.aioperator.data.LiveSessionState
import com.iqoo.aioperator.ui.theme.ObsidianBg
import com.iqoo.aioperator.ui.theme.ObsidianSurface
import com.iqoo.aioperator.ui.theme.OperatorTheme

/**
 * Handles system Default Digital Assistant invocations (ASSIST / VOICE_COMMAND).
 */
class AssistOverlayActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = OperatorContainer.getInstance(applicationContext)

        setContent {
            OperatorTheme {
                val voiceState by container.voiceEngine.state.collectAsState()
                val partial by container.voiceEngine.partialTranscript.collectAsState()
                val lastText by container.voiceEngine.lastTranscript.collectAsState()

                LaunchedEffect(Unit) {
                    container.voiceEngine.startActiveListening("জি বস, বলুন...")
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(ObsidianBg.copy(alpha = 0.88f))
                        .clickable { finish() },
                    contentAlignment = Alignment.BottomCenter
                ) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp)
                            .clickable(enabled = false) {},
                        shape = RoundedCornerShape(28.dp),
                        color = ObsidianSurface
                    ) {
                        Column(
                            modifier = Modifier.padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Box(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = "জিনি ভয়েস অ্যাসিস্ট্যান্ট",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.align(Alignment.CenterStart)
                                )
                                IconButton(
                                    onClick = { finish() },
                                    modifier = Modifier.align(Alignment.CenterEnd)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "বন্ধ করুন",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }

                            Box(
                                modifier = Modifier
                                    .size(72.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.2f))
                                    .clickable { container.voiceEngine.startActiveListening("জি বস, বলুন...") },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Mic,
                                    contentDescription = "শুনুন",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(34.dp)
                                )
                            }

                            Text(
                                text = when {
                                    partial.isNotBlank() -> partial
                                    voiceState is LiveSessionState.Listening -> (voiceState as LiveSessionState.Listening).statusText
                                    voiceState is LiveSessionState.Speaking -> (voiceState as LiveSessionState.Speaking).transcript
                                    lastText.isNotBlank() -> lastText
                                    else -> "শুনছি, বাংলায় নির্দেশ দিন..."
                                },
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                textAlign = TextAlign.Center
                            )
                            Spacer(Modifier.height(4.dp))
                        }
                    }
                }
            }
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

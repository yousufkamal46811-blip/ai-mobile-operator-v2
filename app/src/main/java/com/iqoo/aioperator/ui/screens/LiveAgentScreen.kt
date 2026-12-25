package com.iqoo.aioperator.ui.screens

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.iqoo.aioperator.data.AgentRunState
import com.iqoo.aioperator.data.LiveSessionState
import com.iqoo.aioperator.data.OperatorSettings
import com.iqoo.aioperator.data.PermissionSnapshot
import com.iqoo.aioperator.data.WorkflowPlaybook
import com.iqoo.aioperator.ui.theme.AmberWarn
import com.iqoo.aioperator.ui.theme.CrimsonStop
import com.iqoo.aioperator.ui.theme.CyanAccent
import com.iqoo.aioperator.ui.theme.EmeraldReady
import com.iqoo.aioperator.ui.theme.IndigoAccent
import com.iqoo.aioperator.ui.theme.ObsidianBg
import com.iqoo.aioperator.ui.theme.ObsidianBorder
import com.iqoo.aioperator.ui.theme.ObsidianCard
import com.iqoo.aioperator.ui.theme.ObsidianSurfaceHigh
import com.iqoo.aioperator.ui.theme.StatusPill
import com.iqoo.aioperator.ui.theme.TextPrimary
import com.iqoo.aioperator.ui.theme.TextSecondary
import com.iqoo.aioperator.util.PermissionHelper
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun LiveAgentScreen(
    settings: OperatorSettings,
    liveState: LiveSessionState,
    transcript: String,
    agentState: AgentRunState,
    permissions: PermissionSnapshot,
    accessibilityConnected: Boolean,
    hudRunning: Boolean,
    alwaysAwakeRunning: Boolean,
    partialTranscript: String,
    playbooks: List<WorkflowPlaybook>,
    onToggleLiveCall: () -> Unit,
    onToggleAlwaysAwake: () -> Unit,
    onVoiceMicTest: () -> Unit,
    onSendLiveText: (String) -> Unit,
    onStartGoal: (String) -> Unit,
    onRunPlaybook: (WorkflowPlaybook) -> Unit,
    onAddPlaybook: (title: String, trigger: String, prompt: String) -> Unit,
    onDeletePlaybook: (Long) -> Unit,
    onContinueCheckpoint: () -> Unit,
    onStopAll: () -> Unit,
    onToggleHud: () -> Unit,
    onRefreshPermissions: () -> Unit,
    micLevel: Float = 0f,
    activeEngineLabel: String = "Google STT",
    onToggleDirectAudioRecord: (Boolean) -> Unit = {}
) {
    val context = LocalContext.current
    var goalText by remember { mutableStateOf("") }
    var showAddPlaybook by remember { mutableStateOf(false) }
    var showOriginGuide by remember { mutableStateOf(false) }

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        onRefreshPermissions()
    }

    val isCallActive = liveState is LiveSessionState.Listening ||
        liveState is LiveSessionState.Speaking ||
        liveState is LiveSessionState.Connecting

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header Bar
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("AI Mobile Operator", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        text = if (settings.hasApiKey) "Voice: ${settings.voiceName} • Max ${settings.maxSteps} Steps"
                        else "API Key প্রয়োজন (লগ ও সেটিংস ট্যাব)",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (settings.hasApiKey) CyanAccent else AmberWarn
                    )
                }
                StatusPill(
                    label = if (accessibilityConnected) "A11Y ON" else "A11Y OFF",
                    accent = if (accessibilityConnected) EmeraldReady else AmberWarn
                )
            }
        }

        // Animated Live Voice Orb Hero Console
        item {
            ObsidianCard(
                modifier = Modifier.fillMaxWidth(),
                borderColor = when (agentState) {
                    is AgentRunState.PausedForHuman -> AmberWarn.copy(alpha = 0.7f)
                    is AgentRunState.Running -> CyanAccent.copy(alpha = 0.6f)
                    else -> ObsidianBorder
                },
                contentPadding = PaddingValues(0.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(250.dp)
                ) {
                    val previewPainter = if (LocalInspectionMode.current) {
                        painterResource(R.drawable.img_orb_aura_1798143298655)
                    } else null

                    AsyncImage(
                        model = R.drawable.img_orb_aura_1798143298655,
                        contentDescription = null,
                        placeholder = previewPainter,
                        error = previewPainter,
                        contentScale = ContentScale.Crop,
                        alpha = 0.55f,
                        modifier = Modifier
                            .fillMaxSize()
                            .clip(RoundedCornerShape(18.dp))
                    )

                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            StatusPill(
                                label = when (liveState) {
                                    LiveSessionState.Idle -> "READY"
                                    LiveSessionState.Connecting -> "CONNECTING"
                                    is LiveSessionState.Listening -> "LISTENING"
                                    is LiveSessionState.Speaking -> "SPEAKING"
                                    is LiveSessionState.Fallback -> "TTS FALLBACK"
                                    is LiveSessionState.Error -> "KEY NEEDED"
                                },
                                accent = when (liveState) {
                                    is LiveSessionState.Listening, is LiveSessionState.Speaking -> CyanAccent
                                    is LiveSessionState.Fallback, is LiveSessionState.Error -> AmberWarn
                                    else -> EmeraldReady
                                }
                            )
                            Text(
                                text = if (settings.useHybridVoiceMode) "HYBRID BN STT+TTS" else "LIVE BI-DI WS",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (settings.useHybridVoiceMode) EmeraldReady else CyanAccent
                            )
                        }

                        AnimatedVoiceOrb(
                            liveState = liveState,
                            agentState = agentState,
                            modifier = Modifier
                                .size(120.dp)
                                .testTag("live_voice_orb")
                                .clickable {
                                    if (!permissions.micEnabled) {
                                        val req = buildList {
                                            add(Manifest.permission.RECORD_AUDIO)
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                                add(Manifest.permission.POST_NOTIFICATIONS)
                                            }
                                        }.toTypedArray()
                                        micLauncher.launch(req)
                                    } else {
                                        onToggleLiveCall()
                                    }
                                }
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = {
                                    if (!permissions.micEnabled) {
                                        val req = buildList {
                                            add(Manifest.permission.RECORD_AUDIO)
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                                add(Manifest.permission.POST_NOTIFICATIONS)
                                            }
                                        }.toTypedArray()
                                        micLauncher.launch(req)
                                    } else {
                                        onToggleLiveCall()
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (isCallActive) CrimsonStop else CyanAccent,
                                    contentColor = if (isCallActive) Color.White else ObsidianBg
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("live_call_button")
                            ) {
                                Icon(
                                    imageVector = if (isCallActive) Icons.Default.CallEnd else Icons.Default.Call,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(if (isCallActive) "কল কাটুন" else "Live Call শুরু")
                            }

                            OutlinedButton(
                                onClick = onToggleHud,
                                border = BorderStroke(1.dp, if (hudRunning) EmeraldReady else ObsidianBorder),
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("toggle_hud_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Layers,
                                    contentDescription = null,
                                    tint = if (hudRunning) EmeraldReady else TextPrimary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    if (hudRunning) "HUD ON" else "Ghost HUD",
                                    color = if (hudRunning) EmeraldReady else TextPrimary
                                )
                            }
                        }
                    }
                }
            }
        }

        // Always-Awake Wake-Word & 1-Tap Voice/Mic Test Controls
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        if (!permissions.micEnabled) {
                            val req = buildList {
                                add(Manifest.permission.RECORD_AUDIO)
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    add(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            }.toTypedArray()
                            micLauncher.launch(req)
                        } else {
                            onToggleAlwaysAwake()
                        }
                    },
                    border = BorderStroke(1.dp, if (alwaysAwakeRunning) EmeraldReady else ObsidianBorder),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("toggle_always_awake_button")
                ) {
                    Text(
                        text = if (alwaysAwakeRunning) "🟢 '${settings.wakeWord}' জাগ্রত" else "🎙 '${settings.wakeWord}' চালু করুন",
                        color = if (alwaysAwakeRunning) EmeraldReady else TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                OutlinedButton(
                    onClick = {
                        if (!permissions.micEnabled) {
                            val req = buildList {
                                add(Manifest.permission.RECORD_AUDIO)
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    add(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            }.toTypedArray()
                            micLauncher.launch(req)
                        } else {
                            onVoiceMicTest()
                        }
                    },
                    border = BorderStroke(1.dp, CyanAccent.copy(alpha = 0.6f)),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("voice_mic_test_button")
                ) {
                    Text("🔊 ভয়েস ও মাইক টেস্ট", color = CyanAccent, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        // Real-time Mic dB Level Bar & iQOO Direct AudioRecord Mode Toggle
        item {
            ObsidianCard(
                containerColor = ObsidianSurfaceHigh,
                borderColor = if (settings.directAudioRecordMode) EmeraldReady.copy(alpha = 0.55f) else ObsidianBorder,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("🎙️ ডাইরেক্ট মাইক মোড (iQOO AudioRecord)", style = MaterialTheme.typography.bodySmall)
                        Text(
                            text = "ইঞ্জিন: $activeEngineLabel • OriginOS-এ ১০০% নির্ভরযোগ্য",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextSecondary
                        )
                    }
                    Switch(
                        checked = settings.directAudioRecordMode,
                        onCheckedChange = onToggleDirectAudioRecord,
                        modifier = Modifier.testTag("direct_audiorecord_switch")
                    )
                }
                if (isCallActive || alwaysAwakeRunning || micLevel > 0.01f) {
                    Spacer(Modifier.height(6.dp))
                    val barCount = 14
                    val activeBars = (micLevel * barCount).toInt().coerceIn(0, barCount)
                    val meterText = buildString {
                        append("মাইক সিগন্যাল: ")
                        repeat(barCount) { idx ->
                            val ch = when {
                                idx >= activeBars -> '▁'
                                idx < 4 -> '▃'
                                idx < 9 -> '▅'
                                else -> '▇'
                            }
                            append(ch)
                        }
                    }
                    Text(
                        text = meterText,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (activeBars > 2) EmeraldReady else CyanAccent
                    )
                }
            }
        }

        // Live Partial Transcript Indicator
        if (partialTranscript.isNotBlank()) {
            item {
                ObsidianCard(
                    containerColor = ObsidianSurfaceHigh,
                    borderColor = CyanAccent.copy(alpha = 0.5f),
                    contentPadding = PaddingValues(12.dp)
                ) {
                    Text(
                        "🎙 শুনছি: $partialTranscript",
                        style = MaterialTheme.typography.bodyMedium,
                        color = CyanAccent
                    )
                }
            }
        }

        // Transcript / Agent Live Status Banner
        if (transcript.isNotBlank() || agentState !is AgentRunState.Idle) {
            item {
                val isPaused = agentState is AgentRunState.PausedForHuman
                val isRunning = agentState is AgentRunState.Running
                val bannerColor = when {
                    isPaused -> AmberWarn
                    agentState is AgentRunState.Failed -> CrimsonStop
                    agentState is AgentRunState.Completed -> EmeraldReady
                    else -> CyanAccent
                }
                ObsidianCard(borderColor = bannerColor.copy(alpha = 0.65f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = if (isPaused) Icons.Default.WarningAmber else Icons.Default.CheckCircle,
                                contentDescription = null,
                                tint = bannerColor,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = when (agentState) {
                                    is AgentRunState.Running -> agentState.thought
                                    is AgentRunState.PausedForHuman -> "যাচাই প্রয়োজন: ${agentState.triggerReason}"
                                    is AgentRunState.Completed -> agentState.summaryBangla
                                    is AgentRunState.Stopped -> agentState.reason
                                    is AgentRunState.Failed -> agentState.reason
                                    AgentRunState.Idle -> transcript
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = TextPrimary
                            )
                        }
                    }

                    AnimatedVisibility(visible = isPaused || isRunning) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            if (isPaused) {
                                Button(
                                    onClick = onContinueCheckpoint,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = AmberWarn,
                                        contentColor = ObsidianBg
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("checkpoint_continue_button")
                                ) {
                                    Text("Continue")
                                }
                            }
                            Button(
                                onClick = onStopAll,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = CrimsonStop,
                                    contentColor = Color.White
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("kill_switch_button")
                            ) {
                                Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("থামুন (Stop)")
                            }
                        }
                    }
                }
            }
        }

        // Autonomous Goal Launcher
        item {
            ObsidianCard {
                Text("Autonomous ReAct Goal Runner", style = MaterialTheme.typography.titleMedium)
                Text(
                    "বাংলা বা ইংরেজিতে লক্ষ্য লিখুন — SoM + Accessibility দিয়ে স্বয়ংক্রিয়ভাবে সম্পন্ন হবে।",
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = goalText,
                    onValueChange = { goalText = it },
                    placeholder = {
                        Text(
                            "যেমন: মেসেঞ্জার খুলে নতুন মেসেজ দেখাও",
                            color = TextSecondary
                        )
                    },
                    singleLine = false,
                    maxLines = 3,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = CyanAccent,
                        unfocusedBorderColor = ObsidianBorder,
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("goal_input")
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = {
                            if (goalText.isNotBlank()) {
                                onStartGoal(goalText)
                                goalText = ""
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = CyanAccent,
                            contentColor = ObsidianBg
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("run_goal_button")
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("টাস্ক চালান")
                    }
                    OutlinedButton(
                        onClick = {
                            if (goalText.isNotBlank()) {
                                onSendLiveText(goalText)
                                goalText = ""
                            }
                        },
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("send_voice_text_button")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Ask Voice", modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("কথা বলুন")
                    }
                }
            }
        }

        // Playbooks Header
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Playbooks (ভয়েস ম্যাক্রো)", style = MaterialTheme.typography.titleMedium)
                OutlinedButton(
                    onClick = { showAddPlaybook = true },
                    modifier = Modifier
                        .height(48.dp)
                        .testTag("add_playbook_button")
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("নতুন")
                }
            }
        }

        items(playbooks, key = { it.id }) { pb ->
            ObsidianCard(
                containerColor = ObsidianSurfaceHigh,
                contentPadding = PaddingValues(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(pb.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            "\"${pb.voiceTrigger}\" • Max ${pb.maxSteps}",
                            style = MaterialTheme.typography.labelSmall,
                            color = CyanAccent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            pb.promptTemplate,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(
                        onClick = { onRunPlaybook(pb) },
                        modifier = Modifier.testTag("run_playbook_${pb.id}")
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = "Run Playbook", tint = CyanAccent)
                    }
                    IconButton(
                        onClick = { onDeletePlaybook(pb.id) },
                        modifier = Modifier.testTag("delete_playbook_${pb.id}")
                    ) {
                        Icon(Icons.Default.DeleteOutline, contentDescription = "Delete Playbook", tint = TextSecondary)
                    }
                }
            }
        }

        // Permissions & OriginOS Restricted Settings Guide
        item {
            ObsidianCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Security, contentDescription = null, tint = CyanAccent, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("অনুমতি ও OriginOS সেটআপ", style = MaterialTheme.typography.titleMedium)
                    }
                    StatusPill(
                        label = "${permissions.coreReadyCount}/4 READY",
                        accent = if (permissions.coreReadyCount == 4) EmeraldReady else AmberWarn
                    )
                }
                Spacer(Modifier.height(10.dp))
                PermissionActionRow("Accessibility (SoM + Tap)", permissions.accessibilityEnabled) {
                    PermissionHelper.openAccessibilitySettings(context)
                }
                PermissionActionRow("Floating Overlay (Ghost HUD)", permissions.overlayEnabled) {
                    PermissionHelper.openOverlaySettings(context)
                }
                PermissionActionRow("Notification Listener (CRM)", permissions.notificationListenerEnabled) {
                    PermissionHelper.openNotificationListenerSettings(context)
                }
                PermissionActionRow("Microphone (Live Call)", permissions.micEnabled) {
                    val req = buildList {
                        add(Manifest.permission.RECORD_AUDIO)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            add(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }.toTypedArray()
                    micLauncher.launch(req)
                }
                Spacer(Modifier.height(6.dp))
                TextButton(
                    onClick = { showOriginGuide = true },
                    modifier = Modifier.testTag("origin_guide_button")
                ) {
                    Text("iQOO / OriginOS ও Android 13+ \"Allow restricted settings\" গাইড দেখুন", color = CyanAccent)
                }
            }
        }

        item { Spacer(Modifier.height(8.dp)) }
    }

    if (showAddPlaybook) {
        AddPlaybookDialog(
            onDismiss = { showAddPlaybook = false },
            onSave = { t, tr, p ->
                onAddPlaybook(t, tr, p)
                showAddPlaybook = false
            }
        )
    }

    if (showOriginGuide) {
        AlertDialog(
            onDismissRequest = { showOriginGuide = false },
            containerColor = ObsidianSurfaceHigh,
            title = { Text("OriginOS / Android 13+ সেটআপ গাইড", color = TextPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("১. প্রথমে নিচে App Info খুলে উপরের ৩-ডট মেনু থেকে 'Allow restricted settings' চালু করুন।", color = TextPrimary)
                    Text("২. Accessibility ও Notification Listener-এ গিয়ে AI Mobile Operator চালু করুন।", color = TextPrimary)
                    Text("৩. iQOO / OriginOS-এ Settings > Battery > Background power consumption management থেকে 'High background power usage' চালু রাখুন যাতে Live Call বন্ধ না হয়।", color = TextPrimary)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    PermissionHelper.openAppDetailsSettings(context)
                    showOriginGuide = false
                }) { Text("App Info খুলুন", color = CyanAccent) }
            },
            dismissButton = {
                TextButton(onClick = { showOriginGuide = false }) { Text("বন্ধ", color = TextSecondary) }
            }
        )
    }
}

@Composable
private fun AnimatedVoiceOrb(
    liveState: LiveSessionState,
    agentState: AgentRunState,
    modifier: Modifier = Modifier
) {
    val transition = rememberInfiniteTransition(label = "orb")
    val pulse by transition.animateFloat(
        initialValue = 0.88f,
        targetValue = 1.08f,
        animationSpec = infiniteRepeatable(tween(1500), RepeatMode.Reverse),
        label = "pulse"
    )
    val rotation by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(4200, easing = LinearEasing)),
        label = "rot"
    )

    val coreColor = when {
        agentState is AgentRunState.PausedForHuman -> AmberWarn
        liveState is LiveSessionState.Speaking -> IndigoAccent
        liveState is LiveSessionState.Listening -> CyanAccent
        liveState is LiveSessionState.Error -> CrimsonStop
        else -> CyanAccent
    }
    val ampBoost = if (liveState is LiveSessionState.Listening) liveState.amplitude * 0.25f else 0f

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val c = Offset(size.width / 2f, size.height / 2f)
            val baseR = (size.minDimension / 2f) * 0.62f * (pulse + ampBoost)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(coreColor.copy(alpha = 0.45f), Color.Transparent),
                    center = c,
                    radius = baseR * 1.45f
                ),
                center = c,
                radius = baseR * 1.45f
            )
            drawCircle(
                color = coreColor.copy(alpha = 0.35f),
                radius = baseR * 1.08f,
                center = c,
                style = Stroke(width = 2.dp.toPx())
            )
            val rad = Math.toRadians(rotation.toDouble())
            val sat = Offset(
                x = c.x + (cos(rad) * baseR * 1.08f).toFloat(),
                y = c.y + (sin(rad) * baseR * 1.08f).toFloat()
            )
            drawCircle(color = coreColor, radius = 4.5.dp.toPx(), center = sat)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(Color.White.copy(alpha = 0.9f), coreColor, Color(0xFF0A1E30)),
                    center = c,
                    radius = baseR * 0.85f
                ),
                center = c,
                radius = baseR * 0.8f
            )
        }
        Surface(shape = CircleShape, color = Color.Transparent) {
            Text(
                text = "AI",
                style = MaterialTheme.typography.titleMedium,
                color = ObsidianBg,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun PermissionActionRow(
    label: String,
    granted: Boolean,
    onFix: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clickable { onFix() },
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = TextPrimary)
        StatusPill(
            label = if (granted) "GRANTED" else "ENABLE",
            accent = if (granted) EmeraldReady else AmberWarn
        )
    }
}

@Composable
private fun AddPlaybookDialog(
    onDismiss: () -> Unit,
    onSave: (title: String, trigger: String, prompt: String) -> Unit
) {
    var title by remember { mutableStateOf("") }
    var trigger by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ObsidianSurfaceHigh,
        title = { Text("নতুন Playbook তৈরি করুন", color = TextPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("নাম (Title)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = trigger,
                    onValueChange = { trigger = it },
                    label = { Text("Voice Trigger Phrase") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = { Text("কাজের নির্দেশ (Prompt)") },
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(title, trigger, prompt) },
                enabled = title.isNotBlank() && prompt.isNotBlank(),
                colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = ObsidianBg)
            ) { Text("সেভ করুন") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("বাতিল", color = TextSecondary) }
        }
    )
}

package com.iqoo.aioperator.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.iqoo.aioperator.data.AuditLogEntry
import com.iqoo.aioperator.data.FetchedModelsResult
import com.iqoo.aioperator.data.OperatorSettings
import com.iqoo.aioperator.ui.theme.AmberWarn
import com.iqoo.aioperator.ui.theme.CrimsonStop
import com.iqoo.aioperator.ui.theme.CyanAccent
import com.iqoo.aioperator.ui.theme.EmeraldReady
import com.iqoo.aioperator.ui.theme.IndigoAccent
import com.iqoo.aioperator.ui.theme.ObsidianBg
import com.iqoo.aioperator.ui.theme.ObsidianCard
import com.iqoo.aioperator.ui.theme.ObsidianSurfaceHigh
import com.iqoo.aioperator.ui.theme.StatusPill
import com.iqoo.aioperator.ui.theme.TextPrimary
import com.iqoo.aioperator.ui.theme.TextSecondary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LogsSettingsScreen(
    settings: OperatorSettings,
    auditLogs: List<AuditLogEntry>,
    fetchedModels: FetchedModelsResult?,
    modelsLoading: Boolean,
    modelWarningBanner: String?,
    onFetchLiveModels: () -> Unit,
    onDismissWarning: () -> Unit,
    onSaveApiKey: (String) -> Unit,
    onUpdateSettings: ((OperatorSettings) -> OperatorSettings) -> Unit,
    onClearLogs: () -> Unit
) {
    var apiKeyInput by remember { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }
    var customPlannerInput by remember { mutableStateOf(settings.plannerModel) }
    var customLiveInput by remember { mutableStateOf(settings.liveModel) }
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    LaunchedEffect(settings.plannerModel) {
        customPlannerInput = settings.plannerModel
    }
    LaunchedEffect(settings.liveModel) {
        customLiveInput = settings.liveModel
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column {
                Text("লগ ও সেটিংস", style = MaterialTheme.typography.headlineSmall)
                Text("Encrypted API Key, Dynamic Model Picker ও Audit Log", style = MaterialTheme.typography.bodySmall)
            }
        }

        // Exact Model Error / Fallback Warning Banner
        if (!modelWarningBanner.isNullOrBlank()) {
            item {
                ObsidianCard(borderColor = AmberWarn.copy(alpha = 0.75f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.WarningAmber,
                            contentDescription = null,
                            tint = AmberWarn,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            modelWarningBanner,
                            style = MaterialTheme.typography.bodySmall,
                            color = TextPrimary,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = onDismissWarning) {
                            Icon(Icons.Default.Close, contentDescription = "Dismiss warning", tint = TextSecondary)
                        }
                    }
                }
            }
        }

        // API Key Card + Fetch Live Models button
        item {
            ObsidianCard(borderColor = if (settings.hasApiKey) EmeraldReady.copy(alpha = 0.55f) else AmberWarn.copy(alpha = 0.7f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Key, contentDescription = null, tint = CyanAccent)
                        Spacer(Modifier.width(8.dp))
                        Text("Gemini API Key (AES-GCM)", style = MaterialTheme.typography.titleMedium)
                    }
                    StatusPill(
                        label = if (settings.hasApiKey) "SAVED" else "MISSING",
                        accent = if (settings.hasApiKey) EmeraldReady else AmberWarn
                    )
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = apiKeyInput,
                    onValueChange = { apiKeyInput = it },
                    label = { Text("নতুন Gemini API Key লিখুন") },
                    singleLine = true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showKey = !showKey }) {
                            Icon(
                                if (showKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = "Toggle key visibility"
                            )
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("api_key_input")
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            onSaveApiKey(apiKeyInput)
                            apiKeyInput = ""
                        },
                        enabled = apiKeyInput.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = ObsidianBg),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("save_api_key_button")
                    ) { Text("এনক্রিপ্ট ও সেভ") }
                    OutlinedButton(
                        onClick = { onSaveApiKey("") },
                        modifier = Modifier.height(48.dp)
                    ) { Text("মুছুন", color = CrimsonStop) }
                }
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onFetchLiveModels,
                    enabled = !modelsLoading,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("fetch_live_models_button")
                ) {
                    if (modelsLoading) {
                        CircularProgressIndicator(
                            color = CyanAccent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("মডেল লোড হচ্ছে...", color = CyanAccent)
                    } else {
                        Icon(Icons.Default.Refresh, contentDescription = null, tint = CyanAccent, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("🔄 লেটেস্ট মডেল লোড করুন (Fetch Live Models)", color = CyanAccent)
                    }
                }
                if (fetchedModels?.errorMessage != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        fetchedModels.errorMessage,
                        style = MaterialTheme.typography.labelSmall,
                        color = CrimsonStop
                    )
                } else if (fetchedModels != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "✓ অ্যাকাউন্ট থেকে ${fetchedModels.plannerModels.size} টি Planner ও ${fetchedModels.liveModels.size} টি Live Bidi মডেল লোড হয়েছে।",
                        style = MaterialTheme.typography.labelSmall,
                        color = EmeraldReady
                    )
                }
            }
        }

        // Autonomous Planner / Vision Model Picker + Custom Editable ID
        item {
            val plannerChoices = remember(fetchedModels) {
                val presetMap = LinkedHashMap<String, String>()
                OperatorSettings.PLANNER_PRESETS.forEach { (id, label) -> presetMap[id] = label }
                fetchedModels?.plannerModels?.forEach { id ->
                    if (!presetMap.containsKey(id)) presetMap[id] = id
                }
                presetMap.entries.toList()
            }

            ObsidianCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Autonomous Planner / Vision Model", style = MaterialTheme.typography.titleMedium)
                    StatusPill(label = "FALLBACK: ${settings.plannerFallbackModel}", accent = IndigoAccent)
                }
                Text(
                    "Active: ${settings.plannerModel}",
                    style = MaterialTheme.typography.labelSmall,
                    color = CyanAccent
                )
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    plannerChoices.take(18).forEach { (modelId, label) ->
                        FilterChip(
                            selected = settings.plannerModel == modelId,
                            onClick = {
                                onUpdateSettings { it.copy(plannerModel = modelId) }
                            },
                            label = { Text(label, maxLines = 1) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = IndigoAccent.copy(alpha = 0.28f),
                                selectedLabelColor = TextPrimary
                            ),
                            modifier = Modifier.testTag("planner_chip_$modelId")
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = customPlannerInput,
                        onValueChange = { customPlannerInput = it },
                        label = { Text("Custom Planner Model ID") },
                        singleLine = true,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("custom_planner_model_input")
                    )
                    Button(
                        onClick = {
                            if (customPlannerInput.isNotBlank()) {
                                onUpdateSettings { it.copy(plannerModel = customPlannerInput.trim()) }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = ObsidianBg),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("save_custom_planner_button")
                    ) {
                        Icon(Icons.Default.Save, contentDescription = "Save planner model", modifier = Modifier.size(18.dp))
                    }
                }
            }
        }

        // Live Voice Model (WebSocket Bidi) Picker + Custom Editable ID
        item {
            val liveChoices = remember(fetchedModels) {
                val presetMap = LinkedHashMap<String, String>()
                OperatorSettings.LIVE_PRESETS.forEach { (id, label) -> presetMap[id] = label }
                fetchedModels?.liveModels?.forEach { id ->
                    if (!presetMap.containsKey(id)) presetMap[id] = id.removePrefix("models/")
                }
                presetMap.entries.toList()
            }

            ObsidianCard {
                Text("Live Voice Model (WebSocket Bidi)", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Active: ${settings.liveModel}",
                    style = MaterialTheme.typography.labelSmall,
                    color = CyanAccent
                )
                Spacer(Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    liveChoices.take(12).forEach { (modelId, label) ->
                        FilterChip(
                            selected = settings.liveModel == modelId,
                            onClick = {
                                onUpdateSettings { it.copy(liveModel = modelId) }
                            },
                            label = { Text(label, maxLines = 1) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = CyanAccent.copy(alpha = 0.2f),
                                selectedLabelColor = CyanAccent
                            ),
                            modifier = Modifier.testTag("live_chip_${modelId.removePrefix("models/")}")
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = customLiveInput,
                        onValueChange = { customLiveInput = it },
                        label = { Text("Custom Live Audio Model ID") },
                        singleLine = true,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("custom_live_model_input")
                    )
                    Button(
                        onClick = {
                            val trimmed = customLiveInput.trim()
                            if (trimmed.isNotBlank()) {
                                val normalized = if (trimmed.startsWith("models/")) trimmed else "models/$trimmed"
                                onUpdateSettings { it.copy(liveModel = normalized) }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = ObsidianBg),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("save_custom_live_button")
                    ) {
                        Icon(Icons.Default.Save, contentDescription = "Save live model", modifier = Modifier.size(18.dp))
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text("Voice Persona", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OperatorSettings.AVAILABLE_VOICES.forEach { v ->
                        FilterChip(
                            selected = settings.voiceName == v,
                            onClick = { onUpdateSettings { it.copy(voiceName = v) } },
                            label = { Text(v) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = EmeraldReady.copy(alpha = 0.2f),
                                selectedLabelColor = EmeraldReady
                            )
                        )
                    }
                }
            }
        }

        // Guardrails, Max Steps & Quiet Hours
        item {
            ObsidianCard {
                Text("Max Steps Limit: ${settings.maxSteps}", style = MaterialTheme.typography.titleSmall)
                Slider(
                    value = settings.maxSteps.toFloat(),
                    onValueChange = { v -> onUpdateSettings { it.copy(maxSteps = v.toInt()) } },
                    valueRange = 3f..30f,
                    colors = SliderDefaults.colors(thumbColor = CyanAccent, activeTrackColor = CyanAccent)
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Live Screen Frame Streaming", style = MaterialTheme.typography.bodyMedium)
                        Text("0.55 fps স্ক্রিন কন্টেক্সট Live Call-এ পাঠাবে", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(
                        checked = settings.streamScreenFrames,
                        onCheckedChange = { checked -> onUpdateSettings { it.copy(streamScreenFrames = checked) } }
                    )
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Quiet Hours (${settings.quietStartHour}:00 - ${settings.quietEndHour}:00)", style = MaterialTheme.typography.bodyMedium)
                        Text("এই সময়ে কাস্টমার নোটিফিকেশন বিরত থাকবে", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(
                        checked = settings.quietHoursEnabled,
                        onCheckedChange = { checked -> onUpdateSettings { it.copy(quietHoursEnabled = checked) } }
                    )
                }
            }
        }

        // Audit Logs
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Agent Audit Log (${auditLogs.size})", style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onClearLogs) {
                    Text("মুছে ফেলুন", color = TextSecondary)
                }
            }
        }

        if (auditLogs.isEmpty()) {
            item {
                ObsidianCard {
                    Text("এখনো কোনো অ্যাকশন লগ নেই", style = MaterialTheme.typography.bodyMedium, color = TextSecondary)
                }
            }
        } else {
            items(auditLogs, key = { it.id }) { log ->
                val accent = when {
                    log.checkpointTriggered -> AmberWarn
                    log.resultStatus == "OK" -> EmeraldReady
                    log.resultStatus == "BLOCKED" -> CrimsonStop
                    else -> IndigoAccent
                }
                ObsidianCard(containerColor = ObsidianSurfaceHigh, contentPadding = PaddingValues(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        StatusPill(label = "S${log.stepIndex} • ${log.actionType}", accent = accent)
                        Text(timeFmt.format(Date(log.timestamp)), style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(log.targetSummary, style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                    Text("Goal: ${log.taskGoal}", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                }
            }
        }
    }
}

package com.iqoo.aioperator.ui.screens

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.iqoo.aioperator.memory.AgentMemoryItem
import com.iqoo.aioperator.memory.MemoryCategory
import com.iqoo.aioperator.memory.RecordedMacroStep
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TrainingBrainScreen(
    memories: List<AgentMemoryItem>,
    onAddMemory: (category: MemoryCategory, title: String, trigger: String, content: String) -> Unit,
    onUpdateMemory: (AgentMemoryItem) -> Unit,
    onToggleMemory: (id: String, enabled: Boolean) -> Unit,
    onDeleteMemory: (id: String) -> Unit,
    onTeachNaturalText: (String) -> Boolean,
    onExportJson: () -> String,
    onImportJson: (String) -> Int,
    onCopyText: (String) -> Unit,
    onShowMessage: (String) -> Unit,
    macroRecording: Boolean = false,
    macroSteps: List<RecordedMacroStep> = emptyList(),
    macroPendingSaveDialog: Boolean = false,
    onStartMacroRecording: () -> Unit = {},
    onStopMacroRecording: () -> Unit = {},
    onDismissMacroSave: () -> Unit = {},
    onClearMacroDraft: () -> Unit = {},
    onUpdateMacroStep: (Int, RecordedMacroStep) -> Unit = { _, _ -> },
    onDeleteMacroStep: (Int) -> Unit = {},
    onSaveMacroWorkflow: (title: String, trigger: String) -> Unit = { _, _ -> },
    onReplayMacro: (AgentMemoryItem) -> Unit = {}
) {
    val context = LocalContext.current
    var selectedFilter by remember { mutableStateOf<MemoryCategory?>(null) }
    var naturalTeachInput by remember { mutableStateOf("") }
    var showCreateDialog by remember { mutableStateOf(false) }
    var editingItem by remember { mutableStateOf<AgentMemoryItem?>(null) }
    var showImportDialog by remember { mutableStateOf(false) }

    val importFileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val content = runCatching {
                context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            }.getOrNull().orEmpty()
            if (content.isNotBlank()) {
                val count = onImportJson(content)
                onShowMessage(
                    if (count > 0) "$count টি মেমোরি সফলভাবে রিস্টোর হয়েছে!" else "সঠিক ব্যাকআপ JSON পাওয়া যায়নি।"
                )
            }
        }
    }

    val activeCount = memories.count { it.enabled }
    val filtered = remember(memories, selectedFilter) {
        if (selectedFilter == null) memories else memories.filter { it.category == selectedFilter }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header & Stats
        item {
            ObsidianCard(borderColor = CyanAccent.copy(alpha = 0.55f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Psychology, contentDescription = null, tint = CyanAccent)
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text("ট্রেইনিং ব্রেন ও স্থায়ী মেমোরি", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "স্থায়ী নিয়ম, শর্টকাট ও সংশোধন — কোনো কোড পরিবর্তন ছাড়াই",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                    StatusPill(
                        label = "$activeCount/${memories.size} ON",
                        accent = if (activeCount > 0) EmeraldReady else AmberWarn
                    )
                }

                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { showCreateDialog = true },
                        colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = ObsidianBg),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("add_memory_button")
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("নতুন নিয়ম / শর্টকাট")
                    }
                }
            }
        }

        // Watch & Learn Action Macro Recorder Card
        item {
            ObsidianCard(
                containerColor = ObsidianSurfaceHigh,
                borderColor = if (macroRecording) CrimsonStop.copy(alpha = 0.7f) else IndigoAccent.copy(alpha = 0.45f)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("🎥 দেখিয়ে শেখান (Action Macro)", style = MaterialTheme.typography.titleSmall)
                        Text(
                            text = if (macroRecording) {
                                "রেকর্ড হচ্ছে... (${macroSteps.size} ধাপ)। অন্য অ্যাপে কাজ শেষে থামান।"
                            } else if (macroSteps.isNotEmpty()) {
                                "${macroSteps.size} টি ধাপ সেভ করার জন্য প্রস্তুত।"
                            } else {
                                "অ্যাপে যেকোনো কাজ করে দেখান — জিনি তা হুবহু শিখে নেবে।"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary
                        )
                    }
                    StatusPill(
                        label = if (macroRecording) "REC ${macroSteps.size}" else "MACRO",
                        accent = if (macroRecording) CrimsonStop else IndigoAccent
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (macroRecording) {
                        Button(
                            onClick = onStopMacroRecording,
                            colors = ButtonDefaults.buttonColors(containerColor = CrimsonStop, contentColor = TextPrimary),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("stop_macro_record_button")
                        ) {
                            Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("থামান ও সেভ করুন")
                        }
                    } else {
                        Button(
                            onClick = onStartMacroRecording,
                            colors = ButtonDefaults.buttonColors(containerColor = IndigoAccent, contentColor = TextPrimary),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("start_macro_record_button")
                        ) {
                            Icon(Icons.Default.FiberManualRecord, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("রেকর্ড শুরু করুন")
                        }
                        if (macroSteps.isNotEmpty()) {
                            OutlinedButton(
                                onClick = onStopMacroRecording,
                                modifier = Modifier.height(48.dp)
                            ) {
                                Text("সেভ (${macroSteps.size})", color = CyanAccent)
                            }
                        }
                    }
                }
            }
        }

        // Quick Natural Teaching / Correction Bar
        item {
            ObsidianCard {
                Text("সহজ বাংলায় এজেন্টকে শেখান", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = naturalTeachInput,
                    onValueChange = { naturalTeachInput = it },
                    placeholder = {
                        Text(
                            "যেমন: মনে রাখবে ডেলিভারি চার্জ ঢাকার ভেতরে ৬০ টাকা\nবা: সংশোধন করো: স্যার বলার বদলে বস বলবে",
                            color = TextSecondary
                        )
                    },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("natural_teach_input")
                )
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = {
                        val text = naturalTeachInput.trim()
                        if (text.isNotEmpty()) {
                            val saved = onTeachNaturalText(text)
                            if (saved) {
                                naturalTeachInput = ""
                            }
                        }
                    },
                    enabled = naturalTeachInput.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = IndigoAccent, contentColor = TextPrimary),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("save_natural_teach_button")
                ) {
                    Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("শিখে রাখো (আগের নিয়ম অক্ষত থাকবে)")
                }
            }
        }

        // Backup & Restore JSON
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        val json = onExportJson()
                        onCopyText(json)
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "application/json"
                            putExtra(Intent.EXTRA_SUBJECT, "AI Operator Training Memory Backup")
                            putExtra(Intent.EXTRA_TEXT, json)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        runCatching {
                            context.startActivity(
                                Intent.createChooser(shareIntent, "মেমোরি ব্যাকআপ শেয়ার করুন")
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                        onShowMessage("মেমোরি ব্যাকআপ JSON ক্লিপবোর্ডে কপি ও শেয়ার করা হয়েছে।")
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("export_memory_json_button")
                ) {
                    Icon(Icons.Default.Upload, contentDescription = null, tint = CyanAccent, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("📤 ব্যাকআপ JSON", color = CyanAccent, maxLines = 1)
                }
                OutlinedButton(
                    onClick = { showImportDialog = true },
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("import_memory_json_button")
                ) {
                    Icon(Icons.Default.Download, contentDescription = null, tint = EmeraldReady, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("📥 রিস্টোর JSON", color = EmeraldReady, maxLines = 1)
                }
            }
        }

        // Category Filter Chips
        item {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                FilterChip(
                    selected = selectedFilter == null,
                    onClick = { selectedFilter = null },
                    label = { Text("সব (${memories.size})") },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = CyanAccent.copy(alpha = 0.22f),
                        selectedLabelColor = CyanAccent
                    )
                )
                MemoryCategory.entries.forEach { cat ->
                    val count = memories.count { it.category == cat }
                    FilterChip(
                        selected = selectedFilter == cat,
                        onClick = { selectedFilter = cat },
                        label = { Text("${cat.banglaLabel} ($count)") },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = IndigoAccent.copy(alpha = 0.28f),
                            selectedLabelColor = TextPrimary
                        )
                    )
                }
            }
        }

        if (filtered.isEmpty()) {
            item {
                ObsidianCard {
                    Text(
                        "এখনো কোনো ট্রেইনিং মেমোরি যোগ করা হয়নি। উপরে '+ নতুন নিয়ম / শর্টকাট' অথবা মুখে 'মনে রাখবে...' বলে এজেন্টকে শেখান!",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextSecondary
                    )
                }
            }
        } else {
            items(filtered, key = { it.id }) { item ->
                val accent = when (item.category) {
                    MemoryCategory.STANDING_RULE -> EmeraldReady
                    MemoryCategory.CUSTOM_WORKFLOW -> CyanAccent
                    MemoryCategory.CORRECTION -> AmberWarn
                }
                ObsidianCard(
                    containerColor = ObsidianSurfaceHigh,
                    borderColor = if (item.enabled) accent.copy(alpha = 0.4f) else TextSecondary.copy(alpha = 0.2f),
                    contentPadding = PaddingValues(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        StatusPill(label = item.category.badgeCode, accent = accent)
                        Switch(
                            checked = item.enabled,
                            onCheckedChange = { checked -> onToggleMemory(item.id, checked) },
                            modifier = Modifier.testTag("toggle_memory_${item.id}")
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        item.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (item.enabled) TextPrimary else TextSecondary
                    )
                    if (item.triggerPhrase.isNotBlank()) {
                        Text(
                            text = if (item.category == MemoryCategory.CUSTOM_WORKFLOW) {
                                "আমি যখন বলবো: \"${item.triggerPhrase}\""
                            } else {
                                "সংশোধন লক্ষ্য: ${item.triggerPhrase}"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = CyanAccent
                        )
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        item.content,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (item.enabled) TextPrimary else TextSecondary
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (item.macroSteps.isNotEmpty()) {
                            StatusPill(label = "${item.macroSteps.size} ধাপ ম্যাক্রো", accent = IndigoAccent)
                        } else {
                            Spacer(Modifier.width(4.dp))
                        }
                        Row {
                            if (item.macroSteps.isNotEmpty()) {
                                IconButton(
                                    onClick = { onReplayMacro(item) },
                                    modifier = Modifier.testTag("replay_macro_${item.id}")
                                ) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = "Replay macro", tint = EmeraldReady)
                                }
                            }
                            IconButton(
                                onClick = { editingItem = item },
                                modifier = Modifier.testTag("edit_memory_${item.id}")
                            ) {
                                Icon(Icons.Default.Edit, contentDescription = "Edit rule", tint = CyanAccent)
                            }
                            IconButton(
                                onClick = { onDeleteMemory(item.id) },
                                modifier = Modifier.testTag("delete_memory_${item.id}")
                            ) {
                                Icon(Icons.Default.DeleteOutline, contentDescription = "Delete rule", tint = CrimsonStop)
                            }
                        }
                    }
                }
            }
        }
    }

    if (macroPendingSaveDialog && macroSteps.isNotEmpty()) {
        var macroTitle by remember { mutableStateOf("") }
        var macroTrigger by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = onDismissMacroSave,
            containerColor = ObsidianSurfaceHigh,
            title = { Text("ম্যাক্রো ওয়ার্কফ্লো সেভ করুন", color = TextPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = macroTrigger,
                        onValueChange = { macroTrigger = it },
                        label = { Text("বাংলা ভয়েস ট্রিগার (যেমন: স্ট্যাটাস দাও)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = macroTitle,
                        onValueChange = { macroTitle = it },
                        label = { Text("শিরোনাম (ঐচ্ছিক)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("রেকর্ড করা ধাপ (${macroSteps.size}):", style = MaterialTheme.typography.labelSmall, color = CyanAccent)
                    macroSteps.take(8).forEachIndexed { idx, step ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            OutlinedTextField(
                                value = step.text.ifBlank { step.shortLabel() },
                                onValueChange = { edited ->
                                    onUpdateMacroStep(idx, step.copy(text = edited))
                                },
                                label = { Text("${idx + 1}. ${step.actionType}") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(onClick = { onDeleteMacroStep(idx) }) {
                                Icon(Icons.Default.DeleteOutline, contentDescription = "ধাপ মুছুন", tint = CrimsonStop)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onSaveMacroWorkflow(
                            macroTitle.ifBlank { macroTrigger.ifBlank { "ম্যাক্রো ${macroSteps.size} ধাপ" } },
                            macroTrigger.ifBlank { macroTitle }
                        )
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = ObsidianBg)
                ) { Text("সেভ করুন") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = onClearMacroDraft) { Text("বাতিল", color = CrimsonStop) }
                    TextButton(onClick = onDismissMacroSave) { Text("পরে", color = TextSecondary) }
                }
            }
        )
    }

    if (showCreateDialog) {
        MemoryEditorDialog(
            initialItem = null,
            onDismiss = { showCreateDialog = false },
            onSave = { cat, title, trigger, content ->
                onAddMemory(cat, title, trigger, content)
                showCreateDialog = false
            }
        )
    }

    editingItem?.let { current ->
        MemoryEditorDialog(
            initialItem = current,
            onDismiss = { editingItem = null },
            onSave = { cat, title, trigger, content ->
                onUpdateMemory(
                    current.copy(
                        category = cat,
                        title = title,
                        triggerPhrase = trigger,
                        content = content
                    )
                )
                editingItem = null
            }
        )
    }

    if (showImportDialog) {
        var jsonInput by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showImportDialog = false },
            containerColor = ObsidianSurfaceHigh,
            title = { Text("মেমোরি রিস্টোর (Import JSON)", color = TextPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            importFileLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                            showImportDialog = false
                        },
                        modifier = Modifier.fillMaxWidth().height(48.dp)
                    ) {
                        Text("ফাইল থেকে JSON বাছুন", color = CyanAccent)
                    }
                    OutlinedTextField(
                        value = jsonInput,
                        onValueChange = { jsonInput = it },
                        label = { Text("অথবা ব্যাকআপ JSON এখানে পেস্ট করুন") },
                        minLines = 4,
                        maxLines = 8,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val count = onImportJson(jsonInput)
                        onShowMessage(
                            if (count > 0) "$count টি মেমোরি সফলভাবে রিস্টোর হয়েছে!" else "সঠিক ব্যাকআপ JSON পাওয়া যায়নি।"
                        )
                        showImportDialog = false
                    },
                    enabled = jsonInput.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = ObsidianBg)
                ) { Text("মার্জ ও রিস্টোর") }
            },
            dismissButton = {
                TextButton(onClick = { showImportDialog = false }) { Text("বাতিল", color = TextSecondary) }
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MemoryEditorDialog(
    initialItem: AgentMemoryItem?,
    onDismiss: () -> Unit,
    onSave: (MemoryCategory, String, String, String) -> Unit
) {
    var category by remember { mutableStateOf(initialItem?.category ?: MemoryCategory.STANDING_RULE) }
    var title by remember { mutableStateOf(initialItem?.title.orEmpty()) }
    var trigger by remember { mutableStateOf(initialItem?.triggerPhrase.orEmpty()) }
    var content by remember { mutableStateOf(initialItem?.content.orEmpty()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ObsidianSurfaceHigh,
        title = {
            Text(
                if (initialItem == null) "নতুন ট্রেইনিং মেমোরি" else "মেমোরি সম্পাদনা করুন",
                color = TextPrimary
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    MemoryCategory.entries.forEach { cat ->
                        FilterChip(
                            selected = category == cat,
                            onClick = { category = cat },
                            label = { Text(cat.banglaLabel) }
                        )
                    }
                }
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("শিরোনাম (সংক্ষিপ্ত নাম)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (category == MemoryCategory.CUSTOM_WORKFLOW || category == MemoryCategory.CORRECTION) {
                    OutlinedTextField(
                        value = trigger,
                        onValueChange = { trigger = it },
                        label = {
                            Text(
                                if (category == MemoryCategory.CUSTOM_WORKFLOW) {
                                    "আমি যখন বলবো (Trigger Phrase)"
                                } else {
                                    "আগের ভুল আচরণ (X)"
                                }
                            )
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = {
                        Text(
                            if (category == MemoryCategory.CUSTOM_WORKFLOW) {
                                "এজেন্ট যা করবে / বলবে (Step-by-Step নির্দেশ)"
                            } else {
                                "বিস্তারিত নিয়ম / সঠিক তথ্য"
                            }
                        )
                    },
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(category, title, trigger, content) },
                enabled = content.isNotBlank() &&
                    (category != MemoryCategory.CUSTOM_WORKFLOW || trigger.isNotBlank()),
                colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = ObsidianBg)
            ) { Text("সেভ করুন") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("বাতিল", color = TextSecondary) }
        }
    )
}

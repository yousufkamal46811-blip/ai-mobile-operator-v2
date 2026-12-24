package com.iqoo.aioperator.ui.screens

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.iqoo.aioperator.data.ClipboardEntry
import com.iqoo.aioperator.data.VaultMacro
import com.iqoo.aioperator.ui.theme.AmberWarn
import com.iqoo.aioperator.ui.theme.CyanAccent
import com.iqoo.aioperator.ui.theme.EmeraldReady
import com.iqoo.aioperator.ui.theme.IndigoAccent
import com.iqoo.aioperator.ui.theme.ObsidianBg
import com.iqoo.aioperator.ui.theme.ObsidianCard
import com.iqoo.aioperator.ui.theme.ObsidianSurfaceHigh
import com.iqoo.aioperator.ui.theme.StatusPill
import com.iqoo.aioperator.ui.theme.TextPrimary
import com.iqoo.aioperator.ui.theme.TextSecondary

@Composable
fun ClipboardVaultScreen(
    clipboardItems: List<ClipboardEntry>,
    clipboardResult: String,
    clipboardBusy: Boolean,
    vaultMacros: List<VaultMacro>,
    vaultUnlocked: Boolean,
    onCaptureClip: () -> Unit,
    onTogglePin: (ClipboardEntry) -> Unit,
    onDeleteClip: (Long) -> Unit,
    onCopyText: (String) -> Unit,
    onTransformClips: (List<ClipboardEntry>, String) -> Unit,
    onClearUnpinned: () -> Unit,
    onSetVaultUnlocked: (Boolean) -> Unit,
    onDecryptMacro: (VaultMacro) -> String,
    onSaveVaultMacro: (title: String, category: String, value: String, shortcut: String) -> Unit,
    onDeleteVaultMacro: (Long) -> Unit,
    onShowMessage: (String) -> Unit
) {
    val context = LocalContext.current
    val selectedIds = remember { mutableStateListOf<Long>() }
    var transformInstruction by remember { mutableStateOf("সাজিয়ে সুন্দর বাংলায় একসাথে ফরম্যাট করো") }
    var showAddMacro by remember { mutableStateOf(false) }

    fun triggerBiometricUnlock() {
        val activity = context as? FragmentActivity
        if (activity == null) {
            onSetVaultUnlocked(true)
            return
        }
        val manager = BiometricManager.from(activity)
        val authenticators = BiometricManager.Authenticators.BIOMETRIC_WEAK or
            BiometricManager.Authenticators.DEVICE_CREDENTIAL
        if (manager.canAuthenticate(authenticators) != BiometricManager.BIOMETRIC_SUCCESS) {
            // Device has no biometric/PIN enrolled yet — inform user and allow session unlock.
            onShowMessage("ডিভাইসে Biometric/PIN সেট করা নেই — সেশন ভল্ট খোলা হলো।")
            onSetVaultUnlocked(true)
            return
        }
        val executor = ContextCompat.getMainExecutor(activity)
        val prompt = BiometricPrompt(
            activity,
            executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onSetVaultUnlocked(true)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    onShowMessage("Vault আনলক বাতিল: $errString")
                }
            }
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("AI Operator Encrypted Vault")
            .setSubtitle("পেমেন্ট টেমপ্লেট ও ম্যাক্রো দেখতে আনলক করুন")
            .setAllowedAuthenticators(authenticators)
            .build()
        prompt.authenticate(info)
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
                Text("ক্লিপ ও ভল্ট (AES-GCM)", style = MaterialTheme.typography.headlineSmall)
                Text(
                    "২৫-আইটেম মাল্টি-ক্লিপবোর্ড কম্বাইনার ও Biometric এনক্রিপ্টেড ভল্ট",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        // Multi-Clipboard Combiner
        item {
            ObsidianCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Multi-Clipboard (${clipboardItems.size}/25)", style = MaterialTheme.typography.titleMedium)
                    Row {
                        TextButton(onClick = onCaptureClip) {
                            Icon(Icons.Default.ContentPaste, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("ক্যাপচার", color = CyanAccent)
                        }
                        TextButton(onClick = onClearUnpinned) {
                            Text("ক্লিয়ার", color = TextSecondary)
                        }
                    }
                }
                OutlinedTextField(
                    value = transformInstruction,
                    onValueChange = { transformInstruction = it },
                    label = { Text("AI মার্জ / অনুবাদ নির্দেশ") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val chosen = clipboardItems.filter { it.id in selectedIds }
                            onTransformClips(chosen, transformInstruction)
                        },
                        enabled = !clipboardBusy,
                        colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = ObsidianBg),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("merge_clipboard_button")
                    ) {
                        if (clipboardBusy) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), color = ObsidianBg, strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Default.AutoFixHigh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("মার্জ ও কপি")
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            val chosen = clipboardItems.filter { it.id in selectedIds }
                            onTransformClips(chosen, "Translate cleanly to English.")
                        },
                        modifier = Modifier.height(48.dp)
                    ) {
                        Text("EN")
                    }
                }
                if (clipboardResult.isNotBlank()) {
                    Spacer(Modifier.height(10.dp))
                    ObsidianCard(containerColor = ObsidianSurfaceHigh, contentPadding = PaddingValues(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("মার্জড ফলাফল", style = MaterialTheme.typography.labelMedium, color = EmeraldReady)
                            IconButton(onClick = { onCopyText(clipboardResult) }) {
                                Icon(Icons.Default.ContentCopy, contentDescription = "Copy merged", tint = CyanAccent)
                            }
                        }
                        Text(clipboardResult, style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                    }
                }
            }
        }

        items(clipboardItems, key = { it.id }) { clip ->
            val checked = clip.id in selectedIds
            ObsidianCard(containerColor = ObsidianSurfaceHigh, contentPadding = PaddingValues(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = checked,
                        onCheckedChange = {
                            if (checked) selectedIds.remove(clip.id) else selectedIds.add(clip.id)
                        }
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        StatusPill(label = clip.label, accent = if (clip.isPinned) AmberWarn else IndigoAccent)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            clip.content,
                            style = MaterialTheme.typography.bodySmall,
                            color = TextPrimary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(onClick = { onTogglePin(clip) }) {
                        Icon(
                            Icons.Default.PushPin,
                            contentDescription = "Pin clip",
                            tint = if (clip.isPinned) AmberWarn else TextSecondary
                        )
                    }
                    IconButton(onClick = { onCopyText(clip.content) }) {
                        Icon(Icons.Default.ContentCopy, contentDescription = "Copy clip", tint = CyanAccent)
                    }
                    IconButton(onClick = { onDeleteClip(clip.id) }) {
                        Icon(Icons.Default.DeleteOutline, contentDescription = "Delete clip", tint = TextSecondary)
                    }
                }
            }
        }

        // Biometric Encrypted Vault
        item {
            Spacer(Modifier.height(6.dp))
            ObsidianCard(borderColor = if (vaultUnlocked) EmeraldReady.copy(alpha = 0.6f) else AmberWarn.copy(alpha = 0.6f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            if (vaultUnlocked) Icons.Default.LockOpen else Icons.Default.Lock,
                            contentDescription = null,
                            tint = if (vaultUnlocked) EmeraldReady else AmberWarn
                        )
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text("Biometric Vault", style = MaterialTheme.typography.titleMedium)
                            Text("Android Keystore AES-256/GCM", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                        }
                    }
                    if (vaultUnlocked) {
                        Row {
                            IconButton(onClick = { showAddMacro = true }, modifier = Modifier.testTag("add_vault_macro_button")) {
                                Icon(Icons.Default.Add, contentDescription = "Add Vault Macro", tint = CyanAccent)
                            }
                            TextButton(onClick = { onSetVaultUnlocked(false) }) {
                                Text("লক", color = AmberWarn)
                            }
                        }
                    } else {
                        Button(
                            onClick = { triggerBiometricUnlock() },
                            colors = ButtonDefaults.buttonColors(containerColor = AmberWarn, contentColor = ObsidianBg),
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("unlock_vault_button")
                        ) {
                            Icon(Icons.Default.Fingerprint, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("আনলক")
                        }
                    }
                }
            }
        }

        if (vaultUnlocked) {
            items(vaultMacros, key = { it.id }) { m ->
                val decrypted = remember(m.id, m.encryptedValue) { onDecryptMacro(m) }
                ObsidianCard(containerColor = ObsidianSurfaceHigh, contentPadding = PaddingValues(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(m.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Spacer(Modifier.width(8.dp))
                                StatusPill(label = m.category, accent = EmeraldReady)
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(decrypted, style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                        }
                        IconButton(onClick = { onCopyText(decrypted) }) {
                            Icon(Icons.Default.ContentCopy, contentDescription = "Copy vault macro", tint = CyanAccent)
                        }
                        IconButton(onClick = { onDeleteVaultMacro(m.id) }) {
                            Icon(Icons.Default.DeleteOutline, contentDescription = "Delete vault macro", tint = TextSecondary)
                        }
                    }
                }
            }
        }
    }

    if (showAddMacro) {
        var title by remember { mutableStateOf("") }
        var category by remember { mutableStateOf("Payment") }
        var value by remember { mutableStateOf("") }
        var shortcut by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAddMacro = false },
            containerColor = ObsidianSurfaceHigh,
            title = { Text("নতুন Vault টেমপ্লেট", color = TextPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("শিরোনাম") }, singleLine = true)
                    OutlinedTextField(value = category, onValueChange = { category = it }, label = { Text("ক্যাটাগরি (Payment/Courier/Macro)") }, singleLine = true)
                    OutlinedTextField(value = value, onValueChange = { value = it }, label = { Text("এনক্রিপ্ট করার তথ্য") }, maxLines = 4)
                    OutlinedTextField(value = shortcut, onValueChange = { shortcut = it }, label = { Text("ভয়েস শর্টকাট") }, singleLine = true)
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onSaveVaultMacro(title, category, value, shortcut)
                        showAddMacro = false
                    },
                    enabled = title.isNotBlank() && value.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = ObsidianBg)
                ) { Text("সেভ করুন") }
            },
            dismissButton = {
                TextButton(onClick = { showAddMacro = false }) { Text("বাতিল", color = TextSecondary) }
            }
        )
    }
}

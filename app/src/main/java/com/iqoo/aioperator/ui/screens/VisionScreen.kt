package com.iqoo.aioperator.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Screenshot
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.iqoo.aioperator.data.OperatorSettings
import com.iqoo.aioperator.data.PermissionSnapshot
import com.iqoo.aioperator.data.SomAnnotatedFrame
import com.iqoo.aioperator.data.VisionOcrResult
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

@Composable
fun VisionScreen(
    latestFrame: SomAnnotatedFrame?,
    ocrResult: VisionOcrResult?,
    ocrBusy: Boolean,
    onCaptureSom: () -> Unit,
    onTranslateLatestSom: () -> Unit,
    onPickPhotoUri: (android.net.Uri) -> Unit,
    onCopyText: (String) -> Unit,
    settings: OperatorSettings = OperatorSettings(),
    permissions: PermissionSnapshot = PermissionSnapshot(),
    screenCopyBubbleRunning: Boolean = false,
    onToggleScreenCopyBubble: (Boolean) -> Unit = {},
    onScanScreenNow: () -> Unit = {},
    onFixAccessibility: () -> Unit = {},
    onFixOverlay: () -> Unit = {},
    onFixBattery: () -> Unit = {}
) {
    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) onPickPhotoUri(uri)
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("স্ক্যান ও ভিশন (SoM)", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "Set-of-Mark ট্যাগিং, OCR ও Bangla ↔ English অনুবাদ",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                StatusPill(
                    label = "${latestFrame?.elements?.size ?: 0} TAGS",
                    accent = CyanAccent
                )
            }
        }

        // Smart Screen Text Select & Copy Card (Clean English UI)
        item {
            SmartScreenCopyCard(
                bubbleActive = screenCopyBubbleRunning || settings.screenCopyFloatingEnabled,
                permissions = permissions,
                onToggleBubble = onToggleScreenCopyBubble,
                onScanNow = onScanScreenNow,
                onFixAccessibility = onFixAccessibility,
                onFixOverlay = onFixOverlay,
                onFixBattery = onFixBattery
            )
        }

        // Actions Row
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onCaptureSom,
                    colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = ObsidianBg),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("capture_som_button")
                ) {
                    Icon(Icons.Default.Screenshot, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("SoM স্ক্যান")
                }

                OutlinedButton(
                    onClick = {
                        photoPicker.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                        .testTag("pick_ocr_photo_button")
                ) {
                    Icon(Icons.Default.PhotoLibrary, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("গ্যালারি OCR")
                }
            }
        }

        // SoM Preview Canvas
        item {
            ObsidianCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("SoM Visual Preview", style = MaterialTheme.typography.titleMedium)
                    OutlinedButton(
                        onClick = onTranslateLatestSom,
                        enabled = latestFrame != null && !ocrBusy,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("translate_som_button")
                    ) {
                        Icon(Icons.Default.Translate, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("অনুবাদ")
                    }
                }
                Spacer(Modifier.height(10.dp))

                val bmp = latestFrame?.annotatedBitmap
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "Annotated Set-of-Mark screenshot preview",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(300.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(ObsidianBg)
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Package: ${latestFrame.activePackage.ifBlank { "unknown" }} • ${latestFrame.screenWidth}x${latestFrame.screenHeight}",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextSecondary
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(170.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(ObsidianSurfaceHigh),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                Icons.Default.Screenshot,
                                contentDescription = null,
                                tint = CyanAccent.copy(alpha = 0.7f),
                                modifier = Modifier.size(40.dp)
                            )
                            Spacer(Modifier.height(8.dp))
                            Text("এখনো কোনো স্ক্রিন স্ক্যান হয়নি", style = MaterialTheme.typography.titleSmall)
                            Text("উপরে SoM স্ক্যান অথবা গ্যালারি OCR চাপুন", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        // Loading indicator
        if (ocrBusy) {
            item {
                ObsidianCard {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            color = CyanAccent,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(Modifier.width(12.dp))
                        Text("Gemini Vision OCR ও অনুবাদ চলছে...", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }

        // OCR Result
        if (ocrResult != null) {
            item {
                ObsidianCard(borderColor = CyanAccent.copy(alpha = 0.55f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("OCR ও অনুবাদ ফলাফল", style = MaterialTheme.typography.titleMedium)
                        IconButton(
                            onClick = {
                                onCopyText("${ocrResult.summary}\n\n${ocrResult.translation}\n\n${ocrResult.rawText}")
                            },
                            modifier = Modifier.testTag("copy_ocr_button")
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = "Copy OCR", tint = CyanAccent)
                        }
                    }
                    Text("সারসংক্ষেপ", style = MaterialTheme.typography.labelMedium, color = CyanAccent)
                    Text(ocrResult.summary.ifBlank { "-" }, style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(8.dp))
                    Text("অনুবাদ", style = MaterialTheme.typography.labelMedium, color = IndigoAccent)
                    Text(ocrResult.translation.ifBlank { "-" }, style = MaterialTheme.typography.bodyMedium)
                    if (ocrResult.rawText.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text("মূল লেখা (OCR)", style = MaterialTheme.typography.labelMedium, color = TextSecondary)
                        Text(ocrResult.rawText, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        // Tag Lookup Inspector
        val elements = latestFrame?.elements.orEmpty()
        if (elements.isNotEmpty()) {
            item {
                Text("Mapped UI Nodes ([1..${elements.size}])", style = MaterialTheme.typography.titleMedium)
            }
            items(elements.take(35), key = { it.tagId }) { el ->
                val accent = when {
                    el.password -> CrimsonStop
                    el.editable -> AmberWarn
                    el.clickable -> CyanAccent
                    else -> IndigoAccent
                }
                ObsidianCard(
                    containerColor = ObsidianSurfaceHigh,
                    contentPadding = PaddingValues(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        StatusPill(label = "[${el.tagId}]", accent = accent)
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                el.labelSummary,
                                style = MaterialTheme.typography.bodyMedium,
                                color = TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "${el.className.substringAfterLast('.')} • (${el.bounds.centerX()},${el.bounds.centerY()})",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SmartScreenCopyCard(
    bubbleActive: Boolean,
    permissions: PermissionSnapshot,
    onToggleBubble: (Boolean) -> Unit,
    onScanNow: () -> Unit,
    onFixAccessibility: () -> Unit,
    onFixOverlay: () -> Unit,
    onFixBattery: () -> Unit
) {
    val allReady = permissions.accessibilityEnabled &&
        permissions.overlayEnabled &&
        permissions.batteryOptimizedIgnored

    ObsidianCard(
        borderColor = if (allReady) EmeraldReady.copy(alpha = 0.5f) else CyanAccent.copy(alpha = 0.55f)
    ) {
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
                    imageVector = Icons.Default.TextFields,
                    contentDescription = "Smart Screen Text Select and Copy",
                    tint = CyanAccent,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(Modifier.width(8.dp))
                Column {
                    Text(
                        "Smart Screen Text Select & Copy",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = TextPrimary
                    )
                    Text(
                        "Select & copy Bangla or English text from any app or image",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                }
            }
            StatusPill(
                label = if (allReady) "READY" else "SETUP",
                accent = if (allReady) EmeraldReady else AmberWarn
            )
        }

        Spacer(Modifier.height(12.dp))

        // Floating bubble toggle row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(ObsidianSurfaceHigh)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(
                    "Floating Screen Copy Button",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextPrimary
                )
                Text(
                    "Dock a semi-transparent TXT pill on the right edge",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary
                )
            }
            Switch(
                checked = bubbleActive,
                onCheckedChange = onToggleBubble,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = ObsidianBg,
                    checkedTrackColor = CyanAccent
                ),
                modifier = Modifier.testTag("screen_copy_bubble_switch")
            )
        }

        Spacer(Modifier.height(10.dp))

        Button(
            onClick = onScanNow,
            colors = ButtonDefaults.buttonColors(
                containerColor = CyanAccent,
                contentColor = ObsidianBg
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .testTag("scan_screen_now_button")
        ) {
            Icon(
                imageVector = Icons.Default.ContentCopy,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text("Scan Screen Now", fontWeight = FontWeight.SemiBold)
        }

        Spacer(Modifier.height(10.dp))
        Text(
            "Tip: Pull down Quick Settings and add the \"Screen Copy\" tile for instant 1-tap text capture anywhere.",
            style = MaterialTheme.typography.labelSmall,
            color = TextSecondary
        )

        Spacer(Modifier.height(12.dp))
        HorizontalDivider(color = ObsidianBorder)
        Spacer(Modifier.height(10.dp))

        Text(
            "OriginOS Stability Checklist",
            style = MaterialTheme.typography.titleSmall,
            color = TextPrimary
        )
        Spacer(Modifier.height(8.dp))

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            StabilityChecklistRow(
                label = "Accessibility Service",
                granted = permissions.accessibilityEnabled,
                onFix = onFixAccessibility,
                testTag = "fix_a11y_checklist_button"
            )
            StabilityChecklistRow(
                label = "Display Over Other Apps (Overlay)",
                granted = permissions.overlayEnabled,
                onFix = onFixOverlay,
                testTag = "fix_overlay_checklist_button"
            )
            StabilityChecklistRow(
                label = "Ignore Battery Optimizations",
                granted = permissions.batteryOptimizedIgnored,
                onFix = onFixBattery,
                testTag = "fix_battery_checklist_button"
            )
        }
    }
}

@Composable
private fun StabilityChecklistRow(
    label: String,
    granted: Boolean,
    onFix: () -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(ObsidianSurfaceHigh)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f)
        ) {
            Icon(
                imageVector = if (granted) Icons.Default.CheckCircle else Icons.Default.Warning,
                contentDescription = if (granted) "Granted" else "Missing",
                tint = if (granted) EmeraldReady else AmberWarn,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                label,
                style = MaterialTheme.typography.bodySmall,
                color = TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(6.dp))
        if (granted) {
            StatusPill(label = "Granted", accent = EmeraldReady)
        } else {
            OutlinedButton(
                onClick = onFix,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                modifier = Modifier
                    .height(48.dp)
                    .testTag(testTag)
            ) {
                Text("Missing • Fix", style = MaterialTheme.typography.labelMedium, color = AmberWarn)
            }
        }
    }
}

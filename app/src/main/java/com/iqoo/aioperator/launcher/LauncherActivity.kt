package com.iqoo.aioperator.launcher

import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Chat
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Phone
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.MainActivity
import com.iqoo.aioperator.agent.LocalActionRouter
import com.iqoo.aioperator.core.OperatorContainer
import com.iqoo.aioperator.data.AgentRunState
import com.iqoo.aioperator.data.LiveSessionState
import com.iqoo.aioperator.ui.theme.AmberWarn
import com.iqoo.aioperator.ui.theme.CyanAccent
import com.iqoo.aioperator.ui.theme.EmeraldReady
import com.iqoo.aioperator.ui.theme.ObsidianBg
import com.iqoo.aioperator.ui.theme.ObsidianSurface
import com.iqoo.aioperator.ui.theme.ObsidianSurfaceHigh
import com.iqoo.aioperator.ui.theme.OperatorTheme
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class InstalledAppEntry(
    val label: String,
    val packageName: String
)

private data class QuickDockItem(
    val label: String,
    val icon: ImageVector,
    val packages: List<String>,
    val isDashboard: Boolean = false
)

/**
 * Optional 24/7 Immortal Bangla AI Home Screen Launcher.
 * Disabled by default in AndroidManifest.xml and enabled explicitly from Settings.
 */
class LauncherActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = OperatorContainer.getInstance(applicationContext)

        setContent {
            OperatorTheme {
                AiHomeLauncherScreen(
                    container = container,
                    onOpenDashboard = {
                        startActivity(
                            Intent(this, MainActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            }
                        )
                    }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        com.iqoo.aioperator.voice.VoiceSessionCoordinator.onActivityStarted()
    }

    override fun onStop() {
        com.iqoo.aioperator.voice.VoiceSessionCoordinator.onActivityStopped()
        super.onStop()
    }
}

@Composable
private fun AiHomeLauncherScreen(
    container: OperatorContainer,
    onOpenDashboard: () -> Unit
) {
    val context = LocalContext.current
    val agentState by container.taskRunner.state.collectAsState()
    val voiceState by container.voiceEngine.state.collectAsState()
    val keyStats by container.keyPool.stats.collectAsState()
    val partial by container.voiceEngine.partialTranscript.collectAsState()

    var clockText by remember { mutableStateOf("") }
    var dateText by remember { mutableStateOf("") }
    var batteryPct by remember { mutableIntStateOf(100) }
    var showDrawer by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }

    BackHandler(enabled = true) {
        if (showDrawer) showDrawer = false
    }

    LaunchedEffect(Unit) {
        while (true) {
            val now = Date()
            clockText = SimpleDateFormat("hh:mm", Locale.US).format(now)
            dateText = SimpleDateFormat("EEEE, d MMM", Locale.US).format(now)
            val bm = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val lvl = bm?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = bm?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            if (lvl >= 0 && scale > 0) batteryPct = (lvl * 100) / scale
            delay(15_000L)
        }
    }

    val installedApps = remember(showDrawer) {
        if (!showDrawer) emptyList()
        else {
            val pm = context.packageManager
            val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            runCatching { pm.queryIntentActivities(main, 0) }
                .getOrDefault(emptyList())
                .mapNotNull { ri ->
                    val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                    val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg)
                    InstalledAppEntry(label, pkg)
                }
                .distinctBy { it.packageName }
                .sortedBy { it.label.lowercase() }
        }
    }

    val filteredApps = remember(installedApps, searchQuery) {
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) installedApps
        else installedApps.filter { it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q) }
    }

    val pulse = rememberInfiniteTransition(label = "launcherOrb")
    val scale by pulse.animateFloat(
        initialValue = 0.96f,
        targetValue = 1.07f,
        animationSpec = infiniteRepeatable(tween(1500, easing = LinearEasing), RepeatMode.Reverse),
        label = "orbScale"
    )

    val quickApps = remember {
        listOf(
            QuickDockItem("WhatsApp", Icons.Rounded.Chat, listOf("com.whatsapp", "com.whatsapp.w4b")),
            QuickDockItem("Messenger", Icons.Rounded.Sms, listOf("com.facebook.orca")),
            QuickDockItem("Chrome", Icons.Rounded.Language, listOf("com.android.chrome")),
            QuickDockItem("ক্যামেরা", Icons.Rounded.CameraAlt, listOf("com.android.camera", "com.vivo.camera", "com.google.android.GoogleCamera")),
            QuickDockItem("ফোন", Icons.Rounded.Phone, listOf("com.android.dialer", "com.google.android.dialer")),
            QuickDockItem("ড্যাশবোর্ড", Icons.Rounded.Dashboard, emptyList(), isDashboard = true)
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(ObsidianBg, ObsidianSurface, ObsidianBg)
                )
            )
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Top bar: Clock + Battery + Status pill
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = RoundedCornerShape(99.dp),
                        color = ObsidianSurfaceHigh,
                        border = BorderStroke(1.dp, EmeraldReady.copy(alpha = 0.45f))
                    ) {
                        Text(
                            text = "🔑 কী: ${keyStats.ready}/${keyStats.total}",
                            style = MaterialTheme.typography.labelMedium,
                            color = EmeraldReady,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(99.dp),
                        color = ObsidianSurfaceHigh,
                        border = BorderStroke(1.dp, CyanAccent.copy(alpha = 0.35f))
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.BatteryChargingFull,
                                contentDescription = "ব্যাটারি",
                                tint = CyanAccent,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = "$batteryPct%",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))
                Text(
                    text = clockText.ifBlank { "12:00" },
                    style = MaterialTheme.typography.displayLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = dateText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                val statusMsg = when (agentState) {
                    is AgentRunState.Running -> (agentState as AgentRunState.Running).thought
                    is AgentRunState.PausedForHuman -> "⚠ যাচাই প্রয়োজন"
                    else -> when {
                        partial.isNotBlank() -> "🎙 $partial"
                        voiceState is LiveSessionState.Listening -> (voiceState as LiveSessionState.Listening).statusText
                        voiceState is LiveSessionState.Speaking -> (voiceState as LiveSessionState.Speaking).transcript.take(48)
                        else -> "২৪/৭ প্রস্তুত — 'জিনি' বলুন বা অরবে ট্যাপ করুন"
                    }
                }
                Surface(
                    shape = RoundedCornerShape(99.dp),
                    color = ObsidianSurfaceHigh,
                    border = BorderStroke(
                        1.dp,
                        if (agentState is AgentRunState.PausedForHuman) AmberWarn else CyanAccent.copy(alpha = 0.45f)
                    )
                ) {
                    Text(
                        text = statusMsg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
            }

            // Center glowing "জিনি" voice orb
            Box(
                modifier = Modifier
                    .size(156.dp)
                    .scale(if (voiceState is LiveSessionState.Listening || voiceState is LiveSessionState.Speaking) scale else 1f)
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                CyanAccent.copy(alpha = 0.52f),
                                CyanAccent.copy(alpha = 0.14f),
                                ObsidianBg
                            )
                        )
                    )
                    .testTag("launcher_voice_orb")
                    .clickable {
                        container.voiceEngine.startActiveListening("জি বস, বলুন...")
                    },
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    modifier = Modifier.size(96.dp),
                    shape = CircleShape,
                    color = ObsidianSurfaceHigh,
                    border = BorderStroke(2.dp, CyanAccent)
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Mic,
                            contentDescription = "জিনি ভয়েস",
                            tint = CyanAccent,
                            modifier = Modifier.size(34.dp)
                        )
                        Text(
                            text = "জিনি",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            // Bottom pinned quick apps + All Apps drawer button
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(176.dp)
                ) {
                    items(quickApps) { item ->
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(80.dp)
                                .clickable {
                                    if (item.isDashboard) {
                                        onOpenDashboard()
                                    } else {
                                        val ok = LocalActionRouter.launchFirstAvailablePackage(context, item.packages)
                                        if (!ok && item.label == "ফোন") {
                                            runCatching {
                                                context.startActivity(Intent(Intent.ACTION_DIAL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                            }
                                        }
                                    }
                                },
                            shape = RoundedCornerShape(18.dp),
                            color = ObsidianSurfaceHigh,
                            border = BorderStroke(
                                1.dp,
                                if (item.isDashboard) CyanAccent.copy(alpha = 0.65f) else CyanAccent.copy(alpha = 0.2f)
                            )
                        ) {
                            Column(
                                modifier = Modifier.padding(8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center
                            ) {
                                Icon(
                                    imageVector = item.icon,
                                    contentDescription = item.label,
                                    tint = if (item.isDashboard) CyanAccent else MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.size(26.dp)
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = item.label,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                        .testTag("launcher_all_apps_button")
                        .clickable { showDrawer = true },
                    shape = RoundedCornerShape(16.dp),
                    color = ObsidianSurface,
                    border = BorderStroke(1.dp, CyanAccent.copy(alpha = 0.35f))
                ) {
                    Row(
                        modifier = Modifier.fillMaxSize(),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Apps,
                            contentDescription = "সব অ্যাপ",
                            tint = CyanAccent,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.size(8.dp))
                        Text(
                            text = "সব অ্যাপ খুঁজুন (App Drawer)",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }

        // Searchable Installed Apps Drawer
        if (showDrawer) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = ObsidianBg.copy(alpha = 0.97f)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "সব অ্যাপ (${filteredApps.size})",
                            style = MaterialTheme.typography.titleMedium,
                            color = CyanAccent
                        )
                        IconButton(onClick = { showDrawer = false }) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "বন্ধ করুন",
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        modifier = Modifier.fillMaxWidth(),
                        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                        placeholder = { Text("অ্যাপের নাম লিখুন...") },
                        singleLine = true
                    )
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        contentPadding = PaddingValues(bottom = 24.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        items(filteredApps, key = { it.packageName }) { app ->
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(74.dp)
                                    .clickable {
                                        LocalActionRouter.launchFirstAvailablePackage(context, listOf(app.packageName))
                                        showDrawer = false
                                    },
                                shape = RoundedCornerShape(14.dp),
                                color = ObsidianSurfaceHigh
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = app.label,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

package com.iqoo.aioperator.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Button
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SupportAgent
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SupportAgent
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.iqoo.aioperator.util.PermissionHelper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.iqoo.aioperator.ui.screens.ClipboardVaultScreen
import com.iqoo.aioperator.ui.screens.CustomerOrdersScreen
import com.iqoo.aioperator.ui.screens.LiveAgentScreen
import com.iqoo.aioperator.ui.screens.LogsSettingsScreen
import com.iqoo.aioperator.ui.screens.TrainingBrainScreen
import com.iqoo.aioperator.ui.screens.VisionScreen
import com.iqoo.aioperator.data.LiveSessionState
import com.iqoo.aioperator.ui.theme.CyanAccent
import com.iqoo.aioperator.ui.theme.ObsidianBg
import com.iqoo.aioperator.ui.theme.ObsidianSurface
import com.iqoo.aioperator.ui.theme.OperatorTheme
import com.iqoo.aioperator.ui.theme.TextPrimary
import com.iqoo.aioperator.ui.theme.TextSecondary

private data class OperatorTab(
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val tag: String
)

private val operatorTabs = listOf(
    OperatorTab("লাইভ", Icons.Filled.Mic, Icons.Outlined.Mic, "tab_live"),
    OperatorTab("ভিশন", Icons.Filled.DocumentScanner, Icons.Outlined.DocumentScanner, "tab_vision"),
    OperatorTab("অর্ডার", Icons.Filled.SupportAgent, Icons.Outlined.SupportAgent, "tab_crm"),
    OperatorTab("ট্রেইনিং", Icons.Filled.ContentPaste, Icons.Outlined.ContentPaste, "tab_vault"),
    OperatorTab("সেটিংস", Icons.Filled.Settings, Icons.Outlined.Settings, "tab_settings")
)

@Composable
fun MainOperatorApp(viewModel: OperatorViewModel = viewModel()) {
    OperatorTheme {
        var selectedTab by remember { mutableIntStateOf(0) }
        var trainingSubTab by remember { mutableIntStateOf(0) }
        val snackbarHostState = remember { SnackbarHostState() }

        val settings by viewModel.settings.collectAsStateWithLifecycle()
        val liveState by viewModel.liveState.collectAsStateWithLifecycle()
        val transcript by viewModel.liveTranscript.collectAsStateWithLifecycle()
        val voiceState by viewModel.voiceState.collectAsStateWithLifecycle()
        val voiceTranscript by viewModel.voiceTranscript.collectAsStateWithLifecycle()
        val voicePartial by viewModel.voicePartial.collectAsStateWithLifecycle()
        val micLevel by viewModel.micLevel.collectAsStateWithLifecycle()
        val activeVoiceEngineLabel by viewModel.activeVoiceEngineLabel.collectAsStateWithLifecycle()
        val alwaysAwakeRunning by viewModel.alwaysAwakeRunning.collectAsStateWithLifecycle()
        val context = LocalContext.current
        val memories by viewModel.memories.collectAsStateWithLifecycle()
        val macroRecording by viewModel.macroRecording.collectAsStateWithLifecycle()
        val macroSteps by viewModel.macroRecordedSteps.collectAsStateWithLifecycle()
        val macroPendingSave by viewModel.macroPendingSaveDialog.collectAsStateWithLifecycle()
        val agentState by viewModel.agentState.collectAsStateWithLifecycle()
        val permissions by viewModel.permissions.collectAsStateWithLifecycle()
        val a11yConnected by viewModel.accessibilityConnected.collectAsStateWithLifecycle()
        val hudRunning by viewModel.hudRunning.collectAsStateWithLifecycle()
        val screenCopyBubbleRunning by viewModel.screenCopyBubbleRunning.collectAsStateWithLifecycle()
        val playbooks by viewModel.playbooks.collectAsStateWithLifecycle()
        val latestSomFrame by viewModel.latestSomFrame.collectAsStateWithLifecycle()
        val ocrResult by viewModel.ocrResult.collectAsStateWithLifecycle()
        val ocrBusy by viewModel.ocrBusy.collectAsStateWithLifecycle()
        val pendingMessages by viewModel.pendingMessages.collectAsStateWithLifecycle()
        val orders by viewModel.orders.collectAsStateWithLifecycle()
        val products by viewModel.products.collectAsStateWithLifecycle()
        val rules by viewModel.keywordRules.collectAsStateWithLifecycle()
        val clipboardItems by viewModel.clipboardItems.collectAsStateWithLifecycle()
        val clipboardResult by viewModel.clipboardResult.collectAsStateWithLifecycle()
        val clipboardBusy by viewModel.clipboardBusy.collectAsStateWithLifecycle()
        val vaultMacros by viewModel.vaultMacros.collectAsStateWithLifecycle()
        val vaultUnlocked by viewModel.vaultUnlocked.collectAsStateWithLifecycle()
        val auditLogs by viewModel.auditLogs.collectAsStateWithLifecycle()
        val fetchedModels by viewModel.fetchedModels.collectAsStateWithLifecycle()
        val modelsLoading by viewModel.modelsLoading.collectAsStateWithLifecycle()
        val plannerWarning by viewModel.plannerModelWarning.collectAsStateWithLifecycle()
        val liveWarning by viewModel.liveModelWarning.collectAsStateWithLifecycle()
        val keyPoolStats by viewModel.keyPoolStats.collectAsStateWithLifecycle()
        val keyEntries by viewModel.keyEntries.collectAsStateWithLifecycle()
        val toastMessage by viewModel.toastMessage.collectAsStateWithLifecycle()
        val requestCallPerms by viewModel.requestCallPermissionsEvent.collectAsStateWithLifecycle()

        val autoCallPermLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) {
            viewModel.onCallPermissionsGranted()
        }

        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    viewModel.refreshPermissions()
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
        }

        LaunchedEffect(macroPendingSave) {
            if (macroPendingSave) {
                selectedTab = 3
                trainingSubTab = 0
            }
        }

        LaunchedEffect(requestCallPerms) {
            if (requestCallPerms) {
                viewModel.consumeCallPermissionsRequest()
                if (!PermissionHelper.hasFastCallAndContactsPermissions(context)) {
                    autoCallPermLauncher.launch(
                        arrayOf(
                            Manifest.permission.CALL_PHONE,
                            Manifest.permission.READ_CONTACTS
                        )
                    )
                }
            }
        }

        LaunchedEffect(toastMessage) {
            toastMessage?.let {
                snackbarHostState.showSnackbar(it)
                viewModel.consumeToast()
            }
        }

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(ObsidianBg)
        ) {
            val useRail = maxWidth >= 700.dp

            Scaffold(
                containerColor = ObsidianBg,
                contentWindowInsets = WindowInsets.safeDrawing,
                snackbarHost = { SnackbarHost(snackbarHostState) },
                bottomBar = {
                    if (!useRail) {
                        NavigationBar(
                            containerColor = ObsidianSurface,
                            tonalElevation = 4.dp
                        ) {
                            operatorTabs.forEachIndexed { index, tab ->
                                val selected = selectedTab == index
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = { selectedTab = index },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                            contentDescription = tab.label
                                        )
                                    },
                                    label = { Text(tab.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = ObsidianBg,
                                        selectedTextColor = CyanAccent,
                                        indicatorColor = CyanAccent,
                                        unselectedIconColor = TextSecondary,
                                        unselectedTextColor = TextSecondary
                                    ),
                                    modifier = Modifier.testTag(tab.tag)
                                )
                            }
                        }
                    }
                }
            ) { innerPadding ->
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    if (useRail) {
                        NavigationRail(
                            containerColor = ObsidianSurface,
                            modifier = Modifier.fillMaxHeight()
                        ) {
                            operatorTabs.forEachIndexed { index, tab ->
                                val selected = selectedTab == index
                                NavigationRailItem(
                                    selected = selected,
                                    onClick = { selectedTab = index },
                                    icon = {
                                        Icon(
                                            imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                            contentDescription = tab.label
                                        )
                                    },
                                    label = { Text(tab.label, maxLines = 1) },
                                    colors = NavigationRailItemDefaults.colors(
                                        selectedIconColor = ObsidianBg,
                                        selectedTextColor = CyanAccent,
                                        indicatorColor = CyanAccent,
                                        unselectedIconColor = TextSecondary,
                                        unselectedTextColor = TextSecondary
                                    ),
                                    modifier = Modifier.testTag(tab.tag)
                                )
                            }
                        }
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        contentAlignment = Alignment.TopCenter
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .widthIn(max = 680.dp)
                        ) {
                            when (selectedTab) {
                                0 -> LiveAgentScreen(
                                    settings = settings,
                                    liveState = if (voiceState !is LiveSessionState.Idle) voiceState else liveState,
                                    transcript = if (voiceTranscript.isNotBlank()) voiceTranscript else transcript,
                                    agentState = agentState,
                                    permissions = permissions,
                                    accessibilityConnected = a11yConnected,
                                    hudRunning = hudRunning,
                                    alwaysAwakeRunning = alwaysAwakeRunning,
                                    partialTranscript = voicePartial,
                                    playbooks = playbooks,
                                    onToggleLiveCall = viewModel::toggleLiveCall,
                                    onToggleAlwaysAwake = viewModel::toggleAlwaysAwakeWakeWord,
                                    onVoiceMicTest = viewModel::runVoiceAndMicTest,
                                    onSendLiveText = viewModel::sendLiveText,
                                    onStartGoal = viewModel::startGoal,
                                    onRunPlaybook = viewModel::runPlaybook,
                                    onAddPlaybook = { t, tr, p -> viewModel.savePlaybook(t, tr, p, settings.maxSteps) },
                                    onDeletePlaybook = viewModel::deletePlaybook,
                                    onContinueCheckpoint = viewModel::continueCheckpoint,
                                    onStopAll = viewModel::stopAll,
                                    onToggleHud = viewModel::toggleFloatingHud,
                                    onRefreshPermissions = viewModel::refreshPermissions,
                                    micLevel = micLevel,
                                    activeEngineLabel = activeVoiceEngineLabel,
                                    onToggleDirectAudioRecord = viewModel::toggleDirectAudioRecordMode
                                )

                                1 -> VisionScreen(
                                    latestFrame = latestSomFrame,
                                    ocrResult = ocrResult,
                                    ocrBusy = ocrBusy,
                                    onCaptureSom = viewModel::captureCurrentSomScreen,
                                    onTranslateLatestSom = { viewModel.runOcrOnLatestSom("Bangla") },
                                    onPickPhotoUri = { uri -> viewModel.runOcrOnPickedUri(uri, "Bangla") },
                                    onCopyText = viewModel::copyClip,
                                    settings = settings,
                                    permissions = permissions,
                                    screenCopyBubbleRunning = screenCopyBubbleRunning,
                                    onToggleScreenCopyBubble = viewModel::toggleScreenCopyFloating,
                                    onScanScreenNow = viewModel::scanScreenCopyNow,
                                    onFixAccessibility = { PermissionHelper.openAccessibilitySettings(context) },
                                    onFixOverlay = { PermissionHelper.openOverlaySettings(context) },
                                    onFixBattery = viewModel::requestBatteryKillerOff
                                )

                                2 -> CustomerOrdersScreen(
                                    settings = settings,
                                    pendingMessages = pendingMessages,
                                    orders = orders,
                                    products = products,
                                    keywordRules = rules,
                                    onUpdateDraft = viewModel::updateDraftReply,
                                    onSendConfirmedReply = viewModel::confirmAndSendReply,
                                    onDismissMessage = viewModel::dismissCustomerMessage,
                                    onPromoteToOrder = viewModel::promoteMessageToOrder,
                                    onAddManualOrder = viewModel::addManualOrder,
                                    onCycleOrderStatus = viewModel::cycleOrderStatus,
                                    onCopyCourier = viewModel::copyCourierFormat,
                                    onDeleteOrder = viewModel::deleteOrder,
                                    onExportCsv = viewModel::exportOrdersCsv,
                                    onAddProduct = viewModel::addProduct,
                                    onDeleteProduct = viewModel::deleteProduct,
                                    onAddRule = viewModel::addKeywordRule,
                                    onDeleteRule = viewModel::deleteKeywordRule,
                                    onTogglePackage = { pkg ->
                                        viewModel.updateSettings { s ->
                                            val next = if (pkg in s.monitoredPackages) s.monitoredPackages - pkg else s.monitoredPackages + pkg
                                            s.copy(monitoredPackages = next)
                                        }
                                    },
                                    onUpdateSettings = viewModel::updateSettings,
                                    onOpenNotificationSettings = { PermissionHelper.openNotificationListenerSettings(context) }
                                )

                                3 -> Column(modifier = Modifier.fillMaxSize()) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 16.dp, vertical = 8.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        if (trainingSubTab == 0) {
                                            Button(
                                                onClick = { trainingSubTab = 0 },
                                                colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = ObsidianBg),
                                                modifier = Modifier.weight(1f).height(48.dp).testTag("subtab_training")
                                            ) { Text("🧠 ট্রেইনিং ব্রেন") }
                                            OutlinedButton(
                                                onClick = { trainingSubTab = 1 },
                                                modifier = Modifier.weight(1f).height(48.dp).testTag("subtab_vault")
                                            ) { Text("ক্লিপ ও ভল্ট", color = TextPrimary) }
                                        } else {
                                            OutlinedButton(
                                                onClick = { trainingSubTab = 0 },
                                                modifier = Modifier.weight(1f).height(48.dp).testTag("subtab_training")
                                            ) { Text("🧠 ট্রেইনিং ব্রেন", color = TextPrimary) }
                                            Button(
                                                onClick = { trainingSubTab = 1 },
                                                colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = ObsidianBg),
                                                modifier = Modifier.weight(1f).height(48.dp).testTag("subtab_vault")
                                            ) { Text("ক্লিপ ও ভল্ট") }
                                        }
                                    }
                                    Box(modifier = Modifier.weight(1f)) {
                                        if (trainingSubTab == 0) {
                                            TrainingBrainScreen(
                                                memories = memories,
                                                onAddMemory = viewModel::addMemory,
                                                onUpdateMemory = viewModel::updateMemory,
                                                onToggleMemory = viewModel::toggleMemory,
                                                onDeleteMemory = viewModel::deleteMemory,
                                                onTeachNaturalText = viewModel::teachNaturalCommand,
                                                onExportJson = viewModel::exportMemoriesJson,
                                                onImportJson = viewModel::importMemoriesJson,
                                                onCopyText = viewModel::copyClip,
                                                onShowMessage = viewModel::showToast,
                                                macroRecording = macroRecording,
                                                macroSteps = macroSteps,
                                                macroPendingSaveDialog = macroPendingSave,
                                                onStartMacroRecording = viewModel::startMacroRecording,
                                                onStopMacroRecording = viewModel::stopMacroRecording,
                                                onDismissMacroSave = viewModel::dismissMacroSaveDialog,
                                                onClearMacroDraft = viewModel::clearMacroDraft,
                                                onUpdateMacroStep = viewModel::updateMacroDraftStep,
                                                onDeleteMacroStep = viewModel::deleteMacroDraftStep,
                                                onSaveMacroWorkflow = viewModel::saveMacroWorkflow,
                                                onReplayMacro = viewModel::replayMacroWorkflow
                                            )
                                        } else {
                                            ClipboardVaultScreen(
                                                clipboardItems = clipboardItems,
                                                clipboardResult = clipboardResult,
                                                clipboardBusy = clipboardBusy,
                                                vaultMacros = vaultMacros,
                                                vaultUnlocked = vaultUnlocked,
                                                onCaptureClip = viewModel::captureCurrentClipboard,
                                                onTogglePin = viewModel::toggleClipPin,
                                                onDeleteClip = viewModel::deleteClip,
                                                onCopyText = viewModel::copyClip,
                                                onTransformClips = viewModel::runClipboardTransform,
                                                onClearUnpinned = viewModel::clearUnpinnedClips,
                                                onSetVaultUnlocked = viewModel::setVaultUnlocked,
                                                onDecryptMacro = viewModel::decryptMacroValue,
                                                onSaveVaultMacro = viewModel::saveVaultMacro,
                                                onDeleteVaultMacro = viewModel::deleteVaultMacro,
                                                onShowMessage = viewModel::showToast
                                            )
                                        }
                                    }
                                }

                                4 -> LogsSettingsScreen(
                                    settings = settings,
                                    keyPoolStats = keyPoolStats,
                                    keyEntries = keyEntries,
                                    auditLogs = auditLogs,
                                    fetchedModels = fetchedModels,
                                    modelsLoading = modelsLoading,
                                    modelWarningBanner = liveWarning ?: plannerWarning,
                                    onFetchLiveModels = viewModel::fetchLiveModels,
                                    onDismissWarning = viewModel::dismissModelWarnings,
                                    onAddKeysAppend = { text -> viewModel.saveApiKeysBulk(text, append = true) },
                                    onBulkPasteAppend = viewModel::appendKeysFromTextAndClipboard,
                                    onRemoveKey = viewModel::removeApiKey,
                                    onClearAllKeys = viewModel::clearAllApiKeys,
                                    onResetKeyHealth = viewModel::resetKeyPoolHealth,
                                    onUpdateSettings = viewModel::updateSettings,
                                    onClearLogs = viewModel::clearLogs,
                                    onToggleHomeLauncher = viewModel::toggleHomeLauncherMode,
                                    onRequestBatteryKillerOff = viewModel::requestBatteryKillerOff,
                                    onOpenDefaultAssistant = viewModel::openDefaultAssistantPicker,
                                    onToggleWatchdog = viewModel::toggleAccessibilityWatchdog
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

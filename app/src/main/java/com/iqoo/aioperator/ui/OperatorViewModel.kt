package com.iqoo.aioperator.ui

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.iqoo.aioperator.core.OperatorContainer
import com.iqoo.aioperator.data.AgentRunState
import com.iqoo.aioperator.data.AuditLogEntry
import com.iqoo.aioperator.data.ClipboardEntry
import com.iqoo.aioperator.data.CustomerOrder
import com.iqoo.aioperator.data.FetchedModelsResult
import com.iqoo.aioperator.data.KeywordRule
import com.iqoo.aioperator.data.LiveSessionState
import com.iqoo.aioperator.data.OperatorSettings
import com.iqoo.aioperator.data.PendingCustomerMessage
import com.iqoo.aioperator.data.PermissionSnapshot
import com.iqoo.aioperator.data.ProductItem
import com.iqoo.aioperator.data.SomAnnotatedFrame
import com.iqoo.aioperator.data.VaultMacro
import com.iqoo.aioperator.data.VisionOcrResult
import com.iqoo.aioperator.data.WorkflowPlaybook
import com.iqoo.aioperator.memory.AgentMemoryItem
import com.iqoo.aioperator.memory.MemoryCategory
import com.iqoo.aioperator.memory.RecordedMacroStep
import com.iqoo.aioperator.overlay.FloatingOrbService
import com.iqoo.aioperator.screencopy.ScreenCopyFloatingBubble
import com.iqoo.aioperator.screencopy.ScreenCopyOverlayManager
import com.iqoo.aioperator.security.ApiKeyEntry
import com.iqoo.aioperator.security.ApiKeyPoolManager
import com.iqoo.aioperator.security.ApiKeyPoolStats
import com.iqoo.aioperator.security.VaultCrypto
import com.iqoo.aioperator.service.OperatorAccessibilityService
import com.iqoo.aioperator.util.PermissionHelper
import com.iqoo.aioperator.voice.VoiceOperatorForegroundService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

class OperatorViewModel(application: Application) : AndroidViewModel(application) {
    private val container = OperatorContainer.getInstance(application)

    val settings: StateFlow<OperatorSettings> = container.preferences.settings
    val playbooks: StateFlow<List<WorkflowPlaybook>> = container.database.playbooks
    val products: StateFlow<List<ProductItem>> = container.database.products
    val keywordRules: StateFlow<List<KeywordRule>> = container.database.keywordRules
    val orders: StateFlow<List<CustomerOrder>> = container.database.orders
    val clipboardItems: StateFlow<List<ClipboardEntry>> = container.database.clipboardItems
    val vaultMacros: StateFlow<List<VaultMacro>> = container.database.vaultMacros
    val auditLogs: StateFlow<List<AuditLogEntry>> = container.database.auditLogs

    val liveState: StateFlow<LiveSessionState> = container.liveSessionManager.state
    val liveTranscript: StateFlow<String> = container.liveSessionManager.lastTranscript
    val voiceState: StateFlow<LiveSessionState> = container.voiceEngine.state
    val voiceTranscript: StateFlow<String> = container.voiceEngine.lastTranscript
    val voicePartial: StateFlow<String> = container.voiceEngine.partialTranscript
    val micLevel: StateFlow<Float> = container.voiceEngine.micLevel
    val activeVoiceEngineLabel: StateFlow<String> = container.voiceEngine.activeEngineLabel
    val alwaysAwakeRunning: StateFlow<Boolean> = VoiceOperatorForegroundService.isRunning
    val memories: StateFlow<List<AgentMemoryItem>> = container.memoryRepository.memories
    val macroRecording: StateFlow<Boolean> = container.macroRecorder.isRecording
    val macroRecordedSteps: StateFlow<List<RecordedMacroStep>> = container.macroRecorder.recordedSteps
    val macroPendingSaveDialog: StateFlow<Boolean> = container.macroRecorder.pendingSaveDialog
    val agentState: StateFlow<AgentRunState> = container.taskRunner.state
    val pendingMessages: StateFlow<List<PendingCustomerMessage>> = container.customerReplyManager.pendingMessages
    val latestSomFrame: StateFlow<SomAnnotatedFrame?> = OperatorAccessibilityService.latestFrame
    val accessibilityConnected: StateFlow<Boolean> = OperatorAccessibilityService.isConnected
    val hudRunning: StateFlow<Boolean> = FloatingOrbService.isRunning
    val screenCopyBubbleRunning: StateFlow<Boolean> = ScreenCopyFloatingBubble.isRunning

    private val _permissions = MutableStateFlow(PermissionHelper.snapshot(application))
    val permissions: StateFlow<PermissionSnapshot> = _permissions.asStateFlow()

    private val _ocrResult = MutableStateFlow<VisionOcrResult?>(null)
    val ocrResult: StateFlow<VisionOcrResult?> = _ocrResult.asStateFlow()

    private val _ocrBusy = MutableStateFlow(false)
    val ocrBusy: StateFlow<Boolean> = _ocrBusy.asStateFlow()

    private val _clipboardResult = MutableStateFlow("")
    val clipboardResult: StateFlow<String> = _clipboardResult.asStateFlow()

    private val _clipboardBusy = MutableStateFlow(false)
    val clipboardBusy: StateFlow<Boolean> = _clipboardBusy.asStateFlow()

    private val _vaultUnlocked = MutableStateFlow(false)
    val vaultUnlocked: StateFlow<Boolean> = _vaultUnlocked.asStateFlow()

    private val _fetchedModels = MutableStateFlow<FetchedModelsResult?>(null)
    val fetchedModels: StateFlow<FetchedModelsResult?> = _fetchedModels.asStateFlow()

    private val _modelsLoading = MutableStateFlow(false)
    val modelsLoading: StateFlow<Boolean> = _modelsLoading.asStateFlow()

    val plannerModelWarning: StateFlow<String?> = container.restClient.lastModelWarning
    val liveModelWarning: StateFlow<String?> = container.liveSessionManager.liveWarningBanner
    val keyPoolStats: StateFlow<ApiKeyPoolStats> = container.keyPool.stats
    val keyEntries: StateFlow<List<ApiKeyEntry>> = container.keyPool.keyEntries

    private val _toastMessage = MutableStateFlow<String?>(null)
    val toastMessage: StateFlow<String?> = _toastMessage.asStateFlow()

    val requestCallPermissionsEvent: StateFlow<Boolean> = container.requestCallPermissionsEvent

    fun consumeCallPermissionsRequest() {
        container.consumeCallPermissionsRequest()
    }

    fun onCallPermissionsGranted() {
        container.instantReflexRouter.refreshIndexesAsync()
        refreshPermissions()
    }

    fun refreshPermissions() {
        _permissions.value = PermissionHelper.snapshot(getApplication())
    }

    fun consumeToast() {
        _toastMessage.value = null
    }

    fun showToast(msg: String) {
        _toastMessage.value = msg
    }

    // Live Call, Always-Awake Voice & Autonomous Goal
    fun toggleLiveCall() {
        val activeHybrid = voiceState.value is LiveSessionState.Listening ||
            voiceState.value is LiveSessionState.Speaking
        val activeWs = liveState.value is LiveSessionState.Listening ||
            liveState.value is LiveSessionState.Speaking ||
            liveState.value is LiveSessionState.Connecting

        if (activeHybrid || activeWs) {
            container.voiceEngine.stopAll()
            container.liveSessionManager.stopLiveCall()
            return
        }

        if (settings.value.useHybridVoiceMode) {
            container.liveSessionManager.stopLiveCall()
            container.voiceEngine.startActiveListening("জি বস, বলুন...")
        } else {
            container.voiceEngine.stopAll()
            container.liveSessionManager.startLiveCall()
        }
    }

    fun toggleAlwaysAwakeWakeWord() {
        val ctx = getApplication<Application>()
        if (VoiceOperatorForegroundService.isRunning.value) {
            VoiceOperatorForegroundService.stop(ctx)
            updateSettings { it.copy(alwaysAwakeEnabled = false) }
            showNativeToast("সবসময় জাগ্রত ভয়েস লিসেনার বন্ধ করা হয়েছে।")
        } else {
            if (!PermissionHelper.snapshot(ctx).micEnabled) {
                showNativeToast("প্রথমে Microphone অনুমতি দিন।")
                return
            }
            VoiceOperatorForegroundService.startAlwaysAwake(ctx)
            updateSettings { it.copy(alwaysAwakeEnabled = true) }
            showNativeToast("'${settings.value.wakeWord}' ওয়েক-ওয়ার্ড লিসেনার চালু হয়েছে!")
        }
    }

    fun runVoiceAndMicTest() {
        val ctx = getApplication<Application>()
        if (!PermissionHelper.snapshot(ctx).micEnabled) {
            showNativeToast("প্রথমে Microphone অনুমতি দিন।")
            return
        }
        container.voiceEngine.runVoiceAndMicTest()
    }

    fun toggleDirectAudioRecordMode(enabled: Boolean) {
        updateSettings { it.copy(directAudioRecordMode = enabled) }
        container.voiceEngine.applyDirectModeChange(enabled)
        showNativeToast(
            if (enabled) "ডাইরেক্ট মাইক মোড (iQOO AudioRecord) চালু হয়েছে!"
            else "Google SpeechRecognizer মোড চালু হয়েছে।"
        )
    }

    fun sendLiveText(text: String) {
        if (settings.value.useHybridVoiceMode) {
            container.voiceEngine.processTextOrSpeechCommand(text, bypassWakeWord = true)
        } else {
            container.liveSessionManager.sendUserText(text)
        }
    }

    fun startGoal(goal: String, maxSteps: Int? = null) {
        container.taskRunner.startTask(goal, maxSteps)
    }

    fun runPlaybook(playbook: WorkflowPlaybook) {
        viewModelScope.launch { container.database.markPlaybookRun(playbook.id) }
        container.taskRunner.startTask(playbook.promptTemplate, playbook.maxSteps)
    }

    fun continueCheckpoint() = container.taskRunner.continueAfterCheckpoint()

    fun stopAll() {
        container.taskRunner.stopEverything("ইউজার Kill-Switch চেপেছেন।")
        container.liveSessionManager.stopLiveCall()
        container.voiceEngine.stopAll()
        VoiceOperatorForegroundService.stop(getApplication())
        _toastMessage.value = "সব অ্যাক্টিভ টাস্ক ও অডিও থামানো হয়েছে।"
    }

    // Training Brain Memory CRUD & Backup/Restore
    fun addMemory(category: MemoryCategory, title: String, trigger: String, content: String) {
        container.memoryRepository.addMemory(category, title, content, trigger)
        showNativeToast("ট্রেইনিং মেমোরিতে স্থায়ীভাবে সেভ হয়েছে!")
    }

    fun updateMemory(item: AgentMemoryItem) {
        container.memoryRepository.updateMemory(item)
        showNativeToast("মেমোরি আপডেট হয়েছে (অন্য সব নিয়ম অক্ষত আছে)।")
    }

    fun toggleMemory(id: String, enabled: Boolean) {
        container.memoryRepository.toggleMemory(id, enabled)
    }

    fun deleteMemory(id: String) {
        container.memoryRepository.deleteMemory(id)
        showNativeToast("মেমোরি মুছে ফেলা হয়েছে।")
    }

    fun teachNaturalCommand(rawText: String): Boolean {
        val saved = container.memoryRepository.parseAndSaveTeachingCommand(rawText)
        return if (saved != null) {
            showNativeToast("জি বস, আমি এটি স্থায়ীভাবে মনে রাখলাম!")
            true
        } else {
            container.memoryRepository.addMemory(
                category = MemoryCategory.STANDING_RULE,
                title = rawText.take(36),
                content = rawText
            )
            showNativeToast("স্থায়ী নিয়ম হিসেবে মেমোরিতে যোগ করা হয়েছে!")
            true
        }
    }

    fun exportMemoriesJson(): String = container.memoryRepository.exportToJson()

    fun importMemoriesJson(rawJson: String): Int {
        return container.memoryRepository.importFromJson(rawJson, merge = true)
    }

    // Watch & Learn Macro Recorder
    fun startMacroRecording() {
        val ctx = getApplication<Application>()
        if (!PermissionHelper.snapshot(ctx).accessibilityEnabled) {
            showNativeToast("ম্যাক্রো রেকর্ড করতে প্রথমে Accessibility Service চালু করুন।")
            PermissionHelper.openAccessibilitySettings(ctx)
            return
        }
        if (PermissionHelper.snapshot(ctx).overlayEnabled && !FloatingOrbService.isRunning.value) {
            FloatingOrbService.start(ctx)
        }
        container.macroRecorder.startRecording()
        showNativeToast("রেকর্ডিং শুরু! এখন যেকোনো অ্যাপে কাজ করুন, তারপর Ghost HUD-এ সেভ চাপুন।")
    }

    fun stopMacroRecording() {
        container.macroRecorder.stopRecording(openSaveDialog = true)
    }

    fun dismissMacroSaveDialog() {
        container.macroRecorder.dismissSaveDialog()
    }

    fun clearMacroDraft() {
        container.macroRecorder.clearDraft()
    }

    fun updateMacroDraftStep(index: Int, step: RecordedMacroStep) {
        container.macroRecorder.updateStep(index, step)
    }

    fun deleteMacroDraftStep(index: Int) {
        container.macroRecorder.deleteStep(index)
    }

    fun saveMacroWorkflow(title: String, triggerPhrase: String) {
        val saved = container.macroRecorder.saveAsWorkflow(
            memoryRepository = container.memoryRepository,
            title = title,
            triggerPhrase = triggerPhrase
        )
        if (saved != null) {
            showNativeToast("ম্যাক্রো ওয়ার্কফ্লো '${saved.title}' সেভ হয়েছে!")
        } else {
            showNativeToast("সেভ করার মতো কোনো রেকর্ড করা ধাপ নেই।")
        }
    }

    fun replayMacroWorkflow(item: AgentMemoryItem) {
        if (item.macroSteps.isEmpty()) {
            startGoal(item.content)
            return
        }
        viewModelScope.launch {
            showNativeToast("ম্যাক্রো '${item.title}' চালানো হচ্ছে...")
            val ok = container.macroRecorder.replaySteps(item.macroSteps) { _ -> }
            showNativeToast(if (ok) "ম্যাক্রো রিপ্লে সম্পন্ন হয়েছে।" else "Accessibility চালু করুন।")
        }
    }

    // 24/7 Immortal Mode helpers
    fun toggleHomeLauncherMode(enabled: Boolean) {
        val ctx = getApplication<Application>()
        PermissionHelper.setHomeLauncherEnabled(ctx, enabled)
        updateSettings { it.copy(homeLauncherEnabled = enabled) }
        if (enabled) {
            showNativeToast("AI Home Launcher চালু হয়েছে — ডিফল্ট হোম হিসেবে সিলেক্ট করুন।")
            PermissionHelper.openHomeLauncherSettings(ctx)
        } else {
            showNativeToast("AI Home Launcher বন্ধ করা হয়েছে।")
        }
    }

    fun requestBatteryKillerOff() {
        PermissionHelper.requestIgnoreBatteryOptimizations(getApplication())
    }

    fun openDefaultAssistantPicker() {
        PermissionHelper.openDefaultAssistantSettings(getApplication())
    }

    fun toggleAccessibilityWatchdog(enabled: Boolean) {
        updateSettings { it.copy(accessibilityWatchdogEnabled = enabled) }
        if (enabled) {
            container.accessibilityWatchdog.startMonitoring()
            container.accessibilityWatchdog.checkNow()
            showNativeToast("Accessibility Watchdog চালু হয়েছে।")
        } else {
            container.accessibilityWatchdog.stopMonitoring()
            showNativeToast("Accessibility Watchdog বন্ধ করা হয়েছে।")
        }
    }

    fun toggleFloatingHud() {
        val ctx = getApplication<Application>()
        if (FloatingOrbService.isRunning.value) {
            FloatingOrbService.stop(ctx)
        } else {
            if (!PermissionHelper.snapshot(ctx).overlayEnabled) {
                _toastMessage.value = "প্রথমে Display over other apps অনুমতি দিন।"
                PermissionHelper.openOverlaySettings(ctx)
                return
            }
            FloatingOrbService.start(ctx)
        }
    }

    // Smart Screen Text Select & Copy
    fun toggleScreenCopyFloating(enabled: Boolean) {
        val ctx = getApplication<Application>()
        if (!enabled) {
            ScreenCopyFloatingBubble.stop(ctx)
            updateSettings { it.copy(screenCopyFloatingEnabled = false) }
            showNativeToast("Floating Screen Copy button turned off.")
            return
        }
        if (!PermissionHelper.snapshot(ctx).overlayEnabled) {
            showNativeToast("Please grant Display Over Other Apps permission first.")
            PermissionHelper.openOverlaySettings(ctx)
            return
        }
        ScreenCopyFloatingBubble.start(ctx)
        updateSettings { it.copy(screenCopyFloatingEnabled = true) }
        showNativeToast("Floating Screen Copy button enabled.")
    }

    fun scanScreenCopyNow() {
        val ctx = getApplication<Application>()
        val snap = PermissionHelper.snapshot(ctx)
        if (!snap.overlayEnabled) {
            showNativeToast("Please grant Display Over Other Apps permission first.")
            PermissionHelper.openOverlaySettings(ctx)
            return
        }
        if (!snap.accessibilityEnabled) {
            showNativeToast("Please enable Accessibility Service first.")
            PermissionHelper.openAccessibilitySettings(ctx)
            return
        }
        showNativeToast("Scanning screen in 0.8s...")
        viewModelScope.launch {
            delay(800L)
            ScreenCopyOverlayManager.showAndScan(ctx, startWithImageOcr = false)
        }
    }

    // Playbooks CRUD
    fun savePlaybook(title: String, trigger: String, prompt: String, maxSteps: Int = 12) {
        if (title.isBlank() || prompt.isBlank()) return
        viewModelScope.launch {
            container.database.savePlaybook(
                WorkflowPlaybook(
                    title = title,
                    voiceTrigger = trigger.ifBlank { title },
                    promptTemplate = prompt,
                    maxSteps = maxSteps
                )
            )
            _toastMessage.value = "Playbook সেভ হয়েছে।"
        }
    }

    fun deletePlaybook(id: Long) {
        viewModelScope.launch { container.database.deletePlaybook(id) }
    }

    // SoM Capture & Photo OCR
    fun captureCurrentSomScreen() {
        val svc = OperatorAccessibilityService.instance
        if (svc == null) {
            _toastMessage.value = "SoM স্ক্যানের জন্য Accessibility Service চালু করুন।"
            return
        }
        viewModelScope.launch {
            _ocrBusy.value = true
            val frame = svc.captureSomFrame(hideOverlayBriefly = true)
            _ocrBusy.value = false
            _toastMessage.value = "${frame.elements.size} টি UI ট্যাগ স্ক্যান হয়েছে।"
        }
    }

    fun runOcrOnLatestSom(targetLang: String = "Bangla") {
        val bytes = latestSomFrame.value?.jpegBytes
        if (bytes == null) {
            _toastMessage.value = "প্রথমে স্ক্রিন স্ক্যান করুন বা গ্যালারি থেকে ছবি বাছুন।"
            return
        }
        runVisionOcr(bytes, targetLang)
    }

    fun runOcrOnPickedUri(uri: Uri, targetLang: String = "Bangla") {
        viewModelScope.launch {
            _ocrBusy.value = true
            val jpegBytes = withContext(Dispatchers.IO) {
                runCatching {
                    getApplication<Application>().contentResolver.openInputStream(uri)?.use { stream ->
                        val bmp = BitmapFactory.decodeStream(stream) ?: return@use null
                        val maxSide = maxOf(bmp.width, bmp.height)
                        val scale = if (maxSide > 1280) 1280f / maxSide else 1f
                        val scaled = if (scale < 1f) {
                            Bitmap.createScaledBitmap(
                                bmp,
                                (bmp.width * scale).toInt(),
                                (bmp.height * scale).toInt(),
                                true
                            )
                        } else bmp
                        ByteArrayOutputStream().use { out ->
                            scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)
                            out.toByteArray()
                        }
                    }
                }.getOrNull()
            }
            if (jpegBytes != null) {
                runVisionOcr(jpegBytes, targetLang)
            } else {
                _ocrBusy.value = false
                _toastMessage.value = "ছবি লোড করা যায়নি।"
            }
        }
    }

    private fun runVisionOcr(jpegBytes: ByteArray, targetLang: String) {
        viewModelScope.launch {
            _ocrBusy.value = true
            val result = container.restClient.analyzeImageOcr(
                model = settings.value.plannerModel,
                jpegBytes = jpegBytes,
                targetLang = targetLang,
                fallbackModel = settings.value.plannerFallbackModel
            )
            _ocrResult.value = result
            _ocrBusy.value = false
        }
    }

    // Customer Replies & Orders CRM
    fun updateDraftReply(messageId: String, draft: String) {
        container.customerReplyManager.updateDraft(messageId, draft)
    }

    fun confirmAndSendReply(messageId: String, replyText: String) {
        val sent = container.customerReplyManager.sendConfirmedReply(messageId, replyText)
        _toastMessage.value = if (sent) "রিপ্লাই পাঠানো হয়েছে।" else "RemoteInput পাওয়া যায়নি—রিপ্লাই ক্লিপবোর্ডে কপি হয়েছে।"
    }

    fun dismissCustomerMessage(messageId: String) {
        container.customerReplyManager.dismissMessage(messageId)
    }

    fun promoteMessageToOrder(msg: PendingCustomerMessage) {
        container.customerReplyManager.promoteMessageToOrder(msg)
        _toastMessage.value = "অর্ডার বুকে সেভ করা হয়েছে।"
    }

    fun addManualOrder(name: String, phone: String, address: String, product: String, note: String) {
        if (phone.isBlank()) {
            _toastMessage.value = "সঠিক মোবাইল নম্বর (01...) লিখুন।"
            return
        }
        viewModelScope.launch {
            container.database.saveOrder(
                CustomerOrder(
                    customerName = name.ifBlank { "Customer" },
                    phone = phone,
                    address = address,
                    product = product.ifBlank { "Product" },
                    note = note,
                    sourceApp = "Manual"
                )
            )
            _toastMessage.value = "নতুন অর্ডার যোগ হয়েছে।"
        }
    }

    fun cycleOrderStatus(order: CustomerOrder) {
        val next = when (order.status) {
            "NEW" -> "CONFIRMED"
            "CONFIRMED" -> "COURIER"
            "COURIER" -> "DONE"
            else -> "NEW"
        }
        viewModelScope.launch { container.database.updateOrderStatus(order.id, next) }
    }

    fun copyCourierFormat(order: CustomerOrder) {
        val formatted = container.customerReplyManager.formatCourierText(order)
        container.customerReplyManager.copyToClipboard("Courier Order", formatted)
        _toastMessage.value = "Courier ফরম্যাটে কপি হয়েছে।"
    }

    fun deleteOrder(id: Long) {
        viewModelScope.launch { container.database.deleteOrder(id) }
    }

    fun exportOrdersCsv() {
        val list = orders.value
        if (list.isEmpty()) {
            _toastMessage.value = "এক্সপোর্ট করার মতো কোনো অর্ডার নেই।"
            return
        }
        container.customerReplyManager.shareOrdersCsv(list)
    }

    fun addProduct(name: String, priceBdt: Int, stock: String, delivery: String) {
        if (name.isBlank()) return
        viewModelScope.launch {
            container.database.saveProduct(
                ProductItem(name = name, priceBdt = priceBdt, stockStatus = stock, deliveryNote = delivery, details = "")
            )
            _toastMessage.value = "প্রোডাক্ট যোগ হয়েছে।"
        }
    }

    fun deleteProduct(id: Long) {
        viewModelScope.launch { container.database.deleteProduct(id) }
    }

    fun addKeywordRule(keyword: String, template: String) {
        if (keyword.isBlank() || template.isBlank()) return
        viewModelScope.launch {
            container.database.saveKeywordRule(KeywordRule(keyword = keyword, replyTemplate = template, requireConfirm = true))
            _toastMessage.value = "FAQ রুল সেভ হয়েছে।"
        }
    }

    fun deleteKeywordRule(id: Long) {
        viewModelScope.launch { container.database.deleteKeywordRule(id) }
    }

    // Clipboard & Vault
    fun captureCurrentClipboard() {
        val txt = container.clipboardTracker.currentClipText()
        if (txt.isBlank()) {
            _toastMessage.value = "ক্লিপবোর্ড খালি আছে।"
            return
        }
        viewModelScope.launch {
            container.database.addClipboardItem(txt, label = "Captured")
            _toastMessage.value = "ক্লিপ যোগ হয়েছে।"
        }
    }

    fun toggleClipPin(entry: ClipboardEntry) {
        viewModelScope.launch { container.database.toggleClipboardPin(entry.id, entry.isPinned) }
    }

    fun deleteClip(id: Long) {
        viewModelScope.launch { container.database.deleteClipboardItem(id) }
    }

    fun copyClip(text: String) {
        container.clipboardTracker.copyToSystemClipboard(text)
        _toastMessage.value = "কপি হয়েছে।"
    }

    fun runClipboardTransform(selected: List<ClipboardEntry>, instruction: String) {
        val targets = if (selected.isEmpty()) clipboardItems.value.take(5) else selected
        if (targets.isEmpty()) {
            _toastMessage.value = "মার্জ করার জন্য কোনো ক্লিপ নেই।"
            return
        }
        viewModelScope.launch {
            _clipboardBusy.value = true
            _clipboardResult.value = container.clipboardTracker.smartTransform(targets, instruction)
            _clipboardBusy.value = false
            _toastMessage.value = "সাজিয়ে ক্লিপবোর্ডে কপি করা হয়েছে।"
        }
    }

    fun clearUnpinnedClips() {
        viewModelScope.launch { container.database.clearUnpinnedClipboard() }
    }

    fun setVaultUnlocked(unlocked: Boolean) {
        _vaultUnlocked.value = unlocked
    }

    fun decryptMacroValue(macro: VaultMacro): String {
        return VaultCrypto.decrypt(macro.encryptedValue).ifBlank { "[Unable to decrypt]" }
    }

    fun saveVaultMacro(title: String, category: String, value: String, shortcut: String) {
        if (title.isBlank() || value.isBlank()) return
        viewModelScope.launch {
            container.database.saveVaultMacro(title = title, category = category, plainValue = value, voiceShortcut = shortcut)
            _toastMessage.value = "Vault-এ AES-GCM এনক্রিপ্ট করে সেভ হয়েছে।"
        }
    }

    fun deleteVaultMacro(id: Long) {
        viewModelScope.launch { container.database.deleteVaultMacro(id) }
    }

    // Settings, Bulk API Key Pool, Dynamic Models & Audit Logs
    fun fetchLiveModels() {
        if (container.keyPool.getAllKeys().isEmpty()) {
            _fetchedModels.value = FetchedModelsResult(errorMessage = "প্রথমে অন্তত একটি Gemini API Key এনক্রিপ্ট ও সেভ করুন।")
            return
        }
        viewModelScope.launch {
            _modelsLoading.value = true
            val result = container.restClient.fetchAvailableModels()
            _fetchedModels.value = result
            _modelsLoading.value = false
            if (result.errorMessage != null) {
                _toastMessage.value = result.errorMessage
            } else {
                _toastMessage.value = "${result.plannerModels.size} টি Planner ও ${result.liveModels.size} টি Live Bidi মডেল লোড হয়েছে।"
            }
        }
    }

    fun dismissModelWarnings() {
        container.restClient.clearModelWarning()
        container.liveSessionManager.clearLiveWarning()
    }

    private fun showNativeToast(message: String) {
        Toast.makeText(getApplication<Application>(), message, Toast.LENGTH_SHORT).show()
    }

    fun saveApiKeysBulk(rawBulkText: String, append: Boolean = true): Boolean {
        val extracted = ApiKeyPoolManager.extractKeysFromBulkText(rawBulkText, allowSingleFallback = true)
        if (extracted.isEmpty()) {
            showNativeToast("কোনো সঠিক API Key (AIza... / AQ....) পাওয়া যায়নি।")
            return false
        }
        val existingKeys = container.preferences.getAllApiKeys()
        val updated = if (append) {
            (existingKeys + extracted).distinct()
        } else {
            extracted.distinct()
        }
        val addedCount = (updated.size - existingKeys.size).coerceAtLeast(0)
        container.preferences.saveApiKeyPool(updated)
        container.keyPool.setKeys(updated)
        val msg = when {
            !append -> "মোট ${updated.size} টি কী AES-GCM এনক্রিপ্ট করে সেভ হয়েছে।"
            addedCount > 0 -> "যোগ হয়েছে! বর্তমান মোট কী: ${updated.size} টি"
            else -> "এই কী-টি আগেই যোগ করা আছে"
        }
        showNativeToast(msg)
        return true
    }

    fun appendKeysFromTextAndClipboard(currentText: String): Boolean {
        val ctx = getApplication<Application>()
        val combined = StringBuilder()
        if (currentText.isNotBlank()) {
            combined.append(currentText).append('\n')
        }
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = cm?.primaryClip
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                val itemText = clip.getItemAt(i)?.coerceToText(ctx)?.toString().orEmpty()
                if (itemText.isNotBlank()) {
                    combined.append(itemText).append('\n')
                }
            }
        }
        val extracted = ApiKeyPoolManager.extractKeysFromBulkText(combined.toString(), allowSingleFallback = false)
        if (extracted.isEmpty()) {
            showNativeToast("কোনো সঠিক API Key (AIza... / AQ....) পাওয়া যায়নি।")
            return false
        }
        val existingKeys = container.preferences.getAllApiKeys()
        val updated = (existingKeys + extracted).distinct()
        val addedCount = updated.size - existingKeys.size
        container.preferences.saveApiKeyPool(updated)
        container.keyPool.setKeys(updated)
        val msg = if (addedCount > 0) {
            "যোগ হয়েছে! বর্তমান মোট কী: ${updated.size} টি"
        } else {
            "এই কী-টি আগেই যোগ করা আছে"
        }
        showNativeToast(msg)
        return true
    }

    fun removeApiKey(rawKey: String) {
        val existingKeys = container.preferences.getAllApiKeys()
        val updated = existingKeys.filterNot { it == rawKey.trim() }
        container.preferences.saveApiKeyPool(updated)
        container.keyPool.setKeys(updated)
        showNativeToast("কী মুছে ফেলা হয়েছে। বর্তমান মোট: ${updated.size} টি")
    }

    fun clearAllApiKeys() {
        container.keyPool.clearAll()
        container.preferences.saveApiKeyPool(emptyList())
        showNativeToast("সব API Key মুছে ফেলা হয়েছে।")
    }

    fun resetKeyPoolHealth() {
        container.keyPool.resetCooldownsAndDead()
        showNativeToast("সব কী-এর কুলডাউন রিসেট করা হয়েছে।")
    }

    fun saveApiKey(rawKey: String) {
        if (rawKey.isNotBlank()) {
            saveApiKeysBulk(rawKey, append = true)
        }
    }

    fun updateSettings(transform: (OperatorSettings) -> OperatorSettings) {
        container.preferences.updateSettings(transform)
    }

    fun clearLogs() {
        viewModelScope.launch { container.database.clearAuditLogs() }
    }
}

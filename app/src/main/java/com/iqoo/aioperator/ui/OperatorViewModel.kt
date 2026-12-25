package com.iqoo.aioperator.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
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
import com.iqoo.aioperator.overlay.FloatingOrbService
import com.iqoo.aioperator.security.ApiKeyPoolManager
import com.iqoo.aioperator.security.ApiKeyPoolStats
import com.iqoo.aioperator.security.VaultCrypto
import com.iqoo.aioperator.service.OperatorAccessibilityService
import com.iqoo.aioperator.util.PermissionHelper
import kotlinx.coroutines.Dispatchers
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
    val agentState: StateFlow<AgentRunState> = container.taskRunner.state
    val pendingMessages: StateFlow<List<PendingCustomerMessage>> = container.customerReplyManager.pendingMessages
    val latestSomFrame: StateFlow<SomAnnotatedFrame?> = OperatorAccessibilityService.latestFrame
    val accessibilityConnected: StateFlow<Boolean> = OperatorAccessibilityService.isConnected
    val hudRunning: StateFlow<Boolean> = FloatingOrbService.isRunning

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

    private val _toastMessage = MutableStateFlow<String?>(null)
    val toastMessage: StateFlow<String?> = _toastMessage.asStateFlow()

    fun refreshPermissions() {
        _permissions.value = PermissionHelper.snapshot(getApplication())
    }

    fun consumeToast() {
        _toastMessage.value = null
    }

    fun showToast(msg: String) {
        _toastMessage.value = msg
    }

    // Live Call & Autonomous Goal
    fun toggleLiveCall() {
        if (liveState.value is LiveSessionState.Idle || liveState.value is LiveSessionState.Error) {
            container.liveSessionManager.startLiveCall()
        } else {
            container.liveSessionManager.stopLiveCall()
        }
    }

    fun sendLiveText(text: String) {
        container.liveSessionManager.sendUserText(text)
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
        _toastMessage.value = "সব অ্যাক্টিভ টাস্ক ও অডিও থামানো হয়েছে।"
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

    fun saveApiKeysBulk(rawBulkText: String, append: Boolean) {
        val extracted = ApiKeyPoolManager.extractKeysFromBulkText(rawBulkText)
        if (extracted.isEmpty()) {
            _toastMessage.value = "কোনো সঠিক AIzaSy... কী পাওয়া যায়নি।"
            return
        }
        val addedCount = if (append) {
            container.keyPool.appendKeys(extracted)
        } else {
            container.keyPool.replaceKeys(extracted)
            extracted.size
        }
        val all = container.keyPool.getAllKeys()
        container.preferences.saveApiKeyPool(all)
        _toastMessage.value = if (append) {
            "$addedCount টি নতুন কী যোগ হয়েছে (মোট: ${all.size} টি)।"
        } else {
            "মোট ${all.size} টি কী AES-GCM এনক্রিপ্ট করে সেভ হয়েছে।"
        }
    }

    fun clearAllApiKeys() {
        container.keyPool.clearAll()
        container.preferences.saveApiKeyPool(emptyList())
        _toastMessage.value = "সব API Key মুছে ফেলা হয়েছে।"
    }

    fun resetKeyPoolHealth() {
        container.keyPool.resetCooldownsAndDead()
        _toastMessage.value = "সব কী-এর কুলডাউন রিসেট করা হয়েছে।"
    }

    fun saveApiKey(rawKey: String) {
        if (rawKey.isBlank()) {
            clearAllApiKeys()
        } else {
            saveApiKeysBulk(rawKey, append = false)
        }
    }

    fun updateSettings(transform: (OperatorSettings) -> OperatorSettings) {
        container.preferences.updateSettings(transform)
    }

    fun clearLogs() {
        viewModelScope.launch { container.database.clearAuditLogs() }
    }
}

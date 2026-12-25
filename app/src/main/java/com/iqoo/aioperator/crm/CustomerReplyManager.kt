package com.iqoo.aioperator.crm

import android.app.Notification
import android.app.RemoteInput
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.content.FileProvider
import com.iqoo.aioperator.ai.GeminiRestClient
import com.iqoo.aioperator.data.AuditLogEntry
import com.iqoo.aioperator.data.CustomerOrder
import com.iqoo.aioperator.data.OperatorDatabase
import com.iqoo.aioperator.data.OperatorPreferences
import com.iqoo.aioperator.data.OperatorSettings
import com.iqoo.aioperator.data.PendingCustomerMessage
import com.iqoo.aioperator.memory.AgentMemoryRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class CustomerReplyManager(
    private val context: Context,
    private val database: OperatorDatabase,
    private val preferences: OperatorPreferences,
    private val restClient: GeminiRestClient,
    private val memoryRepository: AgentMemoryRepository
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bdPhoneRegex = Regex("""(?:\+?88)?(01[3-9]\d{8})""")

    private val replyActions = ConcurrentHashMap<String, Pair<Notification.Action, RemoteInput>>()
    private val recentSignatures = ConcurrentHashMap<String, Long>()
    private val seenNotificationKeys = ConcurrentHashMap<String, Long>()

    @Volatile
    var onSpeakAnnouncement: ((String) -> Unit)? = null

    private val _pendingMessages = MutableStateFlow<List<PendingCustomerMessage>>(emptyList())
    val pendingMessages: StateFlow<List<PendingCustomerMessage>> = _pendingMessages.asStateFlow()

    fun onIncomingChatNotification(
        packageName: String,
        senderName: String,
        messageText: String,
        replyAction: Notification.Action?,
        remoteInput: RemoteInput?,
        notificationKey: String = ""
    ) {
        val cleanText = messageText.trim()
        if (cleanText.isEmpty()) return

        val now = System.currentTimeMillis()
        if (notificationKey.isNotBlank()) {
            val prevKeyTime = seenNotificationKeys.put(notificationKey, now)
            if (prevKeyTime != null && now - prevKeyTime < 120_000L) return
        }

        // Guard against OTP/banking/security alerts using whole-word boundaries.
        val sensitiveChatRegex = Regex(
            pattern = """\b(otp|verification code|bkash pin|nagad pin)\b""",
            option = RegexOption.IGNORE_CASE
        )
        if (sensitiveChatRegex.containsMatchIn(cleanText)) {
            return
        }

        val sig = "$packageName|$senderName|${cleanText.take(60)}"
        val lastSeen = recentSignatures[sig] ?: 0L
        if (now - lastSeen < 60_000L) return // 60s duplicate guard
        recentSignatures[sig] = now

        val msgId = UUID.randomUUID().toString()
        if (replyAction != null && remoteInput != null) {
            replyActions[msgId] = replyAction to remoteInput
        }

        val lower = cleanText.lowercase()
        val phone = bdPhoneRegex.find(cleanText)?.groupValues?.getOrNull(1)
        val appLabel = OperatorSettings.CHAT_APP_LABELS[packageName] ?: packageName.substringAfterLast('.')
        val matchedRule = database.keywordRules.value.firstOrNull { rule ->
            rule.keyword.split(',').any { kw ->
                val token = kw.trim().lowercase()
                token.isNotEmpty() && lower.contains(token)
            }
        }

        val initialDraft = matchedRule?.replyTemplate
            ?: "জি ভাইয়া/আপু, আপনার মেসেজটি পেয়েছি। এখনই দেখে বিস্তারিত জানাচ্ছি।"

        val pending = PendingCustomerMessage(
            id = msgId,
            senderName = senderName.ifBlank { "Customer" },
            messageText = cleanText,
            sourcePackage = packageName,
            sourceAppLabel = appLabel,
            suggestedReply = initialDraft,
            extractedPhone = phone,
            extractedAddress = if (phone != null) cleanText.replace(phone, "").trim().take(120) else null,
            receivedAt = now,
            hasRemoteInput = replyAction != null && remoteInput != null
        )
        _pendingMessages.value = listOf(pending) + _pendingMessages.value.take(24)

        val settings = preferences.settings.value
        val bgEnabled = settings.bgAutoOperatorEnabled
        val shouldAnnounce = bgEnabled && settings.bgVoiceAnnounceEnabled
        val shouldAutoReply = bgEnabled && settings.bgAutoReplyEnabled && !preferences.isInQuietHours() && pending.hasRemoteInput

        if (shouldAnnounce) {
            val announce = "${pending.sourceAppLabel} এ ${pending.senderName} লিখেছেন: ${cleanText.take(90)}"
            onSpeakAnnouncement?.invoke(announce)
        }

        // Upgrade draft via Gemini using the auto-rotating API key pool + Training Brain.
        if (preferences.getAllApiKeys().isNotEmpty()) {
            scope.launch {
                val aiDraft = restClient.draftBanglishReply(
                    model = preferences.settings.value.plannerModel,
                    senderName = pending.senderName,
                    customerMessage = cleanText,
                    products = database.products.value,
                    ruleHint = matchedRule?.replyTemplate,
                    fallbackModel = preferences.settings.value.plannerFallbackModel,
                    memoryInjection = memoryRepository.buildPromptInjectionBlock(cleanText)
                )
                updateDraft(msgId, aiDraft)

                if (shouldAutoReply && aiDraft.isNotBlank()) {
                    val sent = sendConfirmedReply(msgId, aiDraft)
                    database.appendAuditLog(
                        AuditLogEntry(
                            taskGoal = "Auto-Reply (${pending.sourceAppLabel})",
                            stepIndex = 1,
                            actionType = "BG_AUTO_REPLY",
                            targetSummary = "${pending.senderName}: ${aiDraft.take(90)}",
                            resultStatus = if (sent) "SENT" else "COPIED"
                        )
                    )
                    if (sent && shouldAnnounce) {
                        onSpeakAnnouncement?.invoke("${pending.senderName} কে অটো-রিপ্লাই পাঠিয়েছি।")
                    }
                }
            }
        } else if (shouldAutoReply && matchedRule != null) {
            val sent = sendConfirmedReply(msgId, initialDraft)
            scope.launch {
                database.appendAuditLog(
                    AuditLogEntry(
                        taskGoal = "Rule Auto-Reply (${pending.sourceAppLabel})",
                        stepIndex = 1,
                        actionType = "BG_RULE_REPLY",
                        targetSummary = "${pending.senderName}: ${initialDraft.take(90)}",
                        resultStatus = if (sent) "SENT" else "COPIED"
                    )
                )
            }
        }
    }

    fun getLatestUnreadSummaryBangla(): String {
        val latest = _pendingMessages.value.firstOrNull()
            ?: return "এই মুহূর্তে কোনো নতুন মেসেজ নেই।"
        val count = _pendingMessages.value.size
        val extra = if (count > 1) " মোট $count টি নতুন মেসেজ আছে।" else ""
        return "${latest.sourceAppLabel} এ ${latest.senderName} লিখেছেন: ${latest.messageText.take(120)}।$extra উত্তর দিতে বলুন: ওকে লিখে দাও, তারপর আপনার বার্তা।"
    }

    fun replyToLatestViaVoice(replyText: String): String {
        val clean = replyText.trim()
        if (clean.isEmpty()) return "কী রিপ্লাই পাঠাবো তা স্পষ্ট বুঝতে পারিনি।"
        val latest = _pendingMessages.value.firstOrNull()
            ?: return "রিপ্লাই পাঠানোর মতো কোনো সাম্প্রতিক মেসেজ নেই।"
        val sent = sendConfirmedReply(latest.id, clean)
        scope.launch {
            database.appendAuditLog(
                AuditLogEntry(
                    taskGoal = "Voice Reply (${latest.sourceAppLabel})",
                    stepIndex = 1,
                    actionType = "VOICE_REPLY",
                    targetSummary = "${latest.senderName}: ${clean.take(90)}",
                    resultStatus = if (sent) "SENT" else "COPIED"
                )
            )
        }
        return if (sent) {
            "জি বস, ${latest.senderName} কে রিপ্লাই পাঠিয়ে দিয়েছি।"
        } else {
            "সরাসরি রিপ্লাই পাঠানো যায়নি, তবে মেসেজটি ক্লিপবোর্ডে কপি করে দিয়েছি।"
        }
    }

    fun updateDraft(messageId: String, newDraft: String) {
        _pendingMessages.value = _pendingMessages.value.map {
            if (it.id == messageId) it.copy(suggestedReply = newDraft) else it
        }
    }

    fun dismissMessage(messageId: String) {
        replyActions.remove(messageId)
        _pendingMessages.value = _pendingMessages.value.filterNot { it.id == messageId }
    }

    fun sendConfirmedReply(messageId: String, finalReply: String): Boolean {
        val cleanReply = finalReply.trim()
        if (cleanReply.isEmpty()) return false
        val pair = replyActions.remove(messageId)
        val sent = if (pair != null) {
            val (action, remoteInput) = pair
            runCatching {
                val intent = Intent()
                val bundle = Bundle().apply { putCharSequence(remoteInput.resultKey, cleanReply) }
                RemoteInput.addResultsToIntent(arrayOf(remoteInput), intent, bundle)
                action.actionIntent.send(context, 0, intent)
                true
            }.getOrDefault(false)
        } else {
            // Copy reply safely if notification RemoteInput expired.
            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cb?.setPrimaryClip(ClipData.newPlainText("customer_reply", cleanReply))
            false
        }
        _pendingMessages.value = _pendingMessages.value.filterNot { it.id == messageId }
        return sent
    }

    fun promoteMessageToOrder(message: PendingCustomerMessage, product: String = "Pending") {
        scope.launch {
            database.saveOrder(
                CustomerOrder(
                    customerName = message.senderName,
                    phone = message.extractedPhone ?: "01XXXXXXXXX",
                    address = message.extractedAddress ?: message.messageText.take(120),
                    product = product,
                    note = "From ${message.sourceAppLabel}",
                    sourceApp = message.sourceAppLabel,
                    status = "NEW"
                )
            )
        }
    }

    fun formatCourierText(order: CustomerOrder): String {
        return buildString {
            appendLine("Name: ${order.customerName}")
            appendLine("Phone: ${order.phone}")
            appendLine("Address: ${order.address}")
            appendLine("Product: ${order.product}")
            if (order.note.isNotBlank()) append("Note: ${order.note}")
        }
    }

    fun copyToClipboard(label: String, text: String) {
        val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cb?.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    fun shareOrdersCsv(orders: List<CustomerOrder>) {
        val csv = buildString {
            appendLine("Name,Phone,Address,Product,Note,Source,Status")
            orders.forEach { o ->
                fun esc(s: String) = "\"${s.replace("\"", "\"\"")}\""
                appendLine(
                    listOf(o.customerName, o.phone, o.address, o.product, o.note, o.sourceApp, o.status)
                        .joinToString(",") { esc(it) }
                )
            }
        }
        runCatching {
            val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
            val file = File(exportDir, "ai_operator_orders.csv")
            file.writeText(csv)
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, "AI Mobile Operator - Order Book Export (${orders.size} orders)")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(shareIntent, "Export Orders CSV").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

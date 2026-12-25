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

    private val _pendingMessages = MutableStateFlow<List<PendingCustomerMessage>>(emptyList())
    val pendingMessages: StateFlow<List<PendingCustomerMessage>> = _pendingMessages.asStateFlow()

    fun onIncomingChatNotification(
        packageName: String,
        senderName: String,
        messageText: String,
        replyAction: Notification.Action?,
        remoteInput: RemoteInput?
    ) {
        val cleanText = messageText.trim()
        if (cleanText.isEmpty()) return

        // Guard against OTP/banking/security alerts using whole-word boundaries.
        val sensitiveChatRegex = Regex(
            pattern = """\b(otp|verification code|bkash pin|nagad pin)\b""",
            option = RegexOption.IGNORE_CASE
        )
        if (sensitiveChatRegex.containsMatchIn(cleanText)) {
            return
        }

        val now = System.currentTimeMillis()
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

        // Upgrade draft via Gemini using the auto-rotating API key pool.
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
            }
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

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ShoppingBag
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.iqoo.aioperator.data.CustomerOrder
import com.iqoo.aioperator.data.KeywordRule
import com.iqoo.aioperator.data.OperatorSettings
import com.iqoo.aioperator.data.PendingCustomerMessage
import com.iqoo.aioperator.data.ProductItem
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CustomerOrdersScreen(
    settings: OperatorSettings,
    pendingMessages: List<PendingCustomerMessage>,
    orders: List<CustomerOrder>,
    products: List<ProductItem>,
    keywordRules: List<KeywordRule>,
    onUpdateDraft: (String, String) -> Unit,
    onSendConfirmedReply: (String, String) -> Unit,
    onDismissMessage: (String) -> Unit,
    onPromoteToOrder: (PendingCustomerMessage) -> Unit,
    onAddManualOrder: (name: String, phone: String, address: String, product: String, note: String) -> Unit,
    onCycleOrderStatus: (CustomerOrder) -> Unit,
    onCopyCourier: (CustomerOrder) -> Unit,
    onDeleteOrder: (Long) -> Unit,
    onExportCsv: () -> Unit,
    onAddProduct: (name: String, price: Int, stock: String, delivery: String) -> Unit,
    onDeleteProduct: (Long) -> Unit,
    onAddRule: (keyword: String, template: String) -> Unit,
    onDeleteRule: (Long) -> Unit,
    onTogglePackage: (String) -> Unit,
    onUpdateSettings: ((OperatorSettings) -> OperatorSettings) -> Unit = {},
    onOpenNotificationSettings: () -> Unit = {}
) {
    var section by remember { mutableIntStateOf(0) } // 0: Replies, 1: Order Book, 2: Catalog & Rules
    var showAddOrder by remember { mutableStateOf(false) }
    var showAddProduct by remember { mutableStateOf(false) }
    var showAddRule by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Column {
                Text("কাস্টমার ও অর্ডার (CRM)", style = MaterialTheme.typography.headlineSmall)
                Text(
                    "Confirm-first বা অটো-রিপ্লাই • OTP/Banking SMS উপেক্ষা করা হয়",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        // Background Messenger & WhatsApp Auto-Operator card
        item {
            ObsidianCard(
                containerColor = ObsidianSurfaceHigh,
                borderColor = if (settings.bgAutoOperatorEnabled) EmeraldReady.copy(alpha = 0.55f) else CyanAccent.copy(alpha = 0.25f)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("💬 ব্যাকগ্রাউন্ড মেসেজ অটো-রিপ্লাই", style = MaterialTheme.typography.titleSmall)
                        Text("WhatsApp, Messenger ও Telegram ব্যাকগ্রাউন্ডে পড়বে", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    }
                    Switch(
                        checked = settings.bgAutoOperatorEnabled,
                        onCheckedChange = { checked ->
                            onUpdateSettings { it.copy(bgAutoOperatorEnabled = checked) }
                        },
                        modifier = Modifier.testTag("bg_auto_operator_switch")
                    )
                }
                if (settings.bgAutoOperatorEnabled) {
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("ভয়েসে পড়ে শোনাও (Voice Announce)", style = MaterialTheme.typography.bodySmall)
                            Text("নতুন মেসেজ এলে জিনি মুখে পড়ে শোনাবে", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                        }
                        Switch(
                            checked = settings.bgVoiceAnnounceEnabled,
                            onCheckedChange = { checked ->
                                onUpdateSettings { it.copy(bgVoiceAnnounceEnabled = checked) }
                            }
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("স্মার্ট অটো-রিপ্লাই (Training Brain)", style = MaterialTheme.typography.bodySmall)
                            Text("Quiet Hours বাদে সরাসরি রিপ্লাই পাঠাবে ও লগ রাখবে", style = MaterialTheme.typography.labelSmall, color = TextSecondary)
                        }
                        Switch(
                            checked = settings.bgAutoReplyEnabled,
                            onCheckedChange = { checked ->
                                onUpdateSettings { it.copy(bgAutoReplyEnabled = checked) }
                            }
                        )
                    }
                    OutlinedButton(
                        onClick = onOpenNotificationSettings,
                        modifier = Modifier.fillMaxWidth().height(48.dp)
                    ) {
                        Text("Notification Access সেটিংস খুলুন", color = CyanAccent)
                    }
                }
            }
        }

        // Section chips
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(
                    "রিপ্লাই (${pendingMessages.size})",
                    "অর্ডার বুক (${orders.size})",
                    "ক্যাটালগ ও FAQ"
                ).forEachIndexed { idx, label ->
                    FilterChip(
                        selected = section == idx,
                        onClick = { section = idx },
                        label = { Text(label, maxLines = 1) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = CyanAccent.copy(alpha = 0.2f),
                            selectedLabelColor = CyanAccent
                        ),
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("crm_section_$idx")
                    )
                }
            }
        }

        when (section) {
            0 -> {
                if (pendingMessages.isEmpty()) {
                    item {
                        ObsidianCard {
                            Text("কোনো পেন্ডিং মেসেজ নেই", style = MaterialTheme.typography.titleMedium)
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "Messenger, WhatsApp, Telegram বা Instagram থেকে নতুন কাস্টমার মেসেজ এলে এখানে কনফার্মেশনের জন্য দেখাবে। কোনো রিপ্লাই আপনার অনুমতি ছাড়া পাঠানো হয় না।",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                } else {
                    items(pendingMessages, key = { it.id }) { msg ->
                        var edited by remember(msg.id, msg.suggestedReply) { mutableStateOf(msg.suggestedReply) }
                        ObsidianCard(borderColor = CyanAccent.copy(alpha = 0.45f)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(msg.senderName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                    Spacer(Modifier.width(8.dp))
                                    StatusPill(label = msg.sourceAppLabel, accent = IndigoAccent)
                                }
                                IconButton(onClick = { onDismissMessage(msg.id) }) {
                                    Icon(Icons.Default.Close, contentDescription = "Dismiss", tint = TextSecondary)
                                }
                            }
                            Text("\"${msg.messageText}\"", style = MaterialTheme.typography.bodyMedium, color = TextPrimary)
                            if (msg.extractedPhone != null) {
                                Spacer(Modifier.height(6.dp))
                                StatusPill(label = "PHONE: ${msg.extractedPhone}", accent = EmeraldReady)
                            }
                            Spacer(Modifier.height(10.dp))
                            OutlinedTextField(
                                value = edited,
                                onValueChange = {
                                    edited = it
                                    onUpdateDraft(msg.id, it)
                                },
                                label = { Text("Banglish রিপ্লাই ড্রাফট (পাঠানোর আগে যাচাই করুন)") },
                                maxLines = 3,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = { onSendConfirmedReply(msg.id, edited) },
                                    colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = ObsidianBg),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("confirm_send_reply_${msg.id}")
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("কনফার্ম ও পাঠান")
                                }
                                OutlinedButton(
                                    onClick = { onPromoteToOrder(msg) },
                                    modifier = Modifier.height(48.dp)
                                ) {
                                    Icon(Icons.Default.ShoppingBag, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("অর্ডার")
                                }
                            }
                        }
                    }
                }
            }

            1 -> {
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = { showAddOrder = true },
                            colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = ObsidianBg),
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("add_order_button")
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("নতুন অর্ডার")
                        }
                        OutlinedButton(
                            onClick = onExportCsv,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("export_csv_button")
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("CSV শেয়ার")
                        }
                    }
                }
                if (orders.isEmpty()) {
                    item {
                        ObsidianCard {
                            Text("অর্ডার বুক খালি", style = MaterialTheme.typography.titleMedium)
                            Text("চ্যাট থেকে অটো-এক্সট্রাক্ট বা 'নতুন অর্ডার' চেপে এখানে সেভ করুন।", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                } else {
                    items(orders, key = { it.id }) { o ->
                        val statusColor = when (o.status) {
                            "CONFIRMED" -> CyanAccent
                            "COURIER" -> IndigoAccent
                            "DONE" -> EmeraldReady
                            else -> AmberWarn
                        }
                        ObsidianCard(containerColor = ObsidianSurfaceHigh) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(o.customerName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                                    Text(o.phone, style = MaterialTheme.typography.labelMedium, color = CyanAccent)
                                }
                                TextButton(onClick = { onCycleOrderStatus(o) }) {
                                    StatusPill(label = o.status, accent = statusColor)
                                }
                            }
                            if (o.address.isNotBlank()) Text("ঠিকানা: ${o.address}", style = MaterialTheme.typography.bodySmall)
                            Text("প্রোডাক্ট: ${o.product} • ${o.sourceApp}", style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                            Spacer(Modifier.height(6.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { onCopyCourier(o) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                ) {
                                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Courier Copy")
                                }
                                IconButton(onClick = { onDeleteOrder(o.id) }) {
                                    Icon(Icons.Default.DeleteOutline, contentDescription = "Delete order", tint = TextSecondary)
                                }
                            }
                        }
                    }
                }
            }

            2 -> {
                item {
                    ObsidianCard {
                        Text("মনিটর করা চ্যাট অ্যাপ", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(6.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OperatorSettings.CHAT_APP_LABELS.forEach { (pkg, label) ->
                                val active = pkg in settings.monitoredPackages
                                FilterChip(
                                    selected = active,
                                    onClick = { onTogglePackage(pkg) },
                                    label = { Text(label) },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = EmeraldReady.copy(alpha = 0.2f),
                                        selectedLabelColor = EmeraldReady
                                    )
                                )
                            }
                        }
                    }
                }
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Product Catalog (${products.size})", style = MaterialTheme.typography.titleMedium)
                        OutlinedButton(onClick = { showAddProduct = true }, modifier = Modifier.height(48.dp)) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("যোগ")
                        }
                    }
                }
                items(products, key = { it.id }) { p ->
                    ObsidianCard(containerColor = ObsidianSurfaceHigh, contentPadding = PaddingValues(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(p.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Text("৳${p.priceBdt} • ${p.stockStatus}", style = MaterialTheme.typography.labelMedium, color = EmeraldReady)
                                Text(p.deliveryNote, style = MaterialTheme.typography.bodySmall)
                            }
                            IconButton(onClick = { onDeleteProduct(p.id) }) {
                                Icon(Icons.Default.DeleteOutline, contentDescription = "Delete product", tint = TextSecondary)
                            }
                        }
                    }
                }
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("FAQ Keyword Rules (${keywordRules.size})", style = MaterialTheme.typography.titleMedium)
                        OutlinedButton(onClick = { showAddRule = true }, modifier = Modifier.height(48.dp)) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("রুল")
                        }
                    }
                }
                items(keywordRules, key = { it.id }) { r ->
                    ObsidianCard(containerColor = ObsidianSurfaceHigh, contentPadding = PaddingValues(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(r.keyword, style = MaterialTheme.typography.labelMedium, color = CyanAccent)
                                Text(r.replyTemplate, style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                            }
                            IconButton(onClick = { onDeleteRule(r.id) }) {
                                Icon(Icons.Default.DeleteOutline, contentDescription = "Delete rule", tint = TextSecondary)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddOrder) {
        var name by remember { mutableStateOf("") }
        var phone by remember { mutableStateOf("") }
        var address by remember { mutableStateOf("") }
        var product by remember { mutableStateOf("") }
        var note by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAddOrder = false },
            containerColor = ObsidianSurfaceHigh,
            title = { Text("নতুন অর্ডার লিখুন", color = TextPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("কাস্টমার নাম") }, singleLine = true)
                    OutlinedTextField(value = phone, onValueChange = { phone = it }, label = { Text("মোবাইল (01...)") }, singleLine = true)
                    OutlinedTextField(value = address, onValueChange = { address = it }, label = { Text("ঠিকানা") })
                    OutlinedTextField(value = product, onValueChange = { product = it }, label = { Text("প্রোডাক্ট") }, singleLine = true)
                    OutlinedTextField(value = note, onValueChange = { note = it }, label = { Text("নোট") }, singleLine = true)
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onAddManualOrder(name, phone, address, product, note)
                        showAddOrder = false
                    },
                    enabled = phone.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = ObsidianBg)
                ) { Text("সেভ") }
            },
            dismissButton = {
                TextButton(onClick = { showAddOrder = false }) { Text("বাতিল", color = TextSecondary) }
            }
        )
    }

    if (showAddProduct) {
        var name by remember { mutableStateOf("") }
        var price by remember { mutableStateOf("") }
        var stock by remember { mutableStateOf("In Stock") }
        var delivery by remember { mutableStateOf("ঢাকায় ৭০৳, বাইরে ১৩০৳") }
        AlertDialog(
            onDismissRequest = { showAddProduct = false },
            containerColor = ObsidianSurfaceHigh,
            title = { Text("প্রোডাক্ট যোগ করুন", color = TextPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("নাম") }, singleLine = true)
                    OutlinedTextField(value = price, onValueChange = { price = it.filter(Char::isDigit) }, label = { Text("দাম (BDT)") }, singleLine = true)
                    OutlinedTextField(value = stock, onValueChange = { stock = it }, label = { Text("স্টক স্ট্যাটাস") }, singleLine = true)
                    OutlinedTextField(value = delivery, onValueChange = { delivery = it }, label = { Text("ডেলিভারি নোট") })
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onAddProduct(name, price.toIntOrNull() ?: 0, stock, delivery)
                        showAddProduct = false
                    },
                    enabled = name.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = ObsidianBg)
                ) { Text("সেভ") }
            },
            dismissButton = {
                TextButton(onClick = { showAddProduct = false }) { Text("বাতিল", color = TextSecondary) }
            }
        )
    }

    if (showAddRule) {
        var kw by remember { mutableStateOf("") }
        var tpl by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showAddRule = false },
            containerColor = ObsidianSurfaceHigh,
            title = { Text("নতুন FAQ Keyword Rule", color = TextPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = kw, onValueChange = { kw = it }, label = { Text("কীওয়ার্ড (কমা দিয়ে)") }, singleLine = true)
                    OutlinedTextField(value = tpl, onValueChange = { tpl = it }, label = { Text("Banglish রিপ্লাই টেমপ্লেট") }, maxLines = 3)
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onAddRule(kw, tpl)
                        showAddRule = false
                    },
                    enabled = kw.isNotBlank() && tpl.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(containerColor = CyanAccent, contentColor = ObsidianBg)
                ) { Text("সেভ") }
            },
            dismissButton = {
                TextButton(onClick = { showAddRule = false }) { Text("বাতিল", color = TextSecondary) }
            }
        )
    }
}

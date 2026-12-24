package com.iqoo.aioperator.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.iqoo.aioperator.security.VaultCrypto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class OperatorDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    private val lock = Any()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _playbooks = MutableStateFlow<List<WorkflowPlaybook>>(emptyList())
    val playbooks: StateFlow<List<WorkflowPlaybook>> = _playbooks.asStateFlow()

    private val _products = MutableStateFlow<List<ProductItem>>(emptyList())
    val products: StateFlow<List<ProductItem>> = _products.asStateFlow()

    private val _keywordRules = MutableStateFlow<List<KeywordRule>>(emptyList())
    val keywordRules: StateFlow<List<KeywordRule>> = _keywordRules.asStateFlow()

    private val _orders = MutableStateFlow<List<CustomerOrder>>(emptyList())
    val orders: StateFlow<List<CustomerOrder>> = _orders.asStateFlow()

    private val _clipboardItems = MutableStateFlow<List<ClipboardEntry>>(emptyList())
    val clipboardItems: StateFlow<List<ClipboardEntry>> = _clipboardItems.asStateFlow()

    private val _vaultMacros = MutableStateFlow<List<VaultMacro>>(emptyList())
    val vaultMacros: StateFlow<List<VaultMacro>> = _vaultMacros.asStateFlow()

    private val _auditLogs = MutableStateFlow<List<AuditLogEntry>>(emptyList())
    val auditLogs: StateFlow<List<AuditLogEntry>> = _auditLogs.asStateFlow()

    init {
        ioScope.launch { refreshAll() }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE workflow_playbooks (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                voice_trigger TEXT NOT NULL,
                prompt_template TEXT NOT NULL,
                max_steps INTEGER NOT NULL DEFAULT 12,
                last_run_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE product_catalog (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                price_bdt INTEGER NOT NULL,
                stock_status TEXT NOT NULL,
                delivery_note TEXT NOT NULL,
                details TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE keyword_rules (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                keyword TEXT NOT NULL,
                reply_template TEXT NOT NULL,
                require_confirm INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE customer_orders (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                customer_name TEXT NOT NULL,
                phone TEXT NOT NULL,
                address TEXT NOT NULL,
                product TEXT NOT NULL,
                note TEXT NOT NULL,
                source_app TEXT NOT NULL,
                status TEXT NOT NULL DEFAULT 'NEW',
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE clipboard_items (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                content TEXT NOT NULL,
                label TEXT NOT NULL,
                is_pinned INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE vault_macros (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                category TEXT NOT NULL,
                encrypted_value TEXT NOT NULL,
                voice_shortcut TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE audit_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                task_goal TEXT NOT NULL,
                step_index INTEGER NOT NULL,
                action_type TEXT NOT NULL,
                target_summary TEXT NOT NULL,
                result_status TEXT NOT NULL,
                checkpoint_triggered INTEGER NOT NULL DEFAULT 0,
                timestamp INTEGER NOT NULL
            )
            """.trimIndent()
        )
        seedInitialData(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Keep user data intact for future schema migrations.
    }

    private fun seedInitialData(db: SQLiteDatabase) {
        val playbooks = listOf(
            Triple(
                "মেসেঞ্জার চেক করো",
                "মেসেঞ্জার চেক করো",
                "Messenger খুলে নতুন কাস্টমার মেসেজগুলো দেখো, কিন্তু কোনো রিপ্লাই নিজে পাঠাবে না—আমাকে পড়ে শোনাও।"
            ),
            Triple(
                "অর্ডার কপি করে সাজাও",
                "অর্ডার কপি করে সাজাও",
                "বর্তমান চ্যাটের নাম, মোবাইল নম্বর (01...), ঠিকানা ও প্রোডাক্ট তথ্য বের করে কপি করো এবং Order Book-এ সেভ করার জন্য প্রস্তুত করো।"
            ),
            Triple(
                "স্ক্রিন বাংলায় অনুবাদ করো",
                "স্ক্রিন অনুবাদ করো",
                "বর্তমান স্ক্রিনের সব ইংরেজি লেখা স্ক্যান করে সহজ বাংলায় সারসংক্ষেপ ও অনুবাদ বলো।"
            ),
            Triple(
                "WhatsApp স্ট্যাটাস দেখো",
                "হোয়াটসঅ্যাপ চেক করো",
                "WhatsApp খুলে অপঠিত মেসেজ লিস্ট দেখাও। পেমেন্ট বা OTP স্ক্রিন এলে থেমে যাও।"
            )
        )
        playbooks.forEach { (title, trigger, prompt) ->
            db.insert("workflow_playbooks", null, ContentValues().apply {
                put("title", title)
                put("voice_trigger", trigger)
                put("prompt_template", prompt)
                put("max_steps", 10)
                put("last_run_at", 0L)
            })
        }

        val products = listOf(
            ProductItem(
                name = "Smart Watch Pro AMOLED",
                priceBdt = 1850,
                stockStatus = "In Stock",
                deliveryNote = "ঢাকার ভেতরে ৭০৳, বাইরে ১৩০৳",
                details = "Bluetooth calling, 7 days battery, 6 months warranty"
            ),
            ProductItem(
                name = "Wireless Earbuds ANC",
                priceBdt = 1150,
                stockStatus = "In Stock",
                deliveryNote = "ক্যাশ অন ডেলিভারি (COD) অ্যাভেইলেবল",
                details = "Low latency gaming mode, Type-C fast charge"
            ),
            ProductItem(
                name = "Power Bank 20000mAh PD",
                priceBdt = 1650,
                stockStatus = "Limited Stock",
                deliveryNote = "ঢাকায় ২৪-৪৮ ঘণ্টায় ডেলিভারি",
                details = "22.5W fast charging, dual USB + Type-C"
            )
        )
        products.forEach { p ->
            db.insert("product_catalog", null, ContentValues().apply {
                put("name", p.name)
                put("price_bdt", p.priceBdt)
                put("stock_status", p.stockStatus)
                put("delivery_note", p.deliveryNote)
                put("details", p.details)
            })
        }

        val rules = listOf(
            KeywordRule(
                keyword = "price,dam,দাম,কত",
                replyTemplate = "Assalamu Alaikum! ভাইয়া, এই প্রোডাক্টটির প্রাইস আমাদের ক্যাটালগ অনুযায়ী দেয়া আছে। কোন কালার/মডেল নিতে চান জানাবেন প্লিজ।"
            ),
            KeywordRule(
                keyword = "delivery,charge,ডেলিভারি,চার্জ",
                replyTemplate = "ঢাকার ভেতরে ডেলিভারি চার্জ ৭০ টাকা এবং ঢাকার বাইরে ১৩০ টাকা। সারা বাংলাদেশে ক্যাশ অন ডেলিভারি (COD) পাবেন।"
            ),
            KeywordRule(
                keyword = "cod,cash,ক্যাশ অন",
                replyTemplate = "জি ভাইয়া, সম্পূর্ণ ক্যাশ অন ডেলিভারি পাবেন। প্রোডাক্ট হাতে পেয়ে চেক করে পেমেন্ট করতে পারবেন।"
            ),
            KeywordRule(
                keyword = "order,অর্ডার,nibo,নিব",
                replyTemplate = "অর্ডার কনফার্ম করতে আপনার নাম, সম্পূর্ণ ঠিকানা ও একটি সচল মোবাইল নম্বর (01...) দিন প্লিজ।"
            )
        )
        rules.forEach { r ->
            db.insert("keyword_rules", null, ContentValues().apply {
                put("keyword", r.keyword)
                put("reply_template", r.replyTemplate)
                put("require_confirm", 1)
            })
        }

        val now = System.currentTimeMillis()
        db.insert("clipboard_items", null, ContentValues().apply {
            put("content", "ঢাকার ভেতরে ৭০৳ | ঢাকার বাইরে ১৩০৳ | ২৪-৭২ ঘণ্টায় ডেলিভারি")
            put("label", "Delivery Info")
            put("is_pinned", 1)
            put("created_at", now)
        })
        db.insert("clipboard_items", null, ContentValues().apply {
            put("content", "অর্ডার কনফার্ম করতে নাম, ঠিকানা ও 01XXXXXXXXX নম্বর দিন।")
            put("label", "Order Prompt")
            put("is_pinned", 1)
            put("created_at", now - 60_000L)
        })

        // Seed non-sensitive vault macro templates encrypted via Android Keystore.
        val sampleMacros = listOf(
            Triple("Delivery Charge Template", "Courier", "Inside Dhaka: 70 BDT\nOutside Dhaka: 130 BDT\nCOD Available"),
            Triple("Order Confirmation Msg", "Macro", "Apnar order confirm hoyeche! Delivery rider call korbe."),
            Triple("bKash Payment Slot (Edit)", "Payment", "bKash Personal: [Tap Edit to add your number]")
        )
        sampleMacros.forEach { (title, cat, raw) ->
            val enc = VaultCrypto.encrypt(raw).ifBlank { raw }
            db.insert("vault_macros", null, ContentValues().apply {
                put("title", title)
                put("category", cat)
                put("encrypted_value", enc)
                put("voice_shortcut", title.lowercase())
            })
        }
    }

    suspend fun refreshAll() = withContext(Dispatchers.IO) {
        synchronized(lock) {
            _playbooks.value = queryPlaybooks()
            _products.value = queryProducts()
            _keywordRules.value = queryKeywordRules()
            _orders.value = queryOrders()
            _clipboardItems.value = queryClipboardItems()
            _vaultMacros.value = queryVaultMacros()
            _auditLogs.value = queryAuditLogs()
        }
    }

    // Playbooks
    private fun queryPlaybooks(): List<WorkflowPlaybook> = buildList {
        readableDatabase.rawQuery(
            "SELECT id, title, voice_trigger, prompt_template, max_steps, last_run_at FROM workflow_playbooks ORDER BY id DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                add(
                    WorkflowPlaybook(
                        id = c.getLong(0),
                        title = c.getString(1),
                        voiceTrigger = c.getString(2),
                        promptTemplate = c.getString(3),
                        maxSteps = c.getInt(4),
                        lastRunAt = c.getLong(5)
                    )
                )
            }
        }
    }

    suspend fun savePlaybook(playbook: WorkflowPlaybook) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val values = ContentValues().apply {
                put("title", playbook.title.trim())
                put("voice_trigger", playbook.voiceTrigger.trim())
                put("prompt_template", playbook.promptTemplate.trim())
                put("max_steps", playbook.maxSteps.coerceIn(3, 30))
                put("last_run_at", playbook.lastRunAt)
            }
            if (playbook.id == 0L) {
                writableDatabase.insert("workflow_playbooks", null, values)
            } else {
                writableDatabase.update("workflow_playbooks", values, "id=?", arrayOf(playbook.id.toString()))
            }
            _playbooks.value = queryPlaybooks()
        }
    }

    suspend fun markPlaybookRun(id: Long) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            writableDatabase.update(
                "workflow_playbooks",
                ContentValues().apply { put("last_run_at", System.currentTimeMillis()) },
                "id=?",
                arrayOf(id.toString())
            )
            _playbooks.value = queryPlaybooks()
        }
    }

    suspend fun deletePlaybook(id: Long) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            writableDatabase.delete("workflow_playbooks", "id=?", arrayOf(id.toString()))
            _playbooks.value = queryPlaybooks()
        }
    }

    // Products
    private fun queryProducts(): List<ProductItem> = buildList {
        readableDatabase.rawQuery(
            "SELECT id, name, price_bdt, stock_status, delivery_note, details FROM product_catalog ORDER BY id DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                add(
                    ProductItem(
                        id = c.getLong(0),
                        name = c.getString(1),
                        priceBdt = c.getInt(2),
                        stockStatus = c.getString(3),
                        deliveryNote = c.getString(4),
                        details = c.getString(5)
                    )
                )
            }
        }
    }

    suspend fun saveProduct(product: ProductItem) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val values = ContentValues().apply {
                put("name", product.name.trim())
                put("price_bdt", product.priceBdt)
                put("stock_status", product.stockStatus.trim())
                put("delivery_note", product.deliveryNote.trim())
                put("details", product.details.trim())
            }
            if (product.id == 0L) {
                writableDatabase.insert("product_catalog", null, values)
            } else {
                writableDatabase.update("product_catalog", values, "id=?", arrayOf(product.id.toString()))
            }
            _products.value = queryProducts()
        }
    }

    suspend fun deleteProduct(id: Long) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            writableDatabase.delete("product_catalog", "id=?", arrayOf(id.toString()))
            _products.value = queryProducts()
        }
    }

    // Keyword rules
    private fun queryKeywordRules(): List<KeywordRule> = buildList {
        readableDatabase.rawQuery(
            "SELECT id, keyword, reply_template, require_confirm FROM keyword_rules ORDER BY id DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                add(
                    KeywordRule(
                        id = c.getLong(0),
                        keyword = c.getString(1),
                        replyTemplate = c.getString(2),
                        requireConfirm = c.getInt(3) == 1
                    )
                )
            }
        }
    }

    suspend fun saveKeywordRule(rule: KeywordRule) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val values = ContentValues().apply {
                put("keyword", rule.keyword.trim())
                put("reply_template", rule.replyTemplate.trim())
                put("require_confirm", if (rule.requireConfirm) 1 else 0)
            }
            if (rule.id == 0L) {
                writableDatabase.insert("keyword_rules", null, values)
            } else {
                writableDatabase.update("keyword_rules", values, "id=?", arrayOf(rule.id.toString()))
            }
            _keywordRules.value = queryKeywordRules()
        }
    }

    suspend fun deleteKeywordRule(id: Long) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            writableDatabase.delete("keyword_rules", "id=?", arrayOf(id.toString()))
            _keywordRules.value = queryKeywordRules()
        }
    }

    // Orders
    private fun queryOrders(): List<CustomerOrder> = buildList {
        readableDatabase.rawQuery(
            "SELECT id, customer_name, phone, address, product, note, source_app, status, created_at FROM customer_orders ORDER BY created_at DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                add(
                    CustomerOrder(
                        id = c.getLong(0),
                        customerName = c.getString(1),
                        phone = c.getString(2),
                        address = c.getString(3),
                        product = c.getString(4),
                        note = c.getString(5),
                        sourceApp = c.getString(6),
                        status = c.getString(7),
                        createdAt = c.getLong(8)
                    )
                )
            }
        }
    }

    suspend fun saveOrder(order: CustomerOrder) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val values = ContentValues().apply {
                put("customer_name", order.customerName.trim())
                put("phone", order.phone.trim())
                put("address", order.address.trim())
                put("product", order.product.trim())
                put("note", order.note.trim())
                put("source_app", order.sourceApp.trim())
                put("status", order.status)
                put("created_at", order.createdAt)
            }
            if (order.id == 0L) {
                writableDatabase.insert("customer_orders", null, values)
            } else {
                writableDatabase.update("customer_orders", values, "id=?", arrayOf(order.id.toString()))
            }
            _orders.value = queryOrders()
        }
    }

    suspend fun updateOrderStatus(id: Long, status: String) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            writableDatabase.update(
                "customer_orders",
                ContentValues().apply { put("status", status) },
                "id=?",
                arrayOf(id.toString())
            )
            _orders.value = queryOrders()
        }
    }

    suspend fun deleteOrder(id: Long) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            writableDatabase.delete("customer_orders", "id=?", arrayOf(id.toString()))
            _orders.value = queryOrders()
        }
    }

    // Clipboard (max 25 recent + pinned)
    private fun queryClipboardItems(): List<ClipboardEntry> = buildList {
        readableDatabase.rawQuery(
            "SELECT id, content, label, is_pinned, created_at FROM clipboard_items ORDER BY is_pinned DESC, created_at DESC LIMIT 25",
            null
        ).use { c ->
            while (c.moveToNext()) {
                add(
                    ClipboardEntry(
                        id = c.getLong(0),
                        content = c.getString(1),
                        label = c.getString(2),
                        isPinned = c.getInt(3) == 1,
                        createdAt = c.getLong(4)
                    )
                )
            }
        }
    }

    suspend fun addClipboardItem(content: String, label: String = "Clip", pinned: Boolean = false) =
        withContext(Dispatchers.IO) {
            val trimmed = content.trim()
            if (trimmed.isEmpty()) return@withContext
            synchronized(lock) {
                val existing = queryClipboardItems().firstOrNull { it.content == trimmed }
                if (existing != null) {
                    writableDatabase.update(
                        "clipboard_items",
                        ContentValues().apply { put("created_at", System.currentTimeMillis()) },
                        "id=?",
                        arrayOf(existing.id.toString())
                    )
                } else {
                    writableDatabase.insert("clipboard_items", null, ContentValues().apply {
                        put("content", trimmed)
                        put("label", label.ifBlank { "Clip" })
                        put("is_pinned", if (pinned) 1 else 0)
                        put("created_at", System.currentTimeMillis())
                    })
                    // Trim unpinned overflow beyond 25 total items
                    writableDatabase.execSQL(
                        """
                        DELETE FROM clipboard_items
                        WHERE is_pinned = 0 AND id NOT IN (
                            SELECT id FROM clipboard_items ORDER BY is_pinned DESC, created_at DESC LIMIT 25
                        )
                        """.trimIndent()
                    )
                }
                _clipboardItems.value = queryClipboardItems()
            }
        }

    suspend fun toggleClipboardPin(id: Long, currentPinned: Boolean) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            writableDatabase.update(
                "clipboard_items",
                ContentValues().apply { put("is_pinned", if (currentPinned) 0 else 1) },
                "id=?",
                arrayOf(id.toString())
            )
            _clipboardItems.value = queryClipboardItems()
        }
    }

    suspend fun deleteClipboardItem(id: Long) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            writableDatabase.delete("clipboard_items", "id=?", arrayOf(id.toString()))
            _clipboardItems.value = queryClipboardItems()
        }
    }

    suspend fun clearUnpinnedClipboard() = withContext(Dispatchers.IO) {
        synchronized(lock) {
            writableDatabase.delete("clipboard_items", "is_pinned=0", null)
            _clipboardItems.value = queryClipboardItems()
        }
    }

    // Vault macros (encrypted before persisting)
    private fun queryVaultMacros(): List<VaultMacro> = buildList {
        readableDatabase.rawQuery(
            "SELECT id, title, category, encrypted_value, voice_shortcut FROM vault_macros ORDER BY id DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                add(
                    VaultMacro(
                        id = c.getLong(0),
                        title = c.getString(1),
                        category = c.getString(2),
                        encryptedValue = c.getString(3),
                        voiceShortcut = c.getString(4)
                    )
                )
            }
        }
    }

    suspend fun saveVaultMacro(
        id: Long = 0L,
        title: String,
        category: String,
        plainValue: String,
        voiceShortcut: String
    ) = withContext(Dispatchers.IO) {
        val encrypted = VaultCrypto.encrypt(plainValue)
        if (encrypted.isEmpty()) return@withContext
        synchronized(lock) {
            val values = ContentValues().apply {
                put("title", title.trim())
                put("category", category.trim().ifBlank { "Template" })
                put("encrypted_value", encrypted)
                put("voice_shortcut", voiceShortcut.trim())
            }
            if (id == 0L) {
                writableDatabase.insert("vault_macros", null, values)
            } else {
                writableDatabase.update("vault_macros", values, "id=?", arrayOf(id.toString()))
            }
            _vaultMacros.value = queryVaultMacros()
        }
    }

    suspend fun deleteVaultMacro(id: Long) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            writableDatabase.delete("vault_macros", "id=?", arrayOf(id.toString()))
            _vaultMacros.value = queryVaultMacros()
        }
    }

    // Audit logs
    private fun queryAuditLogs(): List<AuditLogEntry> = buildList {
        readableDatabase.rawQuery(
            "SELECT id, task_goal, step_index, action_type, target_summary, result_status, checkpoint_triggered, timestamp FROM audit_logs ORDER BY timestamp DESC LIMIT 150",
            null
        ).use { c ->
            while (c.moveToNext()) {
                add(
                    AuditLogEntry(
                        id = c.getLong(0),
                        taskGoal = c.getString(1),
                        stepIndex = c.getInt(2),
                        actionType = c.getString(3),
                        targetSummary = c.getString(4),
                        resultStatus = c.getString(5),
                        checkpointTriggered = c.getInt(6) == 1,
                        timestamp = c.getLong(7)
                    )
                )
            }
        }
    }

    suspend fun appendAuditLog(entry: AuditLogEntry) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            writableDatabase.insert("audit_logs", null, ContentValues().apply {
                put("task_goal", entry.taskGoal)
                put("step_index", entry.stepIndex)
                put("action_type", entry.actionType)
                put("target_summary", entry.targetSummary)
                put("result_status", entry.resultStatus)
                put("checkpoint_triggered", if (entry.checkpointTriggered) 1 else 0)
                put("timestamp", entry.timestamp)
            })
            writableDatabase.execSQL(
                "DELETE FROM audit_logs WHERE id NOT IN (SELECT id FROM audit_logs ORDER BY timestamp DESC LIMIT 150)"
            )
            _auditLogs.value = queryAuditLogs()
        }
    }

    suspend fun clearAuditLogs() = withContext(Dispatchers.IO) {
        synchronized(lock) {
            writableDatabase.delete("audit_logs", null, null)
            _auditLogs.value = emptyList()
        }
    }

    companion object {
        private const val DB_NAME = "ai_operator.db"
        private const val DB_VERSION = 1

        @Volatile
        private var INSTANCE: OperatorDatabase? = null

        fun getInstance(context: Context): OperatorDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: OperatorDatabase(context).also { INSTANCE = it }
            }
        }
    }
}

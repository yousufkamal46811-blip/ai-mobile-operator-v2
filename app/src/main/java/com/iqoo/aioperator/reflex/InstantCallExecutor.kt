package com.iqoo.aioperator.reflex

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

data class CachedContact(
    val displayName: String,
    val phoneNumber: String,
    val normalizedNumber: String
)

sealed interface InstantCallResult {
    data object NotCallCommand : InstantCallResult
    data class Dialed(val spokenBangla: String, val targetName: String, val number: String, val directCall: Boolean) : InstantCallResult
    data class NeedPermission(val spokenBangla: String, val fallbackOpenedDialer: Boolean) : InstantCallResult
    data class AskWho(val spokenBangla: String) : InstantCallResult
    data class ContactNotFound(val spokenBangla: String, val query: String) : InstantCallResult
}

/**
 * Zero-wait direct phone calling engine (Siri-style ACTION_CALL).
 * Pre-indexes device contacts in RAM with Bangla-to-English phonetic matching
 * so "রহিমকে কল করো" / "বাবাকে ফোন দাও" / "০১৭... কল করো" rings immediately on millisecond 0!
 */
class InstantCallExecutor(
    context: Context,
    private val onRequestCallPermissions: (() -> Unit)? = null
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cachedContacts: List<CachedContact> = emptyList()

    @Volatile
    private var lastIndexTimeMs: Long = 0L

    init {
        refreshContactsAsync()
    }

    fun refreshContactsAsync() {
        scope.launch {
            loadContactsIntoRam()
        }
    }

    private fun hasReadContacts(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasCallPhone(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun loadContactsIntoRam(): List<CachedContact> {
        if (!hasReadContacts()) {
            return cachedContacts
        }
        val list = mutableListOf<CachedContact>()
        val seen = mutableSetOf<String>()
        runCatching {
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            appContext.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (cursor.moveToNext()) {
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty().trim() else ""
                    val rawNum = if (numIdx >= 0) cursor.getString(numIdx).orEmpty().trim() else ""
                    val clean = rawNum.replace(Regex("""[^\d+]"""), "")
                    if (name.isBlank() || clean.length < 3) continue
                    val key = "${name.lowercase()}|$clean"
                    if (seen.add(key)) {
                        list.add(CachedContact(name, rawNum, clean))
                    }
                }
            }
        }
        cachedContacts = list
        lastIndexTimeMs = System.currentTimeMillis()
        return list
    }

    fun isCallCommand(rawText: String): Boolean {
        val lower = rawText.trim().lowercase()
        if (lower.isEmpty()) return false
        return CALL_VERBS.any { lower.contains(it) } &&
            // Avoid hijacking WhatsApp/Messenger video call phrasing unless clearly phone call
            !lower.contains("মেসেঞ্জার") &&
            !lower.contains("হোয়াটসঅ্যাপ") &&
            !lower.contains("হোয়াটসঅ্যাপ") &&
            !lower.contains("telegram") &&
            !lower.contains("টেলিগ্রাম")
    }

    /**
     * Executes phone call Intent IMMEDIATELY on millisecond 0 when matched,
     * NEVER waiting for TTS confirmation speech!
     */
    fun tryExecuteInstantCall(rawText: String): InstantCallResult {
        if (!isCallCommand(rawText)) return InstantCallResult.NotCallCommand

        // 1) Check direct spoken phone number first (works even without READ_CONTACTS!)
        val spokenNumber = BanglaPhoneticMatcher.extractSpokenPhoneNumber(rawText)
        if (spokenNumber != null) {
            return placeCallImmediately(displayName = spokenNumber, number = spokenNumber)
        }

        // 2) Extract callee name by removing call trigger verbs and filler tokens
        val calleeQuery = extractCalleeName(rawText)
        if (calleeQuery.isBlank()) {
            // Just "কল করো" / "ফোন দাও" -> open dialer immediately & ask who!
            openDialerImmediately(null)
            return InstantCallResult.AskWho("কাকে কল করবো বলুন?")
        }

        // 3) Check READ_CONTACTS permission
        if (!hasReadContacts()) {
            onRequestCallPermissions?.invoke()
            openDialerImmediately(null)
            return InstantCallResult.NeedPermission(
                spokenBangla = "কন্টাক্ট থেকে '$calleeQuery'-কে সরাসরি কল করতে দ্রুত কল ও কন্টাক্ট পারমিশন দিন।",
                fallbackOpenedDialer = true
            )
        }

        // Ensure RAM index is populated/fresh
        val contacts = if (cachedContacts.isEmpty() || System.currentTimeMillis() - lastIndexTimeMs > CACHE_TTL_MS) {
            loadContactsIntoRam()
        } else {
            cachedContacts
        }

        if (contacts.isEmpty()) {
            openDialerImmediately(null)
            return InstantCallResult.ContactNotFound(
                spokenBangla = "ফোনে কোনো সেভ করা কন্টাক্ট পাওয়া যায়নি। ডায়ালার খুলে দিয়েছি।",
                query = calleeQuery
            )
        }

        val queryVariants = BanglaPhoneticMatcher.expandQueryVariants(calleeQuery)
        var bestContact: CachedContact? = null
        var bestScore = 0
        for (c in contacts) {
            val score = BanglaPhoneticMatcher.scoreNameMatch(queryVariants, c.displayName)
            if (score > bestScore) {
                bestScore = score
                bestContact = c
            }
        }

        // Fallback: check individual query tokens for names like "করিম ভাই" -> "Karim"
        if (bestContact == null || bestScore < 64) {
            val tokens = calleeQuery.split(Regex("""\s+"""))
                .map { BanglaPhoneticMatcher.stripBanglaSuffixes(it) }
                .filter { it.length >= 2 }
            for (tok in tokens) {
                val tv = BanglaPhoneticMatcher.expandQueryVariants(tok)
                for (c in contacts) {
                    val sc = BanglaPhoneticMatcher.scoreNameMatch(tv, c.displayName)
                    if (sc > bestScore) {
                        bestScore = sc
                        bestContact = c
                    }
                }
            }
        }

        return if (bestContact != null && bestScore >= 64) {
            placeCallImmediately(bestContact.displayName, bestContact.normalizedNumber)
        } else {
            openDialerImmediately(null)
            InstantCallResult.ContactNotFound(
                spokenBangla = "'$calleeQuery' নামে কোনো কন্টাক্ট পাইনি। কাকে কল করবো আবার বলবেন কি?",
                query = calleeQuery
            )
        }
    }

    private fun placeCallImmediately(displayName: String, number: String): InstantCallResult {
        val cleanNumber = number.replace(Regex("""[^\d+]"""), "")
        val callPerm = hasCallPhone()
        val action = if (callPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val intent = Intent(action, Uri.parse("tel:$cleanNumber")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val launched = runCatching {
            appContext.startActivity(intent)
            true
        }.getOrDefault(false)

        if (!callPerm) {
            onRequestCallPermissions?.invoke()
            return InstantCallResult.NeedPermission(
                spokenBangla = "$displayName-এর নম্বর ডায়ালারে দিয়েছি। সরাসরি কল করার জন্য কল পারমিশন দিন।",
                fallbackOpenedDialer = launched
            )
        }

        return if (launched) {
            InstantCallResult.Dialed(
                spokenBangla = "জি, $displayName-কে কল করছি।",
                targetName = displayName,
                number = cleanNumber,
                directCall = true
            )
        } else {
            InstantCallResult.ContactNotFound("দুঃখিত, কল শুরু করা যায়নি।", displayName)
        }
    }

    private fun openDialerImmediately(number: String?) {
        val uri = if (!number.isNullOrBlank()) Uri.parse("tel:$number") else Uri.parse("tel:")
        runCatching {
            appContext.startActivity(
                Intent(Intent.ACTION_DIAL, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
            )
        }
    }

    private fun extractCalleeName(rawText: String): String {
        var working = rawText.trim()
        // Strip leading wake words or polite prefixes
        val stripPatterns = listOf(
            "একটু ", "দয়া করে ", "প্লিজ ", "এখন ", "এখনই ", "তাড়াতাড়ি ",
            "জিনি ", "হেই জিনি ", "জিনি, ", "অপারেটর ",
            "কল করো", "কল দাও", "কল কর", "কল দিন", "কল লাগাও", "কল দেন",
            "ফোন করো", "ফোন দাও", "ফোন কর", "ফোন দিন", "ফোন লাগাও", "ফোন দেন",
            "ডায়াল করো", "ডায়াল করো", "ডায়াল কর", "ডায়াল কর", "ডায়াল", "ডায়াল",
            "নম্বরে", "নাম্বারে", "নম্বর", "নাম্বার", "call ", "dial ", "phone "
        )
        for (p in stripPatterns) {
            working = working.replace(p, " ", ignoreCase = true)
        }
        return working
            .replace(Regex("""[।,!?;:'"`—-]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .let { candidate ->
                val parts = candidate.split(" ").filter { it.isNotBlank() }
                parts.map { BanglaPhoneticMatcher.stripBanglaSuffixes(it) }.joinToString(" ").trim()
            }
    }

    companion object {
        private const val CACHE_TTL_MS = 5 * 60_000L
        private val CALL_VERBS = listOf(
            "কল করো", "কল দাও", "কল কর", "কল দিন", "কল লাগাও", "কল দেন",
            "ফোন করো", "ফোন দাও", "ফোন কর", "ফোন দিন", "ফোন লাগাও", "ফোন দেন",
            "ডায়াল করো", "ডায়াল করো", "ডায়াল", "ডায়াল",
            "call ", "dial ", "make a call", "call"
        )
    }
}

package com.iqoo.aioperator.reflex

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.provider.MediaStore
import com.iqoo.aioperator.agent.LocalActionRouter
import com.iqoo.aioperator.service.OperatorAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

data class IndexedApp(
    val label: String,
    val packageName: String,
    val lowerLabel: String,
    val lowerPkg: String
)

sealed interface InstantReflexResult {
    data object NotHandled : InstantReflexResult
    data class EmergencyStop(val spokenBangla: String) : InstantReflexResult
    data class Executed(val spokenBangla: String) : InstantReflexResult
    data class LaunchedWithSubGoal(val spokenBangla: String, val remainingGoal: String) : InstantReflexResult
}

/**
 * Siri-style zero-latency (<80ms) on-device reflex engine.
 * Pre-indexes ALL launchable apps + device contacts in RAM at startup.
 * ALWAYS fires Android Intents on millisecond 0 BEFORE speaking confirmation concurrently!
 */
class InstantReflexRouter(
    context: Context,
    onRequestCallPermissions: (() -> Unit)? = null
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cameraManager = appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager

    val callExecutor = InstantCallExecutor(appContext, onRequestCallPermissions)

    @Volatile
    private var indexedApps: List<IndexedApp> = emptyList()

    @Volatile
    private var torchEnabled = false

    init {
        refreshIndexesAsync()
    }

    fun refreshIndexesAsync() {
        scope.launch {
            indexAllLaunchableApps()
            callExecutor.loadContactsIntoRam()
        }
    }

    private fun indexAllLaunchableApps(): List<IndexedApp> {
        val pm = appContext.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val result = runCatching { pm.queryIntentActivities(mainIntent, 0) }
            .getOrDefault(emptyList())
            .mapNotNull { ri ->
                val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg)
                IndexedApp(
                    label = label,
                    packageName = pkg,
                    lowerLabel = label.lowercase(),
                    lowerPkg = pkg.lowercase()
                )
            }
            .distinctBy { it.packageName }
        indexedApps = result
        return result
    }

    /**
     * Used by BulletproofBanglaVoiceEngine to trigger ULTRA-FAST 700ms silence commit
     * for app-open / call / hardware reflex commands vs 1200ms for general questions.
     */
    fun looksLikeInstantReflexCommand(partialText: String): Boolean {
        val lower = partialText.trim().lowercase()
        if (lower.length < 3) return false
        return FAST_ENDPOINT_KEYWORDS.any { lower.contains(it) }
    }

    /**
     * Runs strictly on-device in <80ms BEFORE any LLM call.
     * Action Intent executes FIRST on millisecond 0; spoken confirmation plays concurrently!
     */
    fun tryExecuteReflexNow(rawText: String): InstantReflexResult {
        val text = rawText.trim()
        if (text.isEmpty()) return InstantReflexResult.NotHandled
        val lower = text.lowercase()

        // 0) Emergency stop reflex
        if (LocalActionRouter.isEmergencyStopCommand(lower)) {
            return InstantReflexResult.EmergencyStop("জি বস, সব কাজ এখনই থামিয়ে দিয়েছি।")
        }

        // 1) Zero-wait direct phone calling (ACTION_CALL)
        when (val callRes = callExecutor.tryExecuteInstantCall(text)) {
            is InstantCallResult.Dialed -> return InstantReflexResult.Executed(callRes.spokenBangla)
            is InstantCallResult.NeedPermission -> return InstantReflexResult.Executed(callRes.spokenBangla)
            is InstantCallResult.AskWho -> return InstantReflexResult.Executed(callRes.spokenBangla)
            is InstantCallResult.ContactNotFound -> return InstantReflexResult.Executed(callRes.spokenBangla)
            InstantCallResult.NotCallCommand -> Unit
        }

        // 2) Instant Torch / Back / Home / Scroll reflex
        if (lower.contains("টর্চ") || lower.contains("ফ্ল্যাশলাইট") || lower.contains("torch") || lower.contains("flashlight")) {
            val turnOff = lower.contains("বন্ধ") || lower.contains("নিভাও") || lower.contains("অফ") || lower.contains("off")
            val turnOn = lower.contains("চালু") || lower.contains("জ্বালাও") || lower.contains("অন") || lower.contains("on")
            val target = when {
                turnOff -> false
                turnOn -> true
                else -> !torchEnabled
            }
            val msg = toggleTorchInstant(target)
            return InstantReflexResult.Executed(msg)
        }

        if (lower in setOf("ব্যাক", "ব্যাক যাও", "ব্যাক করো", "back", "পেছনে", "পেছনে যাও", "go back")) {
            val ok = OperatorAccessibilityService.instance?.pressGlobal("BACK") ?: false
            return InstantReflexResult.Executed(if (ok) "জি, পেছনে যাচ্ছি।" else "পেছনে যেতে Accessibility চালু করুন।")
        }

        if (lower in setOf("হোম", "হোমে", "হোমে যাও", "home", "হোম স্ক্রিন", "go home")) {
            val ok = OperatorAccessibilityService.instance?.pressGlobal("HOME") ?: false
            return InstantReflexResult.Executed(if (ok) "জি, হোম স্ক্রিনে যাচ্ছি।" else "হোমে যেতে Accessibility চালু করুন।")
        }

        // 3) Instant Universal App Opener (Priority package lists + RAM phonetic matcher)
        val hasOpenIntent = OPEN_VERBS.any { lower.contains(it) }
        val apps = if (indexedApps.isEmpty()) indexAllLaunchableApps() else indexedApps

        // 3a) Explicit high-priority app shortcut match (works even with suffixes like "হোয়াটসঅ্যাপে ঢোকো")
        val presetMatch = PRIORITY_APPS.firstOrNull { spec ->
            spec.aliases.any { alias -> lower.contains(alias.lowercase()) }
        }
        if (presetMatch != null && (hasOpenIntent || isExactOrShortAppPing(lower, presetMatch.aliases))) {
            val pkg = resolveBestPackageForSpec(presetMatch, apps)
            val launched = if (pkg != null) {
                launchPackageInstant(pkg)
            } else if (presetMatch.fallbackAction != null) {
                launchImplicitIntentInstant(presetMatch.fallbackAction)
            } else {
                false
            }
            if (launched) {
                val hasSubGoal = SUB_GOAL_HINTS.any { lower.contains(it) }
                return if (hasSubGoal) {
                    InstantReflexResult.LaunchedWithSubGoal(
                        spokenBangla = "জি, ${presetMatch.banglaName} খুলে দিচ্ছি। ভেতরে গিয়ে কাজটি দেখছি।",
                        remainingGoal = text
                    )
                } else {
                    InstantReflexResult.Executed("জি, ${presetMatch.banglaName} খুলে দিয়েছি।")
                }
            } else {
                return InstantReflexResult.Executed("দুঃখিত, ফোনে ${presetMatch.banglaName} অ্যাপটি পাওয়া যায়নি।")
            }
        }

        // 3b) Universal phonetic app matcher across ALL installed apps in RAM
        if (hasOpenIntent) {
            val appQuery = extractAppNameQuery(text)
            if (appQuery.length >= 2) {
                val bestApp = findBestInstalledAppPhonetic(appQuery, apps)
                if (bestApp != null && launchPackageInstant(bestApp.packageName)) {
                    val hasSubGoal = SUB_GOAL_HINTS.any { lower.contains(it) }
                    return if (hasSubGoal) {
                        InstantReflexResult.LaunchedWithSubGoal(
                            spokenBangla = "জি, ${bestApp.label} খুলে দিচ্ছি। কাজটি এগিয়ে নিচ্ছি।",
                            remainingGoal = text
                        )
                    } else {
                        InstantReflexResult.Executed("জি, ${bestApp.label} খুলে দিয়েছি।")
                    }
                }
            }
        }

        return InstantReflexResult.NotHandled
    }

    private fun isExactOrShortAppPing(lower: String, aliases: List<String>): Boolean {
        if (lower.length > 26) return false
        return aliases.any { lower.trim() == it.lowercase() }
    }

    private fun resolveBestPackageForSpec(spec: PriorityAppSpec, apps: List<IndexedApp>): String? {
        for (pkg in spec.priorityPackages) {
            if (apps.any { it.packageName == pkg }) return pkg
            // Double-check via PackageManager in case newly installed
            if (appContext.packageManager.getLaunchIntentForPackage(pkg) != null) return pkg
        }
        if (spec.packageContainsHints.isNotEmpty()) {
            val match = apps.firstOrNull { app ->
                spec.packageContainsHints.any { hint -> app.lowerPkg.contains(hint) || app.lowerLabel.contains(hint) }
            }
            if (match != null) return match.packageName
        }
        return null
    }

    private fun findBestInstalledAppPhonetic(query: String, apps: List<IndexedApp>): IndexedApp? {
        val variants = BanglaPhoneticMatcher.expandQueryVariants(query)
        var bestApp: IndexedApp? = null
        var bestScore = 0
        for (app in apps) {
            val labelScore = BanglaPhoneticMatcher.scoreNameMatch(variants, app.label)
            val pkgScore = BanglaPhoneticMatcher.scoreNameMatch(variants, app.packageName.substringAfterLast('.'))
            val score = maxOf(labelScore, (pkgScore * 0.9f).toInt())
            if (score > bestScore) {
                bestScore = score
                bestApp = app
            }
        }
        return if (bestScore >= 66) bestApp else null
    }

    private fun launchPackageInstant(pkg: String): Boolean {
        val intent = appContext.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return runCatching {
            appContext.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun launchImplicitIntentInstant(action: String): Boolean {
        val intent = when (action) {
            ACTION_CAMERA -> Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
            ACTION_GALLERY -> Intent(Intent.ACTION_VIEW).setType("image/*")
            else -> Intent(action)
        }.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return runCatching {
            appContext.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    private fun toggleTorchInstant(enable: Boolean): String {
        val cm = cameraManager ?: return "এই ডিভাইসে টর্চ পাওয়া যায়নি।"
        return runCatching {
            val camId = cm.cameraIdList.firstOrNull { id ->
                val ch = cm.getCameraCharacteristics(id)
                ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: cm.cameraIdList.firstOrNull() ?: return "টর্চ পাওয়া যায়নি।"
            cm.setTorchMode(camId, enable)
            torchEnabled = enable
            if (enable) "টর্চ চালু করেছি।" else "টর্চ বন্ধ করেছি।"
        }.getOrElse {
            "টর্চ চালু করতে পারিনি।"
        }
    }

    private fun extractAppNameQuery(rawText: String): String {
        var working = rawText.trim()
        val removeList = listOf(
            "একটু ", "দয়া করে ", "প্লিজ ", "এখন ", "জিনি ", "হেই জিনি ",
            "ঢোকো", "ঢুকো", "ঢুকে যাও", "ঢুকে", "খোলো", "খুলো", "খুলুন", "খুলে দাও",
            "চালু করো", "চালু কর", "চালাও", "ওপেন করো", "ওপেন কর", "ওপেন",
            "অন করো", "অন কর", "যাও", "open", "launch", "start"
        )
        for (r in removeList) {
            working = working.replace(r, " ", ignoreCase = true)
        }
        return working
            .replace(Regex("""[।,!?;:'"`—-]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .split(" ")
            .filter { it.isNotBlank() }
            .map { BanglaPhoneticMatcher.stripBanglaSuffixes(it) }
            .joinToString(" ")
            .trim()
    }

    private data class PriorityAppSpec(
        val banglaName: String,
        val aliases: List<String>,
        val priorityPackages: List<String>,
        val packageContainsHints: List<String> = emptyList(),
        val fallbackAction: String? = null
    )

    companion object {
        private const val ACTION_CAMERA = "INTERNAL_CAMERA"
        private const val ACTION_GALLERY = "INTERNAL_GALLERY"

        private val FAST_ENDPOINT_KEYWORDS = listOf(
            "ঢোকো", "ঢুকো", "খোলো", "খুলো", "চালাও", "ওপেন", "চালু করো", "অন করো",
            "কল করো", "কল দাও", "ফোন করো", "ফোন দাও", "ডায়াল", "ডায়াল",
            "টর্চ", "ফ্ল্যাশ", "ব্যাক", "হোমে", "হোম",
            "open ", "call ", "dial ", "launch ", "torch"
        )

        private val OPEN_VERBS = listOf(
            "ঢোকো", "ঢুকো", "ঢুকে যাও", "ঢুকে", "খোলো", "খুলো", "খুলুন", "খুলে দাও",
            "চালাও", "চালু করো", "চালু কর", "ওপেন", "অন করো", "অন কর", "যাও",
            "open", "launch", "start"
        )

        private val SUB_GOAL_HINTS = listOf(
            "মেসেজ", "পাঠাও", "লিখো", "লিখে", "সার্চ", "খুঁজো", "চেক", "রিপ্লাই", "অর্ডার",
            "পড়ো", "পড়ো", "দেখো", "দেখান", "send", "search", "reply", "read", "find", "check"
        )

        private val PRIORITY_APPS = listOf(
            PriorityAppSpec(
                banglaName = "হোয়াটসঅ্যাপ",
                aliases = listOf("হোয়াটসঅ্যাপ", "হোয়াটসঅ্যাপ", "হোয়াটস্যাপ", "হোয়াটসআপ", "whatsapp", "whats app"),
                priorityPackages = listOf("com.whatsapp", "com.whatsapp.w4b"),
                packageContainsHints = listOf("whatsapp")
            ),
            PriorityAppSpec(
                banglaName = "টেলিগ্রাম",
                aliases = listOf("টেলিগ্রাম", "টেলিগ্রামে", "telegram"),
                priorityPackages = listOf("org.telegram.messenger", "org.telegram.messenger.web", "org.thunderdog.challegram"),
                packageContainsHints = listOf("telegram")
            ),
            PriorityAppSpec(
                banglaName = "ইউটিউব",
                aliases = listOf("ইউটিউব", "ইউটিউবে", "youtube", "yt"),
                priorityPackages = listOf("com.google.android.youtube", "app.revanced.android.youtube"),
                packageContainsHints = listOf("youtube")
            ),
            PriorityAppSpec(
                banglaName = "মেসেঞ্জার",
                aliases = listOf("মেসেঞ্জার", "ম্যাসেঞ্জার", "মেসেঞ্জারে", "messenger"),
                priorityPackages = listOf("com.facebook.orca", "com.facebook.mlite"),
                packageContainsHints = listOf("orca", "messenger")
            ),
            PriorityAppSpec(
                banglaName = "ফেসবুক",
                aliases = listOf("ফেসবুক", "ফেসবুকে", "facebook", "fb"),
                priorityPackages = listOf("com.facebook.katana", "com.facebook.lite"),
                packageContainsHints = listOf("facebook.katana", "facebook.lite")
            ),
            PriorityAppSpec(
                banglaName = "ক্রোম",
                aliases = listOf("ক্রোম", "ক্রোমে", "chrome"),
                priorityPackages = listOf("com.android.chrome"),
                packageContainsHints = listOf("chrome")
            ),
            PriorityAppSpec(
                banglaName = "ক্যামেরা",
                aliases = listOf("ক্যামেরা", "ক্যামেরায়", "camera"),
                priorityPackages = listOf("com.android.camera", "com.vivo.camera", "com.google.android.GoogleCamera"),
                packageContainsHints = listOf("camera"),
                fallbackAction = ACTION_CAMERA
            ),
            PriorityAppSpec(
                banglaName = "গ্যালারি",
                aliases = listOf("গ্যালারি", "গ্যালারিতে", "ফটো", "gallery", "photos"),
                priorityPackages = listOf("com.vivo.gallery", "com.google.android.apps.photos", "com.android.gallery3d"),
                packageContainsHints = listOf("gallery", "photos"),
                fallbackAction = ACTION_GALLERY
            ),
            PriorityAppSpec(
                banglaName = "টিকটক",
                aliases = listOf("টিকটক", "টিকটকে", "tiktok", "tik tok"),
                priorityPackages = listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill"),
                packageContainsHints = listOf("tiktok", "musically")
            ),
            PriorityAppSpec(
                banglaName = "ইমো",
                aliases = listOf("ইমো", "ইমোতে", "imo"),
                priorityPackages = listOf("com.imo.android.imoim", "com.imo.android.imoimbeta"),
                packageContainsHints = listOf("imoim")
            ),
            PriorityAppSpec(
                banglaName = "প্লে স্টোর",
                aliases = listOf("প্লে স্টোর", "প্লেস্টোর", "play store", "playstore"),
                priorityPackages = listOf("com.android.vending"),
                packageContainsHints = listOf("vending")
            ),
            PriorityAppSpec(
                banglaName = "সেটিংস",
                aliases = listOf("সেটিংস", "সেটিংসে", "settings"),
                priorityPackages = listOf("com.android.settings"),
                fallbackAction = android.provider.Settings.ACTION_SETTINGS
            ),
            PriorityAppSpec(
                banglaName = "ইনস্টাগ্রাম",
                aliases = listOf("ইনস্টাগ্রাম", "ইন্সটাগ্রাম", "instagram", "insta"),
                priorityPackages = listOf("com.instagram.android"),
                packageContainsHints = listOf("instagram")
            ),
            PriorityAppSpec(
                banglaName = "গুগল ম্যাপস",
                aliases = listOf("ম্যাপস", "ম্যাপ", "maps"),
                priorityPackages = listOf("com.google.android.apps.maps"),
                packageContainsHints = listOf("maps")
            ),
            PriorityAppSpec(
                banglaName = "বিকাশ",
                aliases = listOf("বিকাশ", "বিকাশে", "bkash"),
                priorityPackages = listOf("com.bKash.customerapp"),
                packageContainsHints = listOf("bkash")
            ),
            PriorityAppSpec(
                banglaName = "নগদ",
                aliases = listOf("নগদ", "নগদে", "nagad"),
                priorityPackages = listOf("com.konasl.nagad"),
                packageContainsHints = listOf("nagad")
            )
        )
    }
}

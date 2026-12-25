package com.iqoo.aioperator.agent

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.iqoo.aioperator.service.OperatorAccessibilityService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed interface LocalRouteResult {
    data object NotHandled : LocalRouteResult
    data class EmergencyStop(val spokenBangla: String) : LocalRouteResult
    data class Handled(val spokenBangla: String) : LocalRouteResult
    data class LaunchedAndContinue(
        val spokenBangla: String,
        val remainingGoal: String,
        val settleDelayMs: Long = 1800L
    ) : LocalRouteResult
}

object LocalActionRouter {

    private val APP_PATTERNS = listOf(
        AppTarget(
            aliases = listOf("হোয়াটসঅ্যাপ", "হোয়াটসঅ্যাপ", "হোয়াটস্যাপ", "হোয়াটসআপ", "whatsapp", "whats app"),
            packages = listOf("com.whatsapp", "com.whatsapp.w4b"),
            banglaName = "হোয়াটসঅ্যাপ"
        ),
        AppTarget(
            aliases = listOf("মেসেঞ্জার", "ম্যাসেঞ্জার", "messenger"),
            packages = listOf("com.facebook.orca"),
            banglaName = "মেসেঞ্জার"
        ),
        AppTarget(
            aliases = listOf("ফেসবুক", "facebook", "fb"),
            packages = listOf("com.facebook.katana", "com.facebook.lite"),
            banglaName = "ফেসবুক"
        ),
        AppTarget(
            aliases = listOf("টেলিগ্রাম", "telegram"),
            packages = listOf("org.telegram.messenger"),
            banglaName = "টেলিগ্রাম"
        ),
        AppTarget(
            aliases = listOf("ইনস্টাগ্রাম", "ইন্সটাগ্রাম", "instagram"),
            packages = listOf("com.instagram.android"),
            banglaName = "ইনস্টাগ্রাম"
        ),
        AppTarget(
            aliases = listOf("ক্রোম", "chrome"),
            packages = listOf("com.android.chrome"),
            banglaName = "ক্রোম"
        ),
        AppTarget(
            aliases = listOf("ইউটিউব", "youtube"),
            packages = listOf("com.google.android.youtube"),
            banglaName = "ইউটিউব"
        ),
        AppTarget(
            aliases = listOf("ম্যাপস", "ম্যাপ", "maps"),
            packages = listOf("com.google.android.apps.maps"),
            banglaName = "গুগল ম্যাপস"
        ),
        AppTarget(
            aliases = listOf("সেটিংস", "settings"),
            packages = listOf("com.android.settings"),
            banglaName = "সেটিংস"
        )
    )

    private val SUB_GOAL_HINTS = listOf(
        "ঢুকে", "দেখো", "দেখান", "চেক", "পাঠাও", "লিখো", "লিখে", "খুঁজো", "কল", "রিপ্লাই", "অর্ডার",
        "কপি", "মেসেজ", "message", "check", "send", "search", "read", "find", "reply", "call"
    )

    private val OPEN_APP_VERBS = listOf(
        "খোলো", "খুলো", "খুলুন", "ওপেন", "ঢুকো", "ঢোকো", "চালু করো", "open", "launch"
    )

    private val STOP_PHRASES = listOf(
        "থামো", "থামুন", "কাজ বন্ধ করো", "বন্ধ করো", "স্টপ", "stop", "cancel task"
    )

    private data class AppTarget(
        val aliases: List<String>,
        val packages: List<String>,
        val banglaName: String
    )

    fun isEmergencyStopCommand(rawCommand: String): Boolean {
        val lower = rawCommand.trim().lowercase()
        return STOP_PHRASES.any { lower == it || lower.contains(it) }
    }

    suspend fun tryHandleLocally(
        context: Context,
        rawCommand: String
    ): LocalRouteResult {
        val text = rawCommand.trim()
        if (text.isEmpty()) return LocalRouteResult.NotHandled
        val lower = text.lowercase()
        val a11y = OperatorAccessibilityService.instance

        // 0) Instant emergency stop
        if (isEmergencyStopCommand(lower)) {
            return LocalRouteResult.EmergencyStop("জি বস, সব কাজ এখনই থামিয়ে দিয়েছি।")
        }

        // 1) Instant status check (<150ms, 0 API quota) — short pings only so real questions go to AI
        if (lower.length <= 28 && (
                lower.contains("শুনতে পাচ্ছ") || lower.contains("শুনছো") || lower == "আছো" ||
                    lower == "হ্যালো" || lower == "hello" || lower == "are you listening"
                )
        ) {
            return LocalRouteResult.Handled("জি বস, আমি স্পষ্ট শুনছি। বলুন, কী জানতে বা করতে চান?")
        }

        // 2) Instant time query
        if (lower.contains("কয়টা বাজে") || lower.contains("কয়টা বাজে") ||
            lower.contains("সময় কত") || lower.contains("সময় কত") || lower == "time"
        ) {
            val fmt = SimpleDateFormat("h:mm a", Locale.US)
            val nowTime = fmt.format(Date())
            return LocalRouteResult.Handled("জি বস, এখন বাজে $nowTime।")
        }

        // 3) Instant battery status
        if (lower.contains("ব্যাটারি") || lower.contains("চার্জ কত") || lower.contains("battery")) {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            if (level >= 0 && scale > 0) {
                val pct = (level * 100) / scale
                val chgText = if (isCharging) "এবং চার্জে লাগানো আছে" else ""
                return LocalRouteResult.Handled("ফোনে এখন $pct শতাংশ চার্জ আছে $chgText।".trim())
            }
        }

        // 4) Global navigation commands
        if (lower in setOf("ব্যাক", "ব্যাক যাও", "back", "পেছনে", "পেছনে যাও", "go back")) {
            val ok = a11y?.pressGlobal("BACK") ?: false
            return if (ok) LocalRouteResult.Handled("জি, পেছনে যাচ্ছি।")
            else LocalRouteResult.Handled("পেছনে যাওয়ার জন্য Accessibility চালু করুন।")
        }

        if (lower in setOf("হোম", "হোমে যাও", "home", "হোম স্ক্রিন", "go home")) {
            val ok = a11y?.pressGlobal("HOME") ?: false
            return if (ok) LocalRouteResult.Handled("জি, হোম স্ক্রিনে যাচ্ছি।")
            else LocalRouteResult.Handled("হোম স্ক্রিনে যাওয়ার জন্য Accessibility চালু করুন।")
        }

        if (lower.contains("নিচে স্ক্রল") || lower.contains("scroll down")) {
            val ok = a11y?.swipeScreen("UP") ?: false
            return if (ok) LocalRouteResult.Handled("জি, নিচে স্ক্রল করছি।")
            else LocalRouteResult.Handled("স্ক্রল করার জন্য Accessibility চালু করুন।")
        }

        if (lower.contains("উপরে স্ক্রল") || lower.contains("scroll up")) {
            val ok = a11y?.swipeScreen("DOWN") ?: false
            return if (ok) LocalRouteResult.Handled("জি, উপরে স্ক্রল করছি।")
            else LocalRouteResult.Handled("স্ক্রল করার জন্য Accessibility চালু করুন।")
        }

        // 5) Direct app launch (known aliases first, optional follow-up SoM sub-goal)
        val matchedApp = APP_PATTERNS.firstOrNull { app ->
            app.aliases.any { lower.contains(it.lowercase()) }
        }
        if (matchedApp != null) {
            val launched = launchFirstAvailablePackage(context, matchedApp.packages)
            if (!launched) {
                return LocalRouteResult.Handled("দুঃখিত, ফোনে ${matchedApp.banglaName} অ্যাপটি খুঁজে পাওয়া যায়নি।")
            }

            val hasSubGoal = SUB_GOAL_HINTS.any { lower.contains(it) }
            return if (hasSubGoal) {
                LocalRouteResult.LaunchedAndContinue(
                    spokenBangla = "জি, ${matchedApp.banglaName} খুলছি। ভেতরে গিয়ে কাজটি দেখছি।",
                    remainingGoal = text,
                    settleDelayMs = 1800L
                )
            } else {
                LocalRouteResult.Handled("জি, ${matchedApp.banglaName} খুলছি।")
            }
        }

        // 6) Fuzzy installed app match when user says "<app name> খোলো/ওপেন/ঢুকো"
        val matchedVerb = OPEN_APP_VERBS.firstOrNull { lower.contains(it) }
        if (matchedVerb != null) {
            val candidateQuery = lower.replace(matchedVerb, "")
                .replace(Regex("""[।,!?;:'"`]"""), " ")
                .trim()
            if (candidateQuery.length >= 2) {
                val fuzzyPkg = findInstalledPackageFuzzy(context, candidateQuery)
                if (fuzzyPkg != null) {
                    val (pkg, label) = fuzzyPkg
                    val ok = launchFirstAvailablePackage(context, listOf(pkg))
                    if (ok) {
                        val hasSubGoal = SUB_GOAL_HINTS.any { lower.contains(it) }
                        return if (hasSubGoal) {
                            LocalRouteResult.LaunchedAndContinue(
                                spokenBangla = "জি, $label খুলছি। কাজটি এগিয়ে নিচ্ছি।",
                                remainingGoal = text,
                                settleDelayMs = 1800L
                            )
                        } else {
                            LocalRouteResult.Handled("জি, $label খুলছি।")
                        }
                    }
                }
            }
        }

        return LocalRouteResult.NotHandled
    }

    fun launchFirstAvailablePackage(context: Context, packages: List<String>): Boolean {
        val pm = context.packageManager
        for (pkg in packages) {
            val intent = pm.getLaunchIntentForPackage(pkg) ?: continue
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            val ok = runCatching {
                context.startActivity(intent)
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        return false
    }

    fun findInstalledPackageFuzzy(context: Context, rawQuery: String): Pair<String, String>? {
        val query = rawQuery.lowercase().replace(Regex("""\s+"""), " ").trim()
        if (query.length < 2) return null
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = runCatching { pm.queryIntentActivities(mainIntent, 0) }.getOrDefault(emptyList())
        if (activities.isEmpty()) return null

        val queryTokens = query.split(" ").filter { it.length >= 2 }
        var best: Pair<Int, Pair<String, String>>? = null

        for (ri in activities) {
            val pkg = ri.activityInfo?.packageName ?: continue
            val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg)
            val lowerLabel = label.lowercase()
            val lowerPkg = pkg.lowercase()

            val score = when {
                lowerLabel == query -> 100
                lowerLabel.startsWith(query) -> 80
                lowerLabel.contains(query) -> 60
                queryTokens.isNotEmpty() && queryTokens.all { lowerLabel.contains(it) } -> 50
                queryTokens.any { it.length >= 3 && (lowerLabel.contains(it) || lowerPkg.contains(it)) } -> 35
                else -> 0
            }
            if (score > 0 && (best == null || score > best.first)) {
                best = score to (pkg to label)
            }
        }
        return best?.second
    }
}


package com.iqoo.aioperator.agent

import android.content.Context
import android.content.Intent
import com.iqoo.aioperator.service.OperatorAccessibilityService

sealed interface LocalRouteResult {
    data object NotHandled : LocalRouteResult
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
            aliases = listOf("হোয়াটসঅ্যাপ", "হোয়াটসঅ্যাপ", "হোয়াটস্যাপ", "whatsapp", "whats app"),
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
        "ঢুকে", "দেখো", "দেখান", "চেক", "পাঠাও", "লিখো", "খুঁজো", "কল", "রিপ্লাই", "অর্ডার",
        "কপি", "মেসেজ", "message", "check", "send", "search", "read", "find", "reply", "call"
    )

    private data class AppTarget(
        val aliases: List<String>,
        val packages: List<String>,
        val banglaName: String
    )

    suspend fun tryHandleLocally(
        context: Context,
        rawCommand: String
    ): LocalRouteResult {
        val text = rawCommand.trim()
        if (text.isEmpty()) return LocalRouteResult.NotHandled
        val lower = text.lowercase()
        val a11y = OperatorAccessibilityService.instance

        // Global navigation commands
        if (lower in setOf("ব্যাক", "back", "পেছনে", "পেছনে যাও", "go back")) {
            val ok = a11y?.pressGlobal("BACK") ?: false
            return if (ok) LocalRouteResult.Handled("জি, পেছনে যাচ্ছি।")
            else LocalRouteResult.Handled("পেছনে যাওয়ার জন্য Accessibility চালু করুন।")
        }

        if (lower in setOf("হোম", "home", "হোম স্ক্রিন", "go home")) {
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

        // Direct app launch (with optional follow-up SoM vision sub-goal)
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
                    spokenBangla = "জি, ${matchedApp.banglaName} খুলছি। একটু অপেক্ষা করুন, ভেতরে গিয়ে কাজটি দেখছি।",
                    remainingGoal = text,
                    settleDelayMs = 1800L
                )
            } else {
                LocalRouteResult.Handled("জি, ${matchedApp.banglaName} খুলছি।")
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
}

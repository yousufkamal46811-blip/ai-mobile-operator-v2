package com.iqoo.aioperator.agent

import com.iqoo.aioperator.data.SomAnnotatedFrame

object UiGuardrailScanner {
    private const val DEFAULT_SELF_PACKAGE = "com.iqoo.aioperator"

    private val SENSITIVE_PACKAGES = setOf(
        "com.bKash.customerapp",
        "com.konasl.nagad",
        "com.dbbl.nexuspay",
        "com.rocket.customer",
        "com.citybank.citytouch",
        "com.sslwireless.upay"
    )

    // Strict whole-word boundary regex so normal words (e.g. "forgot", "laptop", "footprint") never false-trigger.
    private val SENSITIVE_WORD_REGEX = Regex(
        pattern = """\b(otp|captcha|2fa|verification code|confirm payment|bkash pin|nagad pin)\b""",
        option = RegexOption.IGNORE_CASE
    )

    fun isSelfPackage(activePackage: String, selfPackage: String = DEFAULT_SELF_PACKAGE): Boolean {
        val pkg = activePackage.trim()
        return pkg.isEmpty() || pkg == selfPackage || pkg == DEFAULT_SELF_PACKAGE || pkg == "com.example"
    }

    fun detectCheckpointReason(
        frame: SomAnnotatedFrame,
        selfPackage: String = DEFAULT_SELF_PACKAGE
    ): String? {
        // Never trigger Human-Checkpoint on our own app UI.
        if (isSelfPackage(frame.activePackage, selfPackage)) {
            return null
        }

        if (frame.activePackage in SENSITIVE_PACKAGES) {
            val label = frame.activePackage.substringAfterLast('.')
            return "পেমেন্ট অ্যাপ ($label) খোলা হয়েছে। নিরাপত্তার জন্য অনুগ্রহ করে নিজেই পিন বা পেমেন্ট সম্পন্ন করুন।"
        }

        if (frame.elements.any { it.password }) {
            return "পাসওয়ার্ড বা পিন লেখার ঘর পাওয়া গেছে। নিরাপত্তার জন্য অনুগ্রহ করে নিজে লিখে এগিয়ে যান।"
        }

        val combined = buildString {
            frame.elements.forEach {
                if (it.text.isNotBlank()) append(it.text).append(' ')
                if (it.contentDescription.isNotBlank()) append(it.contentDescription).append(' ')
            }
        }

        val match = SENSITIVE_WORD_REGEX.find(combined)
        if (match != null) {
            val token = match.value
            return "নিরাপত্তা যাচাইয়ের স্ক্রিন ('$token') পাওয়া গেছে। অনুগ্রহ করে নিজে যাচাই সম্পন্ন করে Continue চাপুন।"
        }
        return null
    }
}

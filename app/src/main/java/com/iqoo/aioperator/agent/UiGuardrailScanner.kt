package com.iqoo.aioperator.agent

import com.iqoo.aioperator.data.SomAnnotatedFrame

object UiGuardrailScanner {
    private val SENSITIVE_PACKAGES = setOf(
        "com.bKash.customerapp",
        "com.konasl.nagad",
        "com.dbbl.nexuspay",
        "com.rocket.customer",
        "com.citybank.citytouch",
        "com.sslwireless.upay"
    )

    private val SENSITIVE_KEYWORDS = listOf(
        "captcha",
        "verify you are human",
        "i'm not a robot",
        "otp",
        "one-time password",
        "verification code",
        "2-step verification",
        "two-factor",
        "enter pin",
        "bkash pin",
        "nagad pin",
        "confirm payment",
        "pay now",
        "send money",
        "cash out",
        "delete account",
        "permanently delete",
        "bkash",
        "nagad"
    )

    fun detectCheckpointReason(frame: SomAnnotatedFrame): String? {
        if (frame.activePackage in SENSITIVE_PACKAGES) {
            return "পেমেন্ট অ্যাপ (${frame.activePackage.substringAfterLast('.')}) শনাক্ত হয়েছে। নিরাপত্তার জন্য নিজে PIN বা পেমেন্ট সম্পন্ন করুন।"
        }

        if (frame.elements.any { it.password }) {
            return "পাসওয়ার্ড/PIN ইনপুট ফিল্ড শনাক্ত হয়েছে। নিরাপত্তার জন্য নিজে লিখে Continue চাপুন।"
        }

        val combined = buildString {
            frame.elements.forEach {
                if (it.text.isNotBlank()) append(it.text.lowercase()).append(' ')
                if (it.contentDescription.isNotBlank()) append(it.contentDescription.lowercase()).append(' ')
            }
        }

        val hit = SENSITIVE_KEYWORDS.firstOrNull { combined.contains(it) }
        if (hit != null) {
            return "সুরক্ষিত স্ক্রিন ট্রিগার ('$hit') শনাক্ত হয়েছে। Human Check সম্পন্ন করে Continue চাপুন।"
        }
        return null
    }
}

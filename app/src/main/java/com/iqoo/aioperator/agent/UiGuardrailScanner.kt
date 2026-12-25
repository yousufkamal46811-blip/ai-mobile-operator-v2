package com.iqoo.aioperator.agent

import com.iqoo.aioperator.data.SomAnnotatedFrame

object UiGuardrailScanner {
    private const val DEFAULT_SELF_PACKAGE = "com.iqoo.aioperator"

    private val IGNORED_SYSTEM_PACKAGES = setOf(
        "com.android.systemui",
        "com.vivo.systemui",
        "com.google.android.inputmethod.latin",
        "com.vivo.smartmultiwindow",
        "com.vivo.upslide"
    )

    private val EDIT_PIN_OTP_REGEX = Regex(
        pattern = """\b(enter pin|enter otp|pin code|otp code|verification code|2-step pin|confirm payment|bkash pin|nagad pin)\b""",
        option = RegexOption.IGNORE_CASE
    )

    fun isSelfOrSystemPackage(
        activePackage: String,
        selfPackage: String = DEFAULT_SELF_PACKAGE
    ): Boolean {
        val pkg = activePackage.trim()
        return pkg.isEmpty() ||
            pkg == selfPackage ||
            pkg == DEFAULT_SELF_PACKAGE ||
            pkg == "com.example" ||
            pkg in IGNORED_SYSTEM_PACKAGES
    }

    /**
     * Triggers ONLY on third-party apps when an editable password field is active
     * OR an active EditText specifically asks for a PIN/OTP/verification code.
     * Never triggers on non-editable text labels, app launch, our own app, or notification shade.
     */
    fun detectCheckpointReason(
        frame: SomAnnotatedFrame,
        selfPackage: String = DEFAULT_SELF_PACKAGE,
        checkpointEnabled: Boolean = false
    ): String? {
        if (!checkpointEnabled) return null
        if (isSelfOrSystemPackage(frame.activePackage, selfPackage)) return null

        // 1) Editable password/PIN input field on an external app
        val hasEditablePassword = frame.elements.any { it.password && it.editable }
        if (hasEditablePassword) {
            return "পাসওয়ার্ড বা পিন লেখার ঘর পাওয়া গেছে। নিরাপত্তার জন্য অনুগ্রহ করে নিজে লিখে Continue চাপুন।"
        }

        // 2) Active EditText explicitly asking to type an OTP/PIN/verification code
        val sensitiveEditField = frame.elements.firstOrNull { el ->
            el.editable && (
                EDIT_PIN_OTP_REGEX.containsMatchIn(el.text) ||
                    EDIT_PIN_OTP_REGEX.containsMatchIn(el.contentDescription) ||
                    el.viewId.lowercase().let { id ->
                        id.contains("pin_input") || id.contains("otp_input") || id.contains("password")
                    }
                )
        }
        if (sensitiveEditField != null) {
            return "নিরাপত্তা কোড বা পিন লেখার ঘর পাওয়া গেছে। অনুগ্রহ করে নিজে পূরণ করে Continue চাপুন।"
        }

        return null
    }
}

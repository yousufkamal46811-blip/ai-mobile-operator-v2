package com.iqoo.aioperator.reflex

import kotlin.math.max
import kotlin.math.min

/**
 * Ultra-fast (<1ms) on-device Bangla-to-English phonetic transliterator,
 * spoken digit converter, and contact/app alias matcher.
 */
object BanglaPhoneticMatcher {

    private val BANGLA_DIGITS = mapOf(
        '০' to '0', '১' to '1', '২' to '2', '৩' to '3', '৪' to '4',
        '৫' to '5', '৬' to '6', '৭' to '7', '৮' to '8', '৯' to '9'
    )

    private val SPOKEN_DIGIT_WORDS = mapOf(
        "শূন্য" to "0", "শূণ্য" to "0", "জিরো" to "0", "zero" to "0",
        "এক" to "1", "ওয়ান" to "1", "ওয়ান" to "1", "one" to "1",
        "দুই" to "2", "টু" to "2", "two" to "2",
        "তিন" to "3", "থ্রি" to "3", "three" to "3",
        "চার" to "4", "ফোর" to "4", "four" to "4",
        "পাঁচ" to "5", "পাচ" to "5", "ফাইভ" to "5", "five" to "5",
        "ছয়" to "6", "ছয়" to "6", "সিক্স" to "6", "six" to "6",
        "সাত" to "7", "সেভেন" to "7", "seven" to "7",
        "আট" to "8", "এইট" to "8", "eight" to "8",
        "নয়" to "9", "নয়" to "9", "নাইন" to "9", "nine" to "9"
    )

    private val CHAR_MAP = mapOf(
        'অ' to "o", 'আ' to "a", 'ই' to "i", 'ঈ' to "i", 'উ' to "u", 'ঊ' to "u",
        'ঋ' to "ri", 'এ' to "e", 'ঐ' to "oi", 'ও' to "o", 'ঔ' to "ou",
        'া' to "a", 'ি' to "i", 'ী' to "i", 'ু' to "u", 'ূ' to "u",
        'ৃ' to "ri", 'ে' to "e", 'ৈ' to "oi", 'ো' to "o", 'ৌ' to "ou",
        'ক' to "k", 'খ' to "kh", 'গ' to "g", 'ঘ' to "gh", 'ঙ' to "ng",
        'চ' to "ch", 'ছ' to "ch", 'জ' to "j", 'ঝ' to "jh", 'ঞ' to "n",
        'ট' to "t", 'ঠ' to "th", 'ড' to "d", 'ঢ' to "dh", 'ণ' to "n",
        'ত' to "t", 'থ' to "th", 'দ' to "d", 'ধ' to "dh", 'ন' to "n",
        'প' to "p", 'ফ' to "f", 'ব' to "b", 'ভ' to "bh", 'ম' to "m",
        'য' to "j", 'য়' to "y", 'র' to "r", 'ল' to "l",
        'শ' to "sh", 'ষ' to "sh", 'স' to "s", 'হ' to "h", 'ড়' to "r",
        'ঢ়' to "rh", 'ৎ' to "t", 'ং' to "ng", 'ঃ' to "h", 'ঁ' to "n",
        '্' to ""
    )

    val FAMILY_AND_RELATION_ALIASES = mapOf(
        "baba" to listOf("baba", "father", "abbu", "abba", "dad", "daddy", "papa", "বাবা", "আব্বু", "আব্বা"),
        "abbu" to listOf("abbu", "baba", "father", "abba", "dad", "papa", "আব্বু", "বাবা"),
        "father" to listOf("father", "baba", "abbu", "dad", "বাবা"),
        "ammu" to listOf("ammu", "amma", "ma", "maa", "mom", "mother", "mummy", "আম্মু", "আম্মা", "মা"),
        "amma" to listOf("amma", "ammu", "ma", "mom", "mother", "আম্মা", "আম্মু", "মা"),
        "ma" to listOf("ma", "maa", "ammu", "amma", "mom", "mother", "মা", "আম্মু"),
        "bhai" to listOf("bhai", "vai", "vaia", "bhaia", "brother", "bro", "ভাই", "ভাইয়া"),
        "vai" to listOf("vai", "bhai", "vaia", "bhaia", "brother", "bro", "ভাই", "ভাইয়া"),
        "apu" to listOf("apu", "apa", "didi", "sister", "sis", "আপু", "আপা"),
        "dada" to listOf("dada", "dadu", "grandpa", "দাদা", "দাদু"),
        "dadi" to listOf("dadi", "grandma", "দাদি", "দাদী"),
        "nana" to listOf("nana", "nanu", "নানা", "নানু"),
        "nani" to listOf("nani", "নানি", "নানী"),
        "mama" to listOf("mama", "uncle", "মামা"),
        "chacha" to listOf("chacha", "kaka", "uncle", "চাচা", "কাকা"),
        "khala" to listOf("khala", "aunt", "খালা"),
        "fupu" to listOf("fupu", "aunt", "ফুপু", "ফুফু"),
        "bou" to listOf("bou", "wife", "jaan", "jan", "বউ", "স্ত্রী"),
        "boss" to listOf("boss", "sir", "বস", "স্যার")
    )

    private val BANGLA_CASE_SUFFIXES = listOf("দেরকে", "দের", "গুলোকে", "টাকে", "টিকে", "কে", "রে", "য়ের", "এর", "য়ে", "তে", "য়", "ে")

    fun convertBanglaDigits(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            sb.append(BANGLA_DIGITS[ch] ?: ch)
        }
        return sb.toString()
    }

    /**
     * Converts Bangla/English digits and spoken number words into a clean phone number string,
     * returning null if fewer than 7 digits are found (or 3 for emergency numbers like 999).
     */
    fun extractSpokenPhoneNumber(raw: String): String? {
        val digitNormalized = convertBanglaDigits(raw)
        // First check explicit contiguous/spaced numeric sequences
        val directMatch = Regex("""(?:\+?88[\s-]?)?(01[3-9][\s-]?\d{4}[\s-]?\d{4}|01[3-9]\d{8}|\+?\d[\d\s-]{6,16}\d)""")
            .find(digitNormalized)
        if (directMatch != null) {
            val cleaned = directMatch.value.replace(Regex("""[^\d+]"""), "")
            val digitsOnly = cleaned.replace("+", "")
            if (digitsOnly.length in 7..15) {
                return if (cleaned.startsWith("+")) cleaned else digitsOnly
            }
        }

        // Emergency short numbers (999, 109, 16263)
        val shortEmergency = Regex("""\b(999|109|112|100|101|102|16263)\b""").find(digitNormalized)
        if (shortEmergency != null) return shortEmergency.value

        // Spoken digit word sequence ("শূন্য এক সাত ...")
        val tokens = raw.lowercase().split(Regex("""[\s,।-]+""")).filter { it.isNotBlank() }
        val collected = StringBuilder()
        for (t in tokens) {
            val d = SPOKEN_DIGIT_WORDS[t]
            if (d != null) {
                collected.append(d)
            } else if (t.all { it in '0'..'9' || it in BANGLA_DIGITS.keys }) {
                collected.append(convertBanglaDigits(t))
            }
        }
        return if (collected.length in 7..15) collected.toString() else null
    }

    /**
     * Strips Bangla postpositional case suffixes like "-কে" ("রহিমকে" -> "রহিম", "হোয়াটসঅ্যাপে" -> "হোয়াটসঅ্যাপ").
     */
    fun stripBanglaSuffixes(word: String): String {
        var w = word.trim(' ', ',', '।', '!', '?', ':', ';', '"', '\'', '-', '.')
        if (w.length <= 2) return w
        for (s in BANGLA_CASE_SUFFIXES) {
            if (w.endsWith(s) && w.length - s.length >= 2) {
                w = w.removeSuffix(s)
                break
            }
        }
        return w
    }

    /**
     * Transliterates Bangla text to lowercase phonetic Latin tokens for matching English-saved
     * contacts and Android app labels in <1ms.
     */
    fun toPhoneticLatin(input: String): String {
        val normalized = convertBanglaDigits(input.lowercase())
            .replace("\u09AF\u09BC", "য়") // decomposed য + nukta -> য়
            .replace("\u09A1\u09BC", "ড়") // decomposed ড + nukta -> ড়
            .replace("\u09A2\u09BC", "ঢ়") // decomposed ঢ + nukta -> ঢ়
            .replace('য়', 'য')
            .replace('ড়', 'র')
            .replace('ঢ়', 'র')
            .replace('ঁ', ' ')
        val sb = StringBuilder(normalized.length * 2)
        for (ch in normalized) {
            val mapped = CHAR_MAP[ch]
            when {
                mapped != null -> sb.append(mapped)
                ch in 'a'..'z' || ch in '0'..'9' || ch == ' ' -> sb.append(ch)
                else -> sb.append(' ')
            }
        }
        return sb.toString().replace(Regex("""\s+"""), " ").trim()
    }

    /**
     * Collapses common phonetic spelling variations (e.g., "rahim" == "rohim", "whatsapp" == "hoatsap",
     * "bhai" == "vai", "ph" == "f", "kh" == "k") for resilient Bangla->English matching.
     */
    fun phoneticSkeleton(latin: String): String {
        return latin.lowercase()
            .replace("ph", "f")
            .replace("bh", "v")
            .replace("w", "v")
            .replace("y", "i")
            .replace("ee", "i")
            .replace("oo", "u")
            .replace("ck", "k")
            .replace("q", "k")
            .replace("z", "j")
            .replace("sh", "s")
            .replace("kh", "k")
            .replace("gh", "g")
            .replace("th", "t")
            .replace("dh", "d")
            .replace("ch", "c")
            .replace(Regex("""[aeiou]+"""), "a")
            .replace(Regex("""(.)\1+"""), "$1")
            .replace(Regex("""[^a-z0-9 ]"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    fun expandQueryVariants(rawQuery: String): List<String> {
        val cleaned = rawQuery.trim(' ', ',', '।', '!', '?', ':', ';', '"', '\'', '-')
        if (cleaned.isBlank()) return emptyList()

        val tokens = cleaned.split(Regex("""\s+"""))
            .filter { it.isNotBlank() }
            .map { stripBanglaSuffixes(it) }
        val strippedPhrase = tokens.joinToString(" ").trim()
        val variants = linkedSetOf<String>()
        variants.add(cleaned.lowercase())
        if (strippedPhrase.isNotBlank()) variants.add(strippedPhrase.lowercase())

        val phonetic = toPhoneticLatin(strippedPhrase)
        if (phonetic.isNotBlank()) variants.add(phonetic)

        val rawPhonetic = toPhoneticLatin(cleaned)
        if (rawPhonetic.isNotBlank()) variants.add(rawPhonetic)

        // Expand family/relation aliases (e.g. "বাবা" -> "baba", "father", "abbu", "dad")
        for (t in tokens) {
            val tl = t.lowercase()
            val tp = toPhoneticLatin(tl)
            FAMILY_AND_RELATION_ALIASES[tl]?.let { variants.addAll(it) }
            FAMILY_AND_RELATION_ALIASES[tp]?.let { variants.addAll(it) }
        }
        if (tokens.size == 1) {
            val single = phonetic.trim()
            FAMILY_AND_RELATION_ALIASES[single]?.let { variants.addAll(it) }
        }
        return variants.toList()
    }

    /**
     * Scores how closely [queryVariants] match a target [displayName] (0..100).
     */
    fun scoreNameMatch(queryVariants: List<String>, targetDisplayName: String): Int {
        if (queryVariants.isEmpty() || targetDisplayName.isBlank()) return 0
        val targetLower = targetDisplayName.lowercase().trim()
        val targetPhonetic = toPhoneticLatin(targetLower)
        val targetSkeleton = phoneticSkeleton(targetPhonetic)
        val targetWords = targetPhonetic.split(" ").filter { it.length >= 2 }

        var bestScore = 0
        for (qv in queryVariants) {
            val ql = qv.lowercase().trim()
            if (ql.length < 2) continue
            val qPhonetic = toPhoneticLatin(ql)
            val qSkeleton = phoneticSkeleton(qPhonetic)
            val qWords = qPhonetic.split(" ").filter { it.length >= 2 }

            val score = when {
                targetLower == ql || targetPhonetic == qPhonetic -> 100
                targetSkeleton.isNotBlank() && targetSkeleton == qSkeleton -> 96
                targetLower.startsWith(ql) || targetPhonetic.startsWith(qPhonetic) -> 90
                qWords.isNotEmpty() && qWords.all { qw ->
                    targetWords.any { tw -> tw == qw || tw.startsWith(qw) || phoneticSkeleton(tw) == phoneticSkeleton(qw) }
                } -> 88
                targetLower.contains(ql) || targetPhonetic.contains(qPhonetic) -> 82
                qSkeleton.length >= 3 && targetSkeleton.contains(qSkeleton) -> 76
                targetWords.any { tw ->
                    val twSkel = phoneticSkeleton(tw)
                    qWords.any { qw ->
                        val qwSkel = phoneticSkeleton(qw)
                        qwSkel.length >= 3 && twSkel.length >= 3 &&
                            (levenshtein(twSkel, qwSkel) <= 1 || similarity(tw, qw) >= 0.72f)
                    }
                } -> 68
                qPhonetic.length >= 4 && targetPhonetic.length >= 4 && similarity(qPhonetic, targetPhonetic) >= 0.74f -> 64
                else -> 0
            }
            if (score > bestScore) bestScore = score
        }
        return bestScore
    }

    private fun similarity(a: String, b: String): Float {
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1f
        return 1f - (levenshtein(a, b).toFloat() / maxLen.toFloat())
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in a.indices) {
            cur[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                cur[j + 1] = min(min(cur[j] + 1, prev[j + 1] + 1), prev[j] + cost)
            }
            val tmp = prev; prev = cur; cur = tmp
        }
        return prev[b.length]
    }
}

package com.quizkey.app.matching

import java.security.MessageDigest
import java.text.Normalizer

/**
 * Structured representation keeping raw text, normalized text, fingerprints,
 * mathematical tokens, and logical/polarity markers separate.
 */
data class NormalizedText(
    val raw: String,
    val normalized: String,
    val fingerprint: String,
    val signedNumbers: List<String>,
    val logicalMarkers: Set<String>
)

/**
 * Normalizes question and answer text while preserving Vietnamese diacritics,
 * mathematically meaningful signs/exponents/operators (e.g., "-5" != "5", "x²" != "x2"),
 * and logical/negation markers (e.g., "Đúng" != "Không đúng", "Tất cả" != "Một số").
 */
object TextNormalizer {

    private val zeroWidthRegex = Regex("[\u200B\u200C\u200D\u2060\uFEFF\u00AD]")
    private val unicodeSpacesRegex = Regex("[\u00A0\u2007\u202F]")
    private val whitespaceRegex = Regex("\\s+")
    private val leadingQuestionNumber = Regex(
        "^(?:(?:q(?:uestion)?|câu\\s*hỏi|câu|bài)\\s*#?\\s*\\d+\\s*[.):\\-]|\\[\\d+\\]\\s*|\\d+\\s*[.):\\-])\\s*"
    )
    private val leadingChoiceLabel = Regex("^\\(?\\s*[a-h]\\s*\\)?[.):\\]]\\s+|^\\[[a-h]\\]\\s+")
    private val numericTokenRegex = Regex("(?<!\\p{L})-?\\d+(?:[.,]\\d+)?%?")
    private val exponentTokenRegex = Regex("\\^[+-]?\\d+")
    private val mathOperatorTokenRegex = Regex("<=|>=|!=|~=|[+\\-*/=<>^±%]")

    private val stopWords = setOf(
        // English neutral stopwords (NEVER include negation/quantifiers like not/no/all/some/only/never/always)
        "the", "a", "an", "is", "are", "was", "were", "of", "in", "on", "to", "for",
        "with", "by", "at", "from", "this", "that", "these", "those", "it", "be",
        "as", "or", "and", "which", "what", "who", "how", "when", "where", "why",
        // Vietnamese neutral particles (NEVER include không/chưa/chỉ/sai/đúng/tất cả/một số/ngoại trừ)
        "là", "của", "và", "các", "những", "trong", "cho", "với", "về", "được",
        "này", "đó", "nào", "gì", "ai", "sao", "ở", "tại", "từ", "đến", "hay", "hoặc"
    )

    // Ordered longest-first so compound phrases match before single tokens
    private val logicalPhrases: List<Pair<String, String>> = listOf(
        "không bao giờ" to "NEG_ALWAYS",
        "không đúng" to "NEG_TRUE",
        "không phải" to "NEG_IS",
        "không có" to "NEG_HAVE",
        "không thể" to "NEG_CAN",
        "ngoại trừ" to "EXCEPT",
        "luôn luôn" to "ALWAYS",
        "tất cả" to "ALL",
        "một số" to "SOME",
        "duy nhất" to "ONLY",
        "ít nhất" to "AT_LEAST",
        "nhiều nhất" to "AT_MOST",
        "none of the above" to "NONE",
        "all of the above" to "ALL",
        "at least" to "AT_LEAST",
        "at most" to "AT_MOST",
        "is not" to "NEG_IS",
        "incorrect" to "FALSE",
        "except" to "EXCEPT",
        "without" to "NEG_HAVE",
        "never" to "NEG_ALWAYS",
        "always" to "ALWAYS",
        "cannot" to "NEG_CAN",
        "can't" to "NEG_CAN",
        "don't" to "NEG",
        "doesn't" to "NEG",
        "didn't" to "NEG",
        "isn't" to "NEG_IS",
        "aren't" to "NEG_IS",
        "false" to "FALSE",
        "true" to "TRUE",
        "only" to "ONLY",
        "none" to "NONE",
        "some" to "SOME",
        "all" to "ALL",
        "not" to "NEG",
        "no" to "NEG",
        "không" to "NEG",
        "chưa" to "NEG",
        "chẳng" to "NEG",
        "trừ" to "EXCEPT",
        "chỉ" to "ONLY",
        "sai" to "FALSE",
        "đúng" to "TRUE"
    )

    private val logicalPhraseRegexes = logicalPhrases.map { (phrase, tag) ->
        Regex("(?<![\\p{L}\\p{N}])${Regex.escape(phrase)}(?![\\p{L}\\p{N}])") to tag
    }

    private val contradictionPairs: List<Pair<Set<String>, Set<String>>> = listOf(
        setOf("TRUE") to setOf("NEG_TRUE", "FALSE"),
        setOf("ALWAYS") to setOf("NEG_ALWAYS"),
        setOf("ALL") to setOf("SOME", "NONE"),
        setOf("SOME") to setOf("NONE"),
        setOf("AT_LEAST") to setOf("AT_MOST"),
        setOf("NEG_HAVE") to emptySet(),
        setOf("NEG_CAN") to emptySet(),
        setOf("NEG_IS") to emptySet(),
        setOf("NEG") to emptySet(),
        setOf("EXCEPT") to emptySet(),
        setOf("ONLY") to emptySet()
    )

    private val superscriptMap = mapOf(
        '\u2070' to "^0", '\u00B9' to "^1", '\u00B2' to "^2", '\u00B3' to "^3",
        '\u2074' to "^4", '\u2075' to "^5", '\u2076' to "^6", '\u2077' to "^7",
        '\u2078' to "^8", '\u2079' to "^9", '\u207A' to "^+", '\u207B' to "^-"
    )

    private val subscriptMap = mapOf(
        '\u2080' to "_0", '\u2081' to "_1", '\u2082' to "_2", '\u2083' to "_3",
        '\u2084' to "_4", '\u2085' to "_5", '\u2086' to "_6", '\u2087' to "_7",
        '\u2088' to "_8", '\u2089' to "_9"
    )

    private fun replaceScriptsBeforeNfkc(input: String): String {
        val sb = StringBuilder(input.length + 8)
        for (ch in input) {
            when {
                ch in superscriptMap -> sb.append(superscriptMap[ch])
                ch in subscriptMap -> sb.append(subscriptMap[ch])
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun normalizeBase(raw: String): String {
        val preProcessed = replaceScriptsBeforeNfkc(
            raw.replace(zeroWidthRegex, "")
                .replace(unicodeSpacesRegex, " ")
        )
        return Normalizer.normalize(preProcessed, Normalizer.Form.NFKC)
            .replace('\u2212', '-') // unicode minus -> ASCII hyphen
            .replace('\u2013', '-') // en dash -> ASCII hyphen
            .replace('\u00D7', '*') // multiplication sign
            .replace('\u22C5', '*') // dot operator
            .replace('\u00B7', '*') // middle dot
            .replace('\u2219', '*') // bullet operator
            .replace('\u00F7', '/') // division sign
            .replace("\u2264", "<=")
            .replace("\u2265", ">=")
            .replace("\u2260", "!=")
            .replace("\u2248", "~=")
            .replace("\u00B1", "+-")
            .replace('\u2018', '\'')
            .replace('\u2019', '\'')
            .replace('\u201C', '"')
            .replace('\u201D', '"')
            .lowercase()
            .replace(whitespaceRegex, " ")
            .trim()
            .trimEnd('.', '?', ':', ';', ' ')
    }

    fun normalizeQuestion(raw: String): String {
        return normalizeBase(raw).replace(leadingQuestionNumber, "").trim()
    }

    fun normalizeChoice(raw: String): String {
        return normalizeBase(raw).replace(leadingChoiceLabel, "").trim()
    }

    fun normalizeStructured(raw: String, isChoice: Boolean = false): NormalizedText {
        val norm = if (isChoice) normalizeChoice(raw) else normalizeQuestion(raw)
        return NormalizedText(
            raw = raw,
            normalized = norm,
            fingerprint = sha256(norm),
            signedNumbers = extractSignedNumbers(norm),
            logicalMarkers = extractLogicalMarkers(norm)
        )
    }

    /**
     * Extracts signed numbers (preserving negative sign, decimal, percent) and exponents
     * so "-5" != "5", "50%" != "50", and "x²" != "x2".
     */
    fun extractSignedNumbers(text: String): List<String> {
        val norm = normalizeBase(text)
        val numbers = numericTokenRegex.findAll(norm).map { it.value }.toList()
        val exponents = exponentTokenRegex.findAll(norm).map { it.value }.toList()
        return numbers + exponents
    }

    /**
     * Extracts key mathematical operators for structural equivalence guards.
     */
    fun extractMathOperators(text: String): List<String> {
        val norm = normalizeBase(text)
        return mathOperatorTokenRegex.findAll(norm).map { it.value }.toList()
    }

    /**
     * Extracts semantic polarity, negation, and quantifier markers in English & Vietnamese.
     * Compound phrases like "không đúng" are consumed and masked so they map to NEG_TRUE
     * rather than colliding with standalone TRUE.
     */
    fun extractLogicalMarkers(text: String): Set<String> {
        var remaining = normalizeBase(text)
        if (remaining.isEmpty()) return emptySet()
        val found = mutableSetOf<String>()
        for ((regex, tag) in logicalPhraseRegexes) {
            if (regex.containsMatchIn(remaining)) {
                found.add(tag)
                remaining = regex.replace(remaining, " ")
            }
        }
        return found
    }

    /**
     * Returns true when two texts carry conflicting negation, polarity, or quantifier markers
     * (e.g., "Đúng" vs "Không đúng", "Có" vs "Không có", "Luôn luôn" vs "Không bao giờ",
     * "Tất cả" vs "Một số", "correct" vs "NOT correct").
     */
    fun hasLogicalConflict(a: String, b: String): Boolean {
        val markersA = extractLogicalMarkers(a)
        val markersB = extractLogicalMarkers(b)
        if (markersA == markersB) return false

        for ((side1, side2) in contradictionPairs) {
            val a1 = markersA.any { it in side1 }
            val a2 = markersA.any { it in side2 }
            val b1 = markersB.any { it in side1 }
            val b2 = markersB.any { it in side2 }

            if (side2.isEmpty()) {
                // Presence/absence of negation/exception/exclusivity marker
                if (a1 != b1) return true
            } else {
                if ((a1 && b2) || (a2 && b1)) return true
            }
        }

        // Catch "Có" vs "Không có", "Đúng" vs "Không đúng", and any differing marker sets
        // where one side has a NEG_* tag absent from the other side.
        val negTagsA = markersA.filter { it.startsWith("NEG") }.toSet()
        val negTagsB = markersB.filter { it.startsWith("NEG") }.toSet()
        if (negTagsA != negTagsB) return true

        // Catch "tất cả" vs "một số" / "all" vs "some" or any quantifier difference
        return false
    }

    fun tokenize(text: String): List<String> = tokenizeQuestion(text)

    fun tokenizeQuestion(text: String): List<String> = tokenizeNormalized(normalizeQuestion(text))

    fun tokenizeChoice(text: String): List<String> = tokenizeNormalized(normalizeChoice(text))

    fun tokenizeNormalized(norm: String): List<String> {
        if (norm.isBlank()) return emptyList()
        return norm
            .replace(Regex("[^\\p{L}\\p{N}\\-+*/.=<>^±%]"), " ")
            .split(whitespaceRegex)
            .filter { it.isNotBlank() && it !in stopWords }
    }

    /**
     * Produces a deterministic SHA-256 fingerprint independent of question number
     * and independent of the order of answer choices.
     */
    fun computeFingerprint(questionText: String, choices: List<String>): String {
        val normQ = normalizeQuestion(questionText)
        val sortedChoices = choices.map(::normalizeChoice).filter { it.isNotEmpty() }.sorted()
        val payload = normQ + "||" + sortedChoices.joinToString("|")
        return sha256(payload)
    }

    /**
     * Stem-only fingerprint for candidate lookup when a single choice has minor OCR noise.
     */
    fun computeStemFingerprint(questionText: String): String {
        return sha256(normalizeQuestion(questionText))
    }

    /**
     * Content-only fingerprint for an individual answer choice.
     */
    fun computeChoiceFingerprint(choiceText: String): String {
        return sha256(normalizeChoice(choiceText))
    }

    private fun sha256(payload: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

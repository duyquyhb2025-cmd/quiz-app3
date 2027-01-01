package com.quizkey.app

import com.quizkey.app.matching.AnswerVerificationStatus
import com.quizkey.app.matching.MatchDecision
import com.quizkey.app.matching.MatchStage
import com.quizkey.app.matching.MatchingConfig
import com.quizkey.app.matching.QuestionMatcher
import com.quizkey.app.matching.SavedQuestionCandidate
import com.quizkey.app.matching.TextNormalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class QuestionMatcherTest {

    private fun candidate(
        id: Long,
        q: String,
        choices: List<String>,
        answer: String,
        verified: Boolean = true,
        status: String = if (verified) "VERIFIED" else "UNVERIFIED"
    ): SavedQuestionCandidate = SavedQuestionCandidate(
        id = id,
        quizId = 1L,
        originalQuestion = q,
        normalizedQuestion = TextNormalizer.normalizeQuestion(q),
        choices = choices,
        correctAnswerContent = answer,
        fingerprint = TextNormalizer.computeFingerprint(q, choices),
        isVerified = verified,
        verificationStatus = status
    )

    @Test
    fun test1_parseTwentyQuestionQuiz() {
        val raw = (1..20).joinToString("\n\n") { i ->
            "$i. What is $i + 10?\nA. ${i + 7}\nB. ${i + 10}\nC. ${i + 13}\nD. ${i + 15}\nAnswer: B\nWhy: Simple addition (confidence high)"
        }
        val parsed = QuestionMatcher.parseQuizText(raw)
        assertEquals(20, parsed.size)
        assertEquals("B", parsed[0].answerLabel)
        assertEquals("11", parsed[0].answerContent)
        assertEquals("high", parsed[0].confidence)
        assertEquals("30", parsed[19].answerContent)
    }

    @Test
    fun parseVietnameseAndMultilineAndUnspacedQuestions() {
        val raw = """
            Câu 1: Thủ đô của Việt Nam
            là thành phố nào?
            A. Thành phố Hồ Chí Minh
            phía Nam
            B. Hà Nội
            C. Đà Nẵng
            D. Hải Phòng
            Đáp án: B
            Giải thích: Hà Nội là thủ đô của Việt Nam. (confidence high)
            Câu 2: Kết quả của 5 × 4 là gì?
            A: 15
            B: 20
            C: 25
            D: 30
            Đáp án đúng: 20
        """.trimIndent()

        val parsed = QuestionMatcher.parseQuizText(raw)
        assertEquals(2, parsed.size)
        assertEquals(1, parsed[0].number)
        assertTrue(parsed[0].choices["A"]!!.contains("phía Nam"))
        assertEquals("B", parsed[0].answerLabel)
        assertEquals("Hà Nội", parsed[0].answerContent)
        assertEquals("high", parsed[0].confidence)

        assertEquals(2, parsed[1].number)
        assertEquals("B", parsed[1].answerLabel)
        assertEquals("20", parsed[1].answerContent)
    }

    @Test
    fun structuredQuestionExtractionFlagsAmbiguousTokens() {
        val raw = "1. What is l00 + 20?\nA. 120\nB. 100\nC. 90\nD. 80"
        val structured = QuestionMatcher.parseStructuredQuestions(
            rawText = raw,
            ocrConfidence = 0.62f,
            lowConfidenceLines = listOf("l00 + 20"),
            ambiguousTokens = listOf("l00")
        )
        assertEquals(1, structured.size)
        assertEquals(1, structured[0].originalNumber)
        assertEquals(4, structured[0].choices.size)
        assertTrue(structured[0].ambiguousTokens.contains("l00"))
    }

    @Test
    fun test2_and_test3_fingerprintOrderNumberAndZeroWidthInvariance() {
        val fpOriginal = TextNormalizer.computeFingerprint(
            "1. What is 5 + 10?",
            listOf("12", "15", "18", "20")
        )
        val fpShuffled = TextNormalizer.computeFingerprint(
            "17)\u200B What is\u00A0 5 + 10?",
            listOf("D. 20", "C) 18", "B: 15", "(A) 12")
        )
        assertEquals(fpOriginal, fpShuffled)
    }

    @Test
    fun test3_and_test4_twentyShuffledQuestionsAndChoicesMatch100Percent() {
        val rng = Random(42)
        val labels = listOf("A", "B", "C", "D")
        val bank = (1..20).map { i ->
            val correct = "${i * 3}"
            val choices = listOf("${i * 3 - 2}", correct, "${i * 3 + 2}", "${i * 3 + 5}")
            candidate(i.toLong(), "$i. Compute $i × 3?", choices, correct)
        }

        val shuffledQuestions = bank.shuffled(rng)
        var autoCount = 0
        for ((idx, q) in shuffledQuestions.withIndex()) {
            val shuffledChoices = q.choices.shuffled(rng)
            val labeledChoices = shuffledChoices.mapIndexed { cIdx, c -> "${labels[cIdx]}. $c" }
            val result = QuestionMatcher.matchSingleQuestion(
                "${idx + 1}) Compute ${q.originalQuestion.substringAfter("Compute ")}",
                labeledChoices,
                bank
            )
            assertEquals("Expected AUTO_SELECT for Q${q.id}", MatchDecision.AUTO_SELECT, result.decision)
            assertEquals(q.id, result.questionId)
            assertEquals(q.correctAnswerContent, result.matchedAnswerContent)
            autoCount++
        }
        assertEquals(20, autoCount)
    }

    @Test
    fun test4_shuffledChoicesMatchesByContentNotLetter() {
        val bank = listOf(candidate(1L, "1. What is 5+10?", listOf("12", "15", "18", "20"), "15"))
        val shuffledScreen = listOf("7) What is  5+10?", "A. 20", "B. 18", "C. 15", "D. 12")
        val hits = QuestionMatcher.matchScreenNodes(shuffledScreen, bank)
        assertEquals(1, hits.size)
        assertEquals(MatchDecision.AUTO_SELECT, hits[0].decision)
        assertEquals(MatchStage.EXACT_NORMALIZED, hits[0].stage)
        assertEquals(3, hits[0].matchedNodeIndex) // index 3 is "C. 15"
        assertEquals("15", hits[0].matchedAnswerContent)
    }

    @Test
    fun test5_manualCorrectionAndConflictDetection() {
        val original = candidate(1L, "What is 5+10?", listOf("12", "15", "18", "20"), "15")
        val conflicting = candidate(2L, "What is 5+10?", listOf("12", "15", "18", "20"), "18")
        val screen = listOf("What is 5+10?", "20", "18", "15", "12")
        val hits = QuestionMatcher.matchScreenNodes(screen, listOf(original, conflicting))
        assertEquals(1, hits.size)
        assertEquals(MatchDecision.CONFLICT_MANUAL_REVIEW, hits[0].decision)
        assertTrue(hits[0].ambiguityFlags.contains("CONFLICTING_SAVED_ANSWERS"))
    }

    @Test
    fun mathSuperscriptSignPercentAndOperatorGuards() {
        assertNotEquals(
            TextNormalizer.normalizeBase("x²"),
            TextNormalizer.normalizeBase("x2")
        )
        assertNotEquals(
            TextNormalizer.extractSignedNumbers("-5"),
            TextNormalizer.extractSignedNumbers("5")
        )
        assertNotEquals(
            TextNormalizer.extractSignedNumbers("50%"),
            TextNormalizer.extractSignedNumbers("50")
        )
        assertEquals(
            TextNormalizer.normalizeBase("5 ≤ 10 × 2"),
            TextNormalizer.normalizeBase("5 <= 10 * 2")
        )

        val bank = listOf(candidate(1L, "What is 5+10?", listOf("12", "15", "18", "20"), "15"))
        assertTrue(QuestionMatcher.matchScreenNodes(listOf("What is 5+11?", "20", "18", "15", "12"), bank).isEmpty())
    }

    @Test
    fun vietnameseDiacriticsAndExactSentenceMatching() {
        assertNotEquals(
            TextNormalizer.normalizeChoice("đường thẳng"),
            TextNormalizer.normalizeChoice("duong thang")
        )
        val saved = "Quang hợp diễn ra chủ yếu ở lá cây nhờ chất diệp lục."
        val choices = listOf(
            "A. Quá trình hô hấp diễn ra ở rễ cây.",
            "B. QUANG HỢP   diễn ra chủ yếu ở lá cây nhờ chất diệp lục",
            "C. Thoát hơi nước xảy ra ở thân cây.",
            "D. Vận chuyển muối khoáng qua mạch gỗ."
        )
        val res = QuestionMatcher.resolveAnswerContent(saved, choices)
        assertEquals(AnswerVerificationStatus.UNIQUE_EXACT_MATCH, res.status)
        assertEquals(1, res.matchedIndex)
    }

    @Test
    fun vietnameseAndEnglishLogicalConflictsBlocked() {
        assertTrue(TextNormalizer.hasLogicalConflict("Đúng", "Không đúng"))
        assertTrue(TextNormalizer.hasLogicalConflict("Có", "Không có"))
        assertTrue(TextNormalizer.hasLogicalConflict("Luôn luôn", "Không bao giờ"))
        assertTrue(TextNormalizer.hasLogicalConflict("Tất cả", "Một số"))
        assertTrue(TextNormalizer.hasLogicalConflict("Which is correct?", "Which is NOT correct?"))
        assertTrue(TextNormalizer.hasLogicalConflict("True", "False"))
        assertFalse(TextNormalizer.hasLogicalConflict("Hà Nội", "Hà Nội"))

        // Đúng vs Không đúng resolution check
        val res1 = QuestionMatcher.resolveAnswerContent("Đúng", listOf("Không đúng", "Sai hoàn toàn"))
        assertEquals(AnswerVerificationStatus.LOGICAL_CONFLICT, res1.status)
        assertEquals(-1, res1.matchedIndex)

        // Stem negation conflict blocked
        val bank = listOf(candidate(1L, "Which statement is correct?", listOf("A1", "B1"), "A1"))
        val hits = QuestionMatcher.matchScreenNodes(listOf("Which statement is NOT correct?", "A1", "B1"), bank)
        assertEquals(1, hits.size)
        assertEquals(MatchDecision.BLOCK_NO_AUTO, hits[0].decision)
    }

    @Test
    fun shortClauseContainedInLongerDistractorDoesNotMatchBySubstring() {
        val saved = "10"
        val choices = listOf(
            "Approximately 100 meters per second",
            "Between 10 and 20 degrees",
            "Exactly 25 grams"
        )
        val res = QuestionMatcher.resolveAnswerContent(saved, choices)
        assertEquals(AnswerVerificationStatus.MISSING_CHOICE, res.status)
        assertEquals(-1, res.matchedIndex)
    }

    @Test
    fun duplicateAndNearDuplicateChoicesTriggerConflictManualReview() {
        val dupBank = listOf(candidate(1L, "Choose X?", listOf("Alpha", "Alpha", "Beta"), "Alpha"))
        val dupHits = QuestionMatcher.matchScreenNodes(listOf("Choose X?", "Alpha", "Beta", "Alpha"), dupBank)
        assertEquals(1, dupHits.size)
        assertEquals(MatchDecision.CONFLICT_MANUAL_REVIEW, dupHits[0].decision)
        assertEquals(AnswerVerificationStatus.DUPLICATE_CHOICES, dupHits[0].answerStatus)

        val nearDupChoices = listOf(
            "Quá trình quang hợp xảy ra ở lá cây xanh vào ban ngày",
            "Quá trình quang hợp xảy ra ở lá cây xanh vào ban đêm",
            "Quá trình hô hấp ở rễ"
        )
        val nearRes = QuestionMatcher.resolveAnswerContent(nearDupChoices[0], nearDupChoices)
        assertEquals(AnswerVerificationStatus.AMBIGUOUS_NEAR_DUPLICATE, nearRes.status)
    }

    @Test
    fun unverifiedAiPredictionRequiresConfirmation() {
        val unverified = candidate(1L, "What is 5+10?", listOf("12", "15", "18", "20"), "15", verified = false, status = "AI_PROPOSED")
        val screen = listOf("What is 5+10?", "20", "18", "15", "12")
        val hits = QuestionMatcher.matchScreenNodes(screen, listOf(unverified))
        assertEquals(1, hits.size)
        assertEquals(MatchDecision.CONFIRM_REQUIRED, hits[0].decision)
    }

    @Test
    fun fuzzyWordingChangePromptsConfirmationInsteadOfBlindAuto() {
        val bank = listOf(candidate(1L, "Which planet is closest to the Sun?", listOf("Mars", "Mercury"), "Mercury"))
        val screen = listOf("Which planet is closest to our Sun?", "Mercury", "Mars")
        val hits = QuestionMatcher.matchScreenNodes(screen, bank)
        assertEquals(1, hits.size)
        assertEquals(MatchDecision.CONFIRM_REQUIRED, hits[0].decision)
    }

    @Test
    fun minorOcrNoiseOnChoicePromptsConfirmationInsteadOfSilentDrop() {
        val bank = listOf(
            candidate(
                1L,
                "Which protocol encrypts web traffic?",
                listOf("Hypertext Transfer Protocol Secure", "Simple Mail Transfer Protocol", "File Transfer Protocol"),
                "Hypertext Transfer Protocol Secure"
            )
        )
        val screen = listOf(
            "Which protocol encrypts web traffic?",
            "File Transfer Protocol",
            "Simple Mail Transfer Protoco1", // OCR l/1 typo in distractor
            "Hypertext Transfer Protocol Secure"
        )
        val hits = QuestionMatcher.matchScreenNodes(screen, bank, MatchingConfig.BALANCED)
        assertEquals(1, hits.size)
        assertEquals(MatchDecision.CONFIRM_REQUIRED, hits[0].decision)
    }

    @Test
    fun missingAnswerChoiceBlocksAutoSelection() {
        val bank = listOf(candidate(1L, "Which color is sky?", listOf("Red", "Green", "Blue"), "Blue"))
        val screen = listOf("Which color is sky?", "Red", "Green", "Yellow")
        val hits = QuestionMatcher.matchScreenNodes(screen, bank)
        if (hits.isNotEmpty()) {
            assertEquals(MatchDecision.BLOCK_NO_AUTO, hits[0].decision)
        }
    }

    @Test
    fun performanceBenchmark_twentyQueriesAgainstHundredSavedQuestions() {
        val bank = (1..100).map { i ->
            candidate(
                i.toLong(),
                "$i. What is the atomic mass approximation of element number $i in group A?",
                listOf("${i * 2}", "${i * 2 + 1}", "${i * 2 + 3}", "${i * 2 + 5}"),
                "${i * 2 + 1}"
            )
        }
        val startMs = System.currentTimeMillis()
        var matched = 0
        for (i in 1..20) {
            val target = bank[i - 1]
            val res = QuestionMatcher.matchSingleQuestion(
                target.originalQuestion,
                target.choices.reversed(),
                bank
            )
            assertEquals(MatchDecision.AUTO_SELECT, res.decision)
            assertEquals(target.id, res.questionId)
            matched++
        }
        val elapsedMs = System.currentTimeMillis() - startMs
        assertEquals(20, matched)
        assertTrue("Expected matching 20x100 to complete under 3000ms, took ${elapsedMs}ms", elapsedMs < 3000L)
    }
}

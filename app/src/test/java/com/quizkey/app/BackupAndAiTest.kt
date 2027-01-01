package com.quizkey.app

import com.quizkey.app.ai.AiConfigStore
import com.quizkey.app.ai.AiProvider
import com.quizkey.app.ai.AiSettings
import com.quizkey.app.ai.AiSolverEngine
import com.quizkey.app.ai.HttpStatusException
import com.quizkey.app.autoselect.AutoSelectState
import com.quizkey.app.database.DatabaseBackupManager
import com.quizkey.app.database.VerificationStatus
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupAndAiTest {

    private fun sampleBackupV2(tamperChecksum: Boolean = false): String {
        val choicesJson = JSONObject()
            .put("A", "12")
            .put("B", "15")
            .put("C", "18")
            .put("D", "20")
            .toString()
        val q1 = JSONObject()
            .put("questionNumber", 1)
            .put("originalQuestion", "What is 5+10?")
            .put("choicesJson", choicesJson)
            .put("correctAnswerLabel", "B")
            .put("correctAnswerContent", "15")
            .put("isVerified", true)
            .put("verificationStatus", "VERIFIED")
        val q1Dup = JSONObject(q1.toString())
        val quizzesArr = JSONArray().put(
            JSONObject()
                .put("name", "Math Quiz")
                .put("description", "Sample quiz")
                .put("questions", JSONArray().put(q1).put(q1Dup))
        )
        val checksum = if (tamperChecksum) "0000deadbeef" else DatabaseBackupManager.computePayloadChecksum(quizzesArr.toString())
        return JSONObject()
            .put("version", 2)
            .put("checksum", checksum)
            .put("quizzes", quizzesArr)
            .toString()
    }

    @Test
    fun backupValidationAcceptsValidV2AndSkipsDuplicateFingerprints() {
        val result = DatabaseBackupManager.validateAndStage(sampleBackupV2())
        assertTrue(result.isValid)
        assertTrue(result.checksumVerified)
        assertEquals(2, result.schemaVersion)
        assertEquals(1, result.stagedQuizzes.size)
        assertEquals(1, result.stagedQuizzes[0].questions.size)
        assertEquals(1, result.skippedDuplicates)
    }

    @Test
    fun backupValidationRejectsTamperedChecksumAndMalformedJson() {
        val tampered = DatabaseBackupManager.validateAndStage(sampleBackupV2(tamperChecksum = true))
        assertFalse(tampered.isValid)
        assertTrue(tampered.errors.any { it.contains("checksum", ignoreCase = true) })

        val malformed = DatabaseBackupManager.validateAndStage("{not valid json!!!")
        assertFalse(malformed.isValid)

        val unsupportedVersion = DatabaseBackupManager.validateAndStage("""{"version": 99, "quizzes": []}""")
        assertFalse(unsupportedVersion.isValid)

        val missingChoices = DatabaseBackupManager.validateAndStage(
            """
            {
              "version": 1,
              "quizzes": [{
                "name": "Bad",
                "questions": [{
                  "originalQuestion": "Q1?",
                  "choicesJson": "{\"A\": \"Only one\"}",
                  "correctAnswerContent": "Only one"
                }]
              }]
            }
            """.trimIndent()
        )
        assertFalse(missingChoices.isValid)
    }

    @Test
    fun backupValidationAcceptsLegacyV1WithoutChecksum() {
        val v1 = """
            {
              "version": 1,
              "quizzes": [{
                "name": "Legacy",
                "questions": [{
                  "originalQuestion": "2 + 2?",
                  "choicesJson": "{\"A\": \"3\", \"B\": \"4\"}",
                  "correctAnswerLabel": "B",
                  "correctAnswerContent": "4",
                  "isVerified": true
                }]
              }]
            }
        """.trimIndent()
        val res = DatabaseBackupManager.validateAndStage(v1)
        assertTrue(res.isValid)
        assertFalse(res.checksumVerified)
        assertEquals(1, res.schemaVersion)
        assertEquals("VERIFIED", res.stagedQuizzes[0].questions[0].verificationStatus)
    }

    @Test
    fun aiStructuredParserHandlesMarkdownFencesAndNeverAutoVerifies() {
        val raw = """
            Here is the analysis:
            ```json
            [
              {
                "questionId": "1",
                "questionText": "What is 5+10?",
                "choices": {"A": "12", "B": "15", "C": "18"},
                "proposedAnswer": "B",
                "confidence": "high",
                "explanation": "5 plus 10 equals 15",
                "ambiguity": "",
                "status": "VERIFIED"
              },
              {
                "questionId": "2",
                "questionText": "Unclear item?",
                "choices": {"A": "Opt1", "B": "Opt2"},
                "proposedAnswer": "Z",
                "confidence": "low",
                "explanation": "Unsure",
                "ambiguity": "Text clipped",
                "status": "NEEDS_REVIEW"
              }
            ]
            ```
        """.trimIndent()
        val (proposals, usedFallback) = AiSolverEngine.parseStructuredResponse(raw)
        assertFalse(usedFallback)
        assertEquals(2, proposals.size)
        // Even if model returns "VERIFIED", parser forces AI_PROPOSED
        assertEquals(VerificationStatus.AI_PROPOSED, proposals[0].status)
        assertEquals("15", proposals[0].proposedAnswerContent)
        // Invalid answer / low confidence / ambiguity forces NEEDS_REVIEW
        assertEquals(VerificationStatus.NEEDS_REVIEW, proposals[1].status)
    }

    @Test
    fun aiConfigValidationAndSecretRedaction() {
        assertNotNull(AiConfigStore.validateSettings(AiSettings(apiKey = "")))
        assertNotNull(AiConfigStore.validateSettings(AiSettings(apiKey = "sk-test", endpoint = "http://example.com/v1")))
        assertNull(AiConfigStore.validateSettings(AiSettings(apiKey = "sk-test", endpoint = "http://localhost:11434/v1/chat/completions")))
        assertNull(AiConfigStore.validateSettings(AiSettings(apiKey = "sk-test", endpoint = "https://api.openai.com/v1/chat/completions")))

        val leaked = "Error calling ?key=my-secret-123 with Bearer tok_abc999"
        val redacted = AiSolverEngine.redactSecrets(leaked, "my-secret-123")
        assertFalse(redacted.contains("my-secret-123"))
        assertFalse(redacted.contains("tok_abc999"))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    @Test
    fun aiSolverRetriesTransientErrorsAndUsesGeminiHeaderAuth() = runTest {
        var calls = 0
        var capturedUrl = ""
        var capturedHeaderKey: String? = null
        val settings = AiSettings(
            provider = AiProvider.GEMINI,
            apiKey = "test-gemini-secret",
            maxRetries = 2,
            baseRetryDelayMs = 10L
        )
        val result = AiSolverEngine.solve(
            rawQuestions = "1. What is 5+10?\nA. 12\nB. 15",
            settings = settings,
            transport = { url, headers, _, _ ->
                calls++
                capturedUrl = url
                capturedHeaderKey = headers["x-goog-api-key"]
                if (calls == 1) {
                    throw HttpStatusException(429, "Rate limited")
                }
                """
                {
                  "candidates": [{
                    "content": {
                      "parts": [{
                        "text": "[{\"questionId\":\"1\",\"questionText\":\"What is 5+10?\",\"choices\":{\"A\":\"12\",\"B\":\"15\"},\"proposedAnswer\":\"B\",\"confidence\":\"high\",\"explanation\":\"5+10=15\",\"ambiguity\":\"\",\"status\":\"AI_PROPOSED\"}]"
                      }]
                    }
                  }]
                }
                """.trimIndent()
            }
        )
        assertTrue(result.isSuccess)
        assertEquals(2, calls)
        assertFalse("Gemini key must NOT appear in URL", capturedUrl.contains("test-gemini-secret"))
        assertEquals("test-gemini-secret", capturedHeaderKey)
        assertEquals(VerificationStatus.AI_PROPOSED, result.getOrThrow().proposals[0].status)
    }

    @Test
    fun automationSubmitGuardAndDuplicateCooldown() {
        assertTrue(AutoSelectState.isSubmitActionText("Submit Quiz"))
        assertTrue(AutoSelectState.isSubmitActionText("Nộp bài"))
        assertTrue(AutoSelectState.isSubmitActionText("Finish Attempt"))
        assertTrue(AutoSelectState.isSubmitActionText("Kết thúc bài thi"))
        assertFalse(AutoSelectState.isSubmitActionText("15"))
        assertFalse(AutoSelectState.isSubmitActionText("Đúng"))

        AutoSelectState.resetSession()
        assertTrue(AutoSelectState.canHandleNow("q1::test", nowMs = 1_000L))
        assertFalse(AutoSelectState.canHandleNow("q1::test", nowMs = 2_000L))
        assertTrue(AutoSelectState.canHandleNow("q1::test", nowMs = 12_000L))
    }
}

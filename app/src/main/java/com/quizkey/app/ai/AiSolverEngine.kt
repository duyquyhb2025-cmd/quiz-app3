package com.quizkey.app.ai

import com.quizkey.app.database.VerificationStatus
import com.quizkey.app.matching.QuestionMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import kotlin.math.min
import kotlin.random.Random

data class AiQuestionProposal(
    val questionId: String,
    val number: Int,
    val questionText: String,
    val choices: LinkedHashMap<String, String>,
    val proposedAnswerLabel: String,
    val proposedAnswerContent: String,
    val confidence: String,
    val explanation: String,
    val ambiguity: String,
    val status: VerificationStatus // Always AI_PROPOSED or NEEDS_REVIEW (never VERIFIED automatically)
)

data class AiSolvedResponse(
    val formattedText: String,
    val proposals: List<AiQuestionProposal>,
    val providerUsed: String,
    val modelUsed: String,
    val usedFallbackParser: Boolean = false
)

class HttpStatusException(val statusCode: Int, message: String) : IOException(message)

/**
 * Configurable AI Answer Analysis Engine supporting OpenAI-compatible, Anthropic,
 * and Google Gemini REST endpoints.
 *
 * Security & Reliability:
 * - Gemini API key sent via x-goog-api-key header (never in URL query string)
 * - API keys & bearer tokens redacted from all error messages
 * - Bounded exponential backoff with jitter on HTTP 429/5xx and transient IO errors
 * - Full coroutine cancellation support
 * - Structured JSON parsing recovery with strict separation from VERIFIED answers
 */
object AiSolverEngine {

    private val bearerRegex = Regex("(?i)bearer\\s+[a-zA-Z0-9._\\-]+")

    fun buildPrompt(rawQuestions: String): String = """
        You are an expert multiple-choice quiz analyzer (English & Vietnamese).
        Fix minor OCR line breaks and formatting errors while preserving ALL numbers, negative signs, math symbols, Vietnamese diacritics, and negation words (NOT, EXCEPT, KHÔNG, NGOẠI TRỪ, CHỈ, TẤT CẢ, MỘT SỐ).
        Analyze every question carefully and return ONLY a valid JSON array (no markdown fences, no extra prose) where each element has this exact structure:
        [
          {
            "questionId": "1",
            "questionText": "<clean question stem>",
            "choices": {
              "A": "<choice A text>",
              "B": "<choice B text>",
              "C": "<choice C text>",
              "D": "<choice D text>"
            },
            "proposedAnswer": "<single choice letter matching a key in choices>",
            "confidence": "high|medium|low",
            "explanation": "<concise 1-sentence reason>",
            "ambiguity": "<empty string if clear, otherwise describe uncertainty>",
            "status": "AI_PROPOSED|NEEDS_REVIEW"
          }
        ]

        Questions:
        $rawQuestions
    """.trimIndent()

    suspend fun solve(
        rawQuestions: String,
        settings: AiSettings,
        transport: suspend (url: String, headers: Map<String, String>, jsonBody: String, settings: AiSettings) -> String = ::postJson
    ): Result<AiSolvedResponse> = withContext(Dispatchers.IO) {
        try {
            require(rawQuestions.isNotBlank()) { "No question text to analyze." }
            val validationError = AiConfigStore.validateSettings(settings)
            if (validationError != null) {
                throw IllegalArgumentException(validationError)
            }

            val prompt = buildPrompt(rawQuestions)
            val text = executeWithRetry(settings) {
                when (settings.provider) {
                    AiProvider.OPENAI_COMPATIBLE -> callOpenAiCompatible(prompt, settings, transport)
                    AiProvider.ANTHROPIC -> callAnthropic(prompt, settings, transport)
                    AiProvider.GEMINI -> callGemini(prompt, settings, transport)
                }
            }
            check(text.isNotBlank()) { "AI returned an empty response." }
            val (proposals, usedFallback) = parseStructuredResponse(text)
            if (proposals.isEmpty()) {
                throw IllegalStateException("AI response could not be parsed into valid questions.")
            }
            Result.success(
                AiSolvedResponse(
                    formattedText = formatProposalsAsText(proposals),
                    proposals = proposals,
                    providerUsed = settings.provider.displayName,
                    modelUsed = settings.model,
                    usedFallbackParser = usedFallback
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val safeMessage = redactSecrets(e.message ?: e.javaClass.simpleName, settings.apiKey)
            Result.failure(IllegalStateException(safeMessage))
        }
    }

    internal suspend fun <T> executeWithRetry(
        settings: AiSettings,
        block: suspend () -> T
    ): T {
        val maxAttempts = settings.maxRetries.coerceIn(0, 5) + 1
        var lastError: Throwable? = null
        for (attempt in 1..maxAttempts) {
            currentCoroutineContext().ensureActive()
            try {
                return block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                lastError = e
                val retryable = isRetryable(e)
                if (!retryable || attempt >= maxAttempts) break
                val expDelay = min(15_000L, settings.baseRetryDelayMs * (1L shl (attempt - 1)))
                val jitter = Random.nextLong(0L, (expDelay / 4).coerceAtLeast(100L))
                delay(expDelay + jitter)
            }
        }
        throw lastError ?: IOException("Request failed after $maxAttempts attempt(s).")
    }

    internal fun isRetryable(e: Throwable): Boolean = when (e) {
        is HttpStatusException -> e.statusCode == 429 || e.statusCode in 500..599
        is SocketTimeoutException -> true
        is IOException -> true
        else -> false
    }

    internal fun redactSecrets(input: String, apiKey: String): String {
        var out = input.replace(bearerRegex, "Bearer [REDACTED]")
        if (apiKey.isNotBlank()) {
            out = out.replace(apiKey, "[REDACTED]")
        }
        return out.replace(Regex("(?i)(key|api_key|token)=([^&\\s]+)"), "$1=[REDACTED]")
    }

    /**
     * Parses structured JSON array/object responses from the AI provider with recovery
     * for markdown code fences or leading/trailing prose. Falls back to plain-text quiz
     * parsing if a provider ignores JSON formatting.
     *
     * Never returns VerificationStatus.VERIFIED — AI output always starts AI_PROPOSED or NEEDS_REVIEW.
     */
    internal fun parseStructuredResponse(rawText: String): Pair<List<AiQuestionProposal>, Boolean> {
        val cleaned = rawText
            .trim()
            .replace(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*```$"), "")
            .trim()

        val jsonCandidate = extractJsonPayload(cleaned)
        if (jsonCandidate != null) {
            val arr = runCatching {
                if (jsonCandidate.startsWith("[")) JSONArray(jsonCandidate)
                else {
                    val obj = JSONObject(jsonCandidate)
                    obj.optJSONArray("questions") ?: JSONArray().put(obj)
                }
            }.getOrNull()

            if (arr != null && arr.length() > 0) {
                val proposals = mutableListOf<AiQuestionProposal>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val qText = obj.optString("questionText", obj.optString("question", "")).trim()
                    if (qText.isEmpty()) continue

                    val choicesMap = linkedMapOf<String, String>()
                    val cObj = obj.optJSONObject("choices")
                    if (cObj != null) {
                        val keys = cObj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next().trim().uppercase()
                            val v = cObj.optString(k, cObj.optString(k.lowercase(), "")).trim()
                            if (k.isNotEmpty() && v.isNotEmpty()) choicesMap[k] = v
                        }
                    }
                    if (choicesMap.size < 2) continue

                    val rawProposed = obj.optString("proposedAnswer", obj.optString("answer", "")).trim()
                    val upperProposed = rawProposed.uppercase()
                    val (resolvedLabel, resolvedContent, resolutionAmbiguity) = when {
                        choicesMap.containsKey(upperProposed) -> {
                            Triple(upperProposed, choicesMap[upperProposed]!!, "")
                        }
                        else -> {
                            val res = QuestionMatcher.resolveAnswerContent(rawProposed, choicesMap.values.toList())
                            if (res.matchedIndex >= 0) {
                                val entry = choicesMap.entries.elementAt(res.matchedIndex)
                                Triple(entry.key, entry.value, "")
                            } else {
                                val fallbackEntry = choicesMap.entries.first()
                                Triple(
                                    fallbackEntry.key,
                                    fallbackEntry.value,
                                    "Proposed answer '$rawProposed' did not match available choices"
                                )
                            }
                        }
                    }

                    val confidence = obj.optString("confidence", "medium").lowercase()
                        .takeIf { it in setOf("high", "medium", "low") } ?: "medium"
                    val explanation = obj.optString("explanation", obj.optString("why", "")).trim()
                    val ambiguity = listOf(obj.optString("ambiguity", "").trim(), resolutionAmbiguity)
                        .filter { it.isNotEmpty() }
                        .joinToString("; ")
                    val rawStatus = obj.optString("status", "AI_PROPOSED").uppercase()
                    val status = if (rawStatus == "NEEDS_REVIEW" || ambiguity.isNotEmpty() || confidence == "low") {
                        VerificationStatus.NEEDS_REVIEW
                    } else {
                        VerificationStatus.AI_PROPOSED
                    }
                    val qId = obj.optString("questionId", "${i + 1}").ifBlank { "${i + 1}" }
                    proposals.add(
                        AiQuestionProposal(
                            questionId = qId,
                            number = qId.filter { it.isDigit() }.toIntOrNull() ?: (i + 1),
                            questionText = qText,
                            choices = choicesMap,
                            proposedAnswerLabel = resolvedLabel,
                            proposedAnswerContent = resolvedContent,
                            confidence = confidence,
                            explanation = explanation,
                            ambiguity = ambiguity,
                            status = status
                        )
                    )
                }
                if (proposals.isNotEmpty()) return proposals to false
            }
        }

        // Plain-text recovery fallback (preserves compatibility with models returning text blocks)
        val parsed = QuestionMatcher.parseQuizText(rawText)
        val fallbackProposals = parsed.mapIndexed { idx, p ->
            val label = p.answerLabel?.takeIf { p.choices.containsKey(it) }
                ?: p.choices.keys.firstOrNull()
                ?: "A"
            val content = p.choices[label] ?: ""
            val conf = p.confidence?.lowercase() ?: "medium"
            val ambig = p.ambiguity ?: if (p.answerLabel == null) "Answer label missing from AI text" else ""
            AiQuestionProposal(
                questionId = "${p.number ?: (idx + 1)}",
                number = p.number ?: (idx + 1),
                questionText = p.questionText,
                choices = LinkedHashMap(p.choices),
                proposedAnswerLabel = label,
                proposedAnswerContent = content,
                confidence = conf,
                explanation = p.explanation ?: "",
                ambiguity = ambig,
                status = if (ambig.isNotEmpty() || conf == "low") VerificationStatus.NEEDS_REVIEW else VerificationStatus.AI_PROPOSED
            )
        }
        return fallbackProposals to true
    }

    private fun extractJsonPayload(text: String): String? {
        val arrStart = text.indexOf('[')
        val arrEnd = text.lastIndexOf(']')
        if (arrStart >= 0 && arrEnd > arrStart) {
            return text.substring(arrStart, arrEnd + 1)
        }
        val objStart = text.indexOf('{')
        val objEnd = text.lastIndexOf('}')
        if (objStart >= 0 && objEnd > objStart) {
            return text.substring(objStart, objEnd + 1)
        }
        return null
    }

    private fun formatProposalsAsText(proposals: List<AiQuestionProposal>): String {
        return proposals.joinToString("\n\n") { p ->
            buildString {
                append("${p.number}. ${p.questionText}\n")
                p.choices.forEach { (k, v) -> append("$k. $v\n") }
                append("Answer: ${p.proposedAnswerLabel}\n")
                if (p.explanation.isNotBlank()) {
                    append("Why: ${p.explanation} (confidence ${p.confidence})")
                } else {
                    append("Why: (confidence ${p.confidence})")
                }
            }.trim()
        }
    }

    private suspend fun callOpenAiCompatible(
        prompt: String,
        s: AiSettings,
        transport: suspend (String, Map<String, String>, String, AiSettings) -> String
    ): String {
        val body = JSONObject()
            .put("model", s.model)
            .put("temperature", 0.1)
            .put(
                "messages",
                JSONArray().put(
                    JSONObject().put("role", "user").put("content", prompt)
                )
            )
        val raw = transport(
            s.endpoint,
            mapOf("Authorization" to "Bearer ${s.apiKey}"),
            body.toString(),
            s
        )
        val res = JSONObject(raw)
        return res.getJSONArray("choices")
            .getJSONObject(0)
            .getJSONObject("message")
            .getString("content")
    }

    private suspend fun callAnthropic(
        prompt: String,
        s: AiSettings,
        transport: suspend (String, Map<String, String>, String, AiSettings) -> String
    ): String {
        val body = JSONObject()
            .put("model", s.model)
            .put("max_tokens", 8192)
            .put(
                "messages",
                JSONArray().put(
                    JSONObject().put("role", "user").put("content", prompt)
                )
            )
        val raw = transport(
            s.endpoint,
            mapOf(
                "x-api-key" to s.apiKey,
                "anthropic-version" to "2023-06-01"
            ),
            body.toString(),
            s
        )
        val res = JSONObject(raw)
        val contentArr = res.getJSONArray("content")
        return (0 until contentArr.length())
            .joinToString("") { contentArr.getJSONObject(it).optString("text") }
    }

    private suspend fun callGemini(
        prompt: String,
        s: AiSettings,
        transport: suspend (String, Map<String, String>, String, AiSettings) -> String
    ): String {
        // Send API key strictly in header — never in query string URL
        val body = JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", prompt))
                    )
                )
            )
            .put(
                "generationConfig",
                JSONObject().put("temperature", 0.1)
            )
        val raw = transport(
            s.endpoint,
            mapOf("x-goog-api-key" to s.apiKey),
            body.toString(),
            s
        )
        val res = JSONObject(raw)
        val parts = res.getJSONArray("candidates")
            .getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
        return (0 until parts.length())
            .joinToString("") { parts.getJSONObject(it).optString("text") }
    }

    private fun postJson(
        url: String,
        headers: Map<String, String>,
        jsonBody: String,
        settings: AiSettings
    ): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = settings.connectTimeoutMs
            readTimeout = settings.readTimeoutMs
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                throw HttpStatusException(code, "HTTP $code: ${redactSecrets(text.take(240), settings.apiKey)}")
            }
            return text
        } finally {
            conn.disconnect()
        }
    }
}

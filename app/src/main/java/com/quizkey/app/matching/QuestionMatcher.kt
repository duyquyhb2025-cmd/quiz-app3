package com.quizkey.app.matching

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

enum class MatchDecision {
    AUTO_SELECT,            // High confidence + verified saved answer + unique choice + no conflict
    CONFIRM_REQUIRED,       // Medium/fuzzy/unverified or minor OCR difference -> prompt user
    BLOCK_NO_AUTO,          // Logical/numeric conflict, missing choice, or low confidence
    CONFLICT_MANUAL_REVIEW, // Multiple saved records disagree, duplicate choices, or near-tie
    NO_MATCH                // No viable candidate found
}

enum class MatchStage {
    EXACT_NORMALIZED,
    FINGERPRINT,
    FUZZY_LEXICAL,
    SEMANTIC_SIMILARITY,
    NO_MATCH
}

enum class AnswerVerificationStatus {
    UNIQUE_EXACT_MATCH,
    UNIQUE_FUZZY_MATCH,
    DUPLICATE_CHOICES,
    AMBIGUOUS_NEAR_DUPLICATE,
    LOGICAL_CONFLICT,
    MISSING_CHOICE,
    NO_MATCH
}

data class MatchingConfig(
    val fuzzyQuestionThreshold: Double = 0.84,
    val semanticQuestionThreshold: Double = 0.72,
    val fuzzyChoiceThreshold: Double = 0.88,
    val nearDuplicateChoiceThreshold: Double = 0.90,
    val minCandidateMargin: Double = 0.06,
    val minAutoConfidence: Double = 0.98,
    val requireVerifiedForAuto: Boolean = true,
    val allowFuzzyChoiceConfirmation: Boolean = true
) {
    companion object {
        val STRICT = MatchingConfig(
            fuzzyQuestionThreshold = 0.88,
            semanticQuestionThreshold = 0.78,
            fuzzyChoiceThreshold = 0.92,
            nearDuplicateChoiceThreshold = 0.86,
            minCandidateMargin = 0.08
        )
        val BALANCED = MatchingConfig()
    }
}

data class SavedQuestionCandidate(
    val id: Long,
    val quizId: Long,
    val originalQuestion: String,
    val normalizedQuestion: String,
    val choices: List<String>,
    val correctAnswerContent: String,
    val fingerprint: String,
    val isVerified: Boolean,
    val stemFingerprint: String = TextNormalizer.computeStemFingerprint(originalQuestion),
    val verificationStatus: String = if (isVerified) "VERIFIED" else "UNVERIFIED",
    val autoSelectEnabled: Boolean = true
)

data class ParsedQuestion(
    val number: Int?,
    val questionText: String,
    val choices: LinkedHashMap<String, String>, // label ("A") -> content ("15")
    val answerLabel: String?,
    val answerContent: String?,
    val explanation: String?,
    val confidence: String?,
    val ambiguity: String? = null
)

data class ScannedQuestion(
    val questionId: String,
    val originalNumber: Int?,
    val rawQuestionStem: String,
    val normalizedQuestionStem: String,
    val choices: LinkedHashMap<String, String>,
    val originalAnswerLabels: List<String>,
    val imageRef: String? = null,
    val ocrConfidence: Float? = null,
    val ambiguousTokens: List<String> = emptyList(),
    val sourceRegion: String? = null
)

data class AnswerResolution(
    val status: AnswerVerificationStatus,
    val matchedIndex: Int = -1,
    val matchedChoiceText: String? = null,
    val similarity: Double = 0.0,
    val ambiguousIndices: List<Int> = emptyList(),
    val reason: String
)

data class MatchCandidateSummary(
    val questionId: Long,
    val quizId: Long,
    val stage: MatchStage,
    val score: Double,
    val answerContent: String,
    val isVerified: Boolean
)

data class MatchResult(
    val questionId: Long?,
    val quizId: Long?,
    val normalizedSeenQuestion: String,
    val decision: MatchDecision,
    val stage: MatchStage,
    val confidenceScore: Double,
    val matchedNodeIndex: Int,
    val matchedAnswerContent: String?,
    val reason: String,
    val marginToRunnerUp: Double = 1.0,
    val answerStatus: AnswerVerificationStatus = AnswerVerificationStatus.NO_MATCH,
    val competingCandidates: List<MatchCandidateSummary> = emptyList(),
    val ambiguityFlags: List<String> = emptyList(),
    val evidence: List<String> = emptyList()
)

/**
 * Deterministic, conservative 6-stage offline question matcher and content-based
 * answer resolver.
 *
 * Golden Rule: MATCH ANSWER CONTENT, NEVER HISTORICAL ANSWER LETTERS.
 */
object QuestionMatcher {

    private val choiceOnlyRegex = Regex("^\\(?[A-Ha-h]\\)?[.):\\]]?$")
    private val choiceLineRegex = Regex("^\\(?([A-Ha-h])\\)?[.):\\]]\\s+(.+)$")
    private val answerLineRegex = Regex(
        "(?iu)^(?:answer|correct(?:\\s+answer)?|ans|đáp\\s*án(?:\\s*đúng)?|trả\\s*lời)\\s*[:\\-]\\s*(.+)$"
    )
    private val answerLetterExtractRegex = Regex("^\\(?([A-Ha-h])\\)?(?:[.):\\]]|\\s|$)")
    private val questionNumRegex = Regex(
        "(?iu)^(?:(?:q(?:uestion)?|câu\\s*hỏi|câu|bài)\\s*#?\\s*(\\d+)\\s*[.):\\-]|\\[(\\d+)\\]|(\\d+)\\s*[.):\\-])\\s*(.+)$"
    )
    private val whyLineRegex = Regex("(?iu)^(?:why|explanation|reason|giải\\s*thích|lý\\s*do)\\s*[:\\-]\\s*(.+)$")
    private val confidenceLineRegex = Regex("(?iu)(?:confidence\\s*[:\\-]?\\s*|\\(confidence\\s+)(low|medium|high)\\b")

    /**
     * Parses raw quiz text (English or Vietnamese) into structured questions.
     * Supports:
     * - Blank-line-separated blocks AND unspaced blocks when a new question number starts
     * - Multi-line wrapped question stems AND multi-line wrapped answer choices
     * - Answer labels (A./B)/C:/D]) or content-only answer lines
     */
    fun parseQuizText(rawText: String): List<ParsedQuestion> {
        if (rawText.isBlank()) return emptyList()
        val normalizedNewlines = rawText.replace("\r\n", "\n").replace("\r", "\n")
        val rawBlocks = normalizedNewlines.split(Regex("\\n\\s*\\n+"))
        val expandedBlocks = mutableListOf<String>()

        for (block in rawBlocks) {
            expandedBlocks.addAll(splitJoinedQuestions(block))
        }
        return expandedBlocks.mapNotNull(::parseBlock)
    }

    private fun splitJoinedQuestions(block: String): List<String> {
        val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return emptyList()

        val result = mutableListOf<String>()
        val current = mutableListOf<String>()
        var seenChoices = false

        for (line in lines) {
            val startsNewQuestion = seenChoices && questionNumRegex.matches(line) && !choiceLineRegex.matches(line)
            if (startsNewQuestion) {
                result.add(current.joinToString("\n"))
                current.clear()
                seenChoices = false
            }
            if (choiceLineRegex.matches(line)) {
                seenChoices = true
            }
            current.add(line)
        }
        if (current.isNotEmpty()) {
            result.add(current.joinToString("\n"))
        }
        return result
    }

    private fun parseBlock(block: String): ParsedQuestion? {
        val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null

        val questionLines = mutableListOf<String>()
        val choices = linkedMapOf<String, String>()
        var lastChoiceLabel: String? = null
        var number: Int? = null
        var rawAnswerPart: String? = null
        var explanation: String? = null
        var confidence: String? = null
        var inMetaSection = false

        for (line in lines) {
            val ansMatch = answerLineRegex.find(line)
            val whyMatch = whyLineRegex.find(line)
            val choiceMatch = choiceLineRegex.find(line)

            when {
                ansMatch != null -> {
                    rawAnswerPart = ansMatch.groupValues[1].trim()
                    confidenceLineRegex.find(line)?.let { confidence = it.groupValues[1].lowercase() }
                    inMetaSection = true
                }
                whyMatch != null -> {
                    explanation = whyMatch.groupValues[1].trim()
                    confidenceLineRegex.find(line)?.let { confidence = it.groupValues[1].lowercase() }
                    inMetaSection = true
                }
                choiceMatch != null && !inMetaSection -> {
                    val label = choiceMatch.groupValues[1].uppercase()
                    choices[label] = choiceMatch.groupValues[2].trim()
                    lastChoiceLabel = label
                }
                choices.isEmpty() && !inMetaSection -> {
                    if (questionLines.isEmpty()) {
                        val numMatch = questionNumRegex.find(line)
                        if (numMatch != null) {
                            number = listOf(numMatch.groupValues[1], numMatch.groupValues[2], numMatch.groupValues[3])
                                .firstOrNull { it.isNotEmpty() }?.toIntOrNull()
                            questionLines.add(numMatch.groupValues[4].trim())
                        } else {
                            questionLines.add(line)
                        }
                    } else {
                        questionLines.add(line)
                    }
                }
                lastChoiceLabel != null && !inMetaSection -> {
                    // Preserve continuation lines of wrapped multi-line answer choices
                    val prev = choices[lastChoiceLabel] ?: ""
                    choices[lastChoiceLabel] = "$prev $line".trim()
                }
                inMetaSection && explanation != null -> {
                    explanation = "$explanation $line".trim()
                }
            }
        }

        if (questionLines.isEmpty() || choices.size < 2) return null

        var answerLabel: String? = null
        var answerContent: String? = null
        var ambiguity: String? = null

        if (rawAnswerPart != null) {
            val cleanedAns = rawAnswerPart.replace(Regex("\\s*\\(confidence\\s+(low|medium|high)\\)\\s*$", RegexOption.IGNORE_CASE), "").trim()
            val letterMatch = answerLetterExtractRegex.find(cleanedAns)
            val candidateLetter = letterMatch?.groupValues?.get(1)?.uppercase()
            if (candidateLetter != null && choices.containsKey(candidateLetter) && cleanedAns.length <= 4) {
                answerLabel = candidateLetter
                answerContent = choices[candidateLetter]
            } else {
                // Content-based answer fallback (e.g., "Answer: 15")
                val resolved = resolveAnswerContent(cleanedAns, choices.values.toList())
                if (resolved.matchedIndex >= 0) {
                    val entry = choices.entries.elementAt(resolved.matchedIndex)
                    answerLabel = entry.key
                    answerContent = entry.value
                } else {
                    ambiguity = "Answer text '$cleanedAns' could not be uniquely matched to a choice"
                }
            }
        }

        return ParsedQuestion(
            number = number,
            questionText = questionLines.joinToString(" "),
            choices = choices,
            answerLabel = answerLabel,
            answerContent = answerContent,
            explanation = explanation,
            confidence = confidence ?: "medium",
            ambiguity = ambiguity
        )
    }

    /**
     * Converts parsed OCR text into structured ScannedQuestion records for editable review.
     */
    fun parseStructuredQuestions(
        rawText: String,
        ocrConfidence: Float? = null,
        lowConfidenceLines: List<String> = emptyList(),
        ambiguousTokens: List<String> = emptyList(),
        imageRef: String? = null
    ): List<ScannedQuestion> {
        val parsed = parseQuizText(rawText)
        return parsed.mapIndexed { idx, p ->
            val qAmbiguous = ambiguousTokens.filter { tok ->
                tok.isNotBlank() && (
                    p.questionText.contains(tok, ignoreCase = true) ||
                        p.choices.values.any { it.contains(tok, ignoreCase = true) }
                    )
            }
            val lineFlags = lowConfidenceLines.filter { line ->
                line.isNotBlank() && (
                    p.questionText.contains(line, ignoreCase = true) ||
                        p.choices.values.any { it.contains(line, ignoreCase = true) }
                    )
            }
            ScannedQuestion(
                questionId = "scan_${idx + 1}_${TextNormalizer.computeStemFingerprint(p.questionText).take(8)}",
                originalNumber = p.number ?: (idx + 1),
                rawQuestionStem = p.questionText,
                normalizedQuestionStem = TextNormalizer.normalizeQuestion(p.questionText),
                choices = LinkedHashMap(p.choices),
                originalAnswerLabels = p.choices.keys.toList(),
                imageRef = imageRef,
                ocrConfidence = ocrConfidence,
                ambiguousTokens = (qAmbiguous + lineFlags).distinct()
            )
        }
    }

    /**
     * Resolves verified answer content against the current shuffled list of choices.
     * Enforces:
     * 1. Exact normalized full-text match
     * 2. Choice fingerprint match
     * 3. Duplicate choice detection
     * 4. Logical/negation/quantifier conflict prevention (Đúng != Không đúng, Tất cả != Một số)
     * 5. Numeric/sign/operator preservation (-5 != 5, 50% != 50)
     * 6. NO substring containment as equivalence
     * 7. Near-duplicate ambiguity detection
     */
    fun resolveAnswerContent(
        savedAnswerContent: String,
        currentChoices: List<String>,
        config: MatchingConfig = MatchingConfig.BALANCED
    ): AnswerResolution {
        if (savedAnswerContent.isBlank() || currentChoices.isEmpty()) {
            return AnswerResolution(
                status = AnswerVerificationStatus.NO_MATCH,
                reason = "Saved answer content or current choices are empty"
            )
        }

        val targetNorm = TextNormalizer.normalizeChoice(savedAnswerContent)
        val targetFp = TextNormalizer.computeChoiceFingerprint(savedAnswerContent)
        val targetNums = TextNormalizer.extractSignedNumbers(targetNorm)
        val targetOps = TextNormalizer.extractMathOperators(targetNorm)
        val choicesNorm = currentChoices.map(TextNormalizer::normalizeChoice)
        val choicesFp = currentChoices.map(TextNormalizer::computeChoiceFingerprint)

        // Check exact normalized match (Stage 1) and choice fingerprint match (Stage 2)
        val exactIndices = choicesNorm.indices.filter { idx ->
            choicesNorm[idx] == targetNorm || choicesFp[idx] == targetFp
        }

        if (exactIndices.size > 1) {
            return AnswerResolution(
                status = AnswerVerificationStatus.DUPLICATE_CHOICES,
                matchedIndex = -1,
                ambiguousIndices = exactIndices,
                similarity = 1.0,
                reason = "Duplicate choices match saved answer '$savedAnswerContent' (${exactIndices.size} identical options)"
            )
        }

        if (exactIndices.size == 1) {
            val matchIdx = exactIndices[0]
            // Check if another choice is a near-duplicate or logically conflicting lookalike
            val nearDuplicates = choicesNorm.indices.filter { other ->
                if (other == matchIdx) return@filter false
                val otherNorm = choicesNorm[other]
                if (TextNormalizer.hasLogicalConflict(targetNorm, otherNorm)) return@filter false
                if (TextNormalizer.extractSignedNumbers(otherNorm) != targetNums) return@filter false
                combinedLexicalSimilarity(targetNorm, otherNorm) >= config.nearDuplicateChoiceThreshold
            }
            if (nearDuplicates.isNotEmpty()) {
                return AnswerResolution(
                    status = AnswerVerificationStatus.AMBIGUOUS_NEAR_DUPLICATE,
                    matchedIndex = matchIdx,
                    matchedChoiceText = currentChoices[matchIdx],
                    similarity = 1.0,
                    ambiguousIndices = listOf(matchIdx) + nearDuplicates,
                    reason = "Exact choice found, but near-duplicate option(s) also exist — manual review required"
                )
            }
            return AnswerResolution(
                status = AnswerVerificationStatus.UNIQUE_EXACT_MATCH,
                matchedIndex = matchIdx,
                matchedChoiceText = currentChoices[matchIdx],
                similarity = 1.0,
                reason = "Unique exact normalized answer content match"
            )
        }

        // Check for logical conflicts or numeric near-misses before fuzzy matching
        var sawLogicalConflict = false
        data class ChoiceScore(val index: Int, val score: Double, val text: String)
        val scored = mutableListOf<ChoiceScore>()

        for (idx in currentChoices.indices) {
            val cNorm = choicesNorm[idx]
            if (cNorm.isEmpty()) continue

            if (TextNormalizer.hasLogicalConflict(targetNorm, cNorm)) {
                val sharesDirectForm = cNorm == "không $targetNorm" ||
                    targetNorm == "không $cNorm" ||
                    cNorm == "not $targetNorm" ||
                    targetNorm == "not $cNorm"
                if (sharesDirectForm || combinedLexicalSimilarity(targetNorm, cNorm) >= 0.35) {
                    sawLogicalConflict = true
                }
                continue
            }

            // Guard numeric/operator identity — never map "15" to "16" or "-5" to "5" or "50%" to "50"
            if (TextNormalizer.extractSignedNumbers(cNorm) != targetNums) continue
            if (targetNums.isNotEmpty() && TextNormalizer.extractMathOperators(cNorm) != targetOps) continue

            // Never use raw substring containment as proof of equivalence!
            val sim = combinedLexicalSimilarity(targetNorm, cNorm)
            if (sim >= config.fuzzyChoiceThreshold) {
                scored.add(ChoiceScore(idx, sim, currentChoices[idx]))
            }
        }

        if (scored.isEmpty()) {
            return if (sawLogicalConflict) {
                AnswerResolution(
                    status = AnswerVerificationStatus.LOGICAL_CONFLICT,
                    reason = "Only logically conflicting choices (e.g. negation/quantifier mismatch) resemble '$savedAnswerContent'"
                )
            } else {
                AnswerResolution(
                    status = AnswerVerificationStatus.MISSING_CHOICE,
                    reason = "Saved answer content '$savedAnswerContent' was not found among current choices"
                )
            }
        }

        scored.sortByDescending { it.score }
        if (scored.size > 1 && (scored[0].score - scored[1].score) < config.minCandidateMargin) {
            return AnswerResolution(
                status = AnswerVerificationStatus.AMBIGUOUS_NEAR_DUPLICATE,
                matchedIndex = scored[0].index,
                matchedChoiceText = scored[0].text,
                similarity = scored[0].score,
                ambiguousIndices = scored.take(2).map { it.index },
                reason = "Multiple choices have similar wording to saved answer — manual review required"
            )
        }

        return AnswerResolution(
            status = AnswerVerificationStatus.UNIQUE_FUZZY_MATCH,
            matchedIndex = scored[0].index,
            matchedChoiceText = scored[0].text,
            similarity = scored[0].score,
            reason = "Fuzzy answer content match (${"%.0f".format(scored[0].score * 100)}%) — verify before selecting"
        )
    }

    /**
     * Direct match entry point for a single structured question (stem + choices)
     * against the offline saved question bank.
     */
    fun matchSingleQuestion(
        seenQuestion: String,
        seenChoices: List<String>,
        bank: List<SavedQuestionCandidate>,
        config: MatchingConfig = MatchingConfig.BALANCED
    ): MatchResult {
        val seenNorm = TextNormalizer.normalizeQuestion(seenQuestion)
        if (seenNorm.length < 2 || bank.isEmpty()) {
            return noMatch(seenNorm, "Empty question or empty saved bank")
        }
        val nodes = listOf(seenQuestion) + seenChoices
        val hits = matchScreenNodes(nodes, bank, config)
        return hits.firstOrNull { it.normalizedSeenQuestion == seenNorm }
            ?: noMatch(seenNorm, "No matching saved question found")
    }

    /**
     * Matches visible screen nodes (ordered top-to-bottom) against saved candidates
     * using the 6-stage deterministic pipeline:
     *   1. Exact normalized text
     *   2. Structural SHA-256 fingerprint (independent of order/labels)
     *   3. Combined lexical similarity (Dice bigram, Levenshtein, word n-gram, char 3-gram)
     *   4. Semantic token similarity (offline cosine + Jaccard fallback — never auto-selects alone)
     *   5. Answer-choice content verification + logical/numeric guards
     *   6. Confidence, margin, and conflict decision engine
     */
    fun matchScreenNodes(
        rawNodes: List<String>,
        bank: List<SavedQuestionCandidate>,
        config: MatchingConfig = MatchingConfig.BALANCED
    ): List<MatchResult> {
        if (rawNodes.isEmpty() || bank.isEmpty()) return emptyList()

        val rows = rawNodes.withIndex()
            .filter { it.value.isNotBlank() && !choiceOnlyRegex.matches(it.value.trim()) }
        if (rows.isEmpty()) return emptyList()

        // Precompute saved metadata once per scan (avoids O(nodes * bank) allocations)
        val preparedBank = bank.mapNotNull { item ->
            if (item.choices.size < 2) return@mapNotNull null
            val savedNorm = item.normalizedQuestion.ifBlank {
                TextNormalizer.normalizeQuestion(item.originalQuestion)
            }
            PreparedCandidate(
                item = item,
                normQuestion = savedNorm,
                stemFp = item.stemFingerprint.ifBlank { TextNormalizer.computeStemFingerprint(savedNorm) },
                signedNumbers = TextNormalizer.extractSignedNumbers(savedNorm),
                normChoicesSorted = item.choices.map(TextNormalizer::normalizeChoice).sorted(),
                normChoices = item.choices.map(TextNormalizer::normalizeChoice)
            )
        }
        val byChoiceCount = preparedBank.groupBy { it.item.choices.size }
        val results = mutableListOf<MatchResult>()

        for (i in rows.indices) {
            val seenRaw = rows[i].value
            val seenNorm = TextNormalizer.normalizeQuestion(seenRaw)
            if (seenNorm.length < 3) continue
            val seenNums = TextNormalizer.extractSignedNumbers(seenNorm)
            val seenStemFp = TextNormalizer.computeStemFingerprint(seenNorm)
            val remainingCount = rows.size - i - 1
            if (remainingCount < 2) continue

            val candidates = mutableListOf<CandidateEval>()
            var logicalConflictSeen = false
            var logicalConflictCandidate: PreparedCandidate? = null

            for ((choiceCount, group) in byChoiceCount) {
                if (remainingCount < choiceCount) continue

                val shownSlice = rows.subList(i + 1, i + 1 + choiceCount)
                val shownChoicesRaw = shownSlice.map { it.value }
                val shownChoicesNorm = shownChoicesRaw.map(TextNormalizer::normalizeChoice)
                val shownChoicesSorted = shownChoicesNorm.sorted()
                val seenFp = TextNormalizer.computeFingerprint(seenRaw, shownChoicesNorm)

                for (prep in group) {
                    val item = prep.item

                    // Check exact choice-set equality OR high overlap (to surface minor OCR noise / missing choice)
                    val choicesExactSetMatch = shownChoicesSorted == prep.normChoicesSorted
                    val choiceSetOverlap = if (choicesExactSetMatch) 1.0 else computeChoiceSetSimilarity(shownChoicesNorm, prep.normChoices)
                    if (!choicesExactSetMatch && choiceSetOverlap < 0.75) continue

                    // Numeric/sign guard on question stem
                    if (seenNums != prep.signedNumbers) continue

                    // Check stem similarity first so we detect logical conflicts accurately
                    val isExact = seenNorm == prep.normQuestion
                    val isStemFp = seenStemFp == prep.stemFp
                    val isFullFp = seenFp == item.fingerprint
                    val lexicalScore = combinedLexicalSimilarity(seenNorm, prep.normQuestion)
                    val semanticScore = max(
                        cosineTokenSimilarity(seenRaw, item.originalQuestion),
                        jaccardTokenSimilarity(seenRaw, item.originalQuestion)
                    )

                    val hasStemLogicalConflict = TextNormalizer.hasLogicalConflict(seenRaw, item.originalQuestion)
                    if (hasStemLogicalConflict) {
                        if (lexicalScore >= 0.55 || semanticScore >= 0.55) {
                            logicalConflictSeen = true
                            logicalConflictCandidate = prep
                        }
                        continue
                    }

                    val (stage, score) = when {
                        isExact && choicesExactSetMatch -> MatchStage.EXACT_NORMALIZED to 1.0
                        isFullFp -> MatchStage.FINGERPRINT to 0.99
                        (isExact || isStemFp) && !choicesExactSetMatch -> {
                            // Stem exact, minor choice OCR variation -> never blind auto
                            MatchStage.FUZZY_LEXICAL to min(0.95, 0.75 + 0.2 * choiceSetOverlap)
                        }
                        lexicalScore >= config.fuzzyQuestionThreshold -> MatchStage.FUZZY_LEXICAL to lexicalScore
                        semanticScore >= config.semanticQuestionThreshold -> MatchStage.SEMANTIC_SIMILARITY to semanticScore
                        else -> continue
                    }

                    // Stage 5: Answer-choice content verification
                    val ansRes = resolveAnswerContent(item.correctAnswerContent, shownChoicesRaw, config)
                    val targetNodeIndex = if (ansRes.matchedIndex >= 0) shownSlice[ansRes.matchedIndex].index else -1

                    val evidence = mutableListOf<String>()
                    if (isExact) evidence.add("Exact normalized question stem")
                    if (isFullFp) evidence.add("Full order-independent SHA-256 fingerprint match")
                    else if (isStemFp) evidence.add("Stem fingerprint match")
                    if (choicesExactSetMatch) evidence.add("All answer choices match exactly (order-independent)")
                    else evidence.add("Choice set similarity ${(choiceSetOverlap * 100).toInt()}%")
                    evidence.add("Answer resolution: ${ansRes.status.name}")

                    val ambiguityFlags = mutableListOf<String>()
                    if (!choicesExactSetMatch) ambiguityFlags.add("CHOICE_TEXT_VARIATION")
                    if (ansRes.status != AnswerVerificationStatus.UNIQUE_EXACT_MATCH) ambiguityFlags.add(ansRes.status.name)
                    if (!item.isVerified) ambiguityFlags.add("UNVERIFIED_ANSWER")
                    if (stage == MatchStage.SEMANTIC_SIMILARITY) ambiguityFlags.add("SEMANTIC_ONLY")

                    candidates.add(
                        CandidateEval(
                            item = item,
                            stage = stage,
                            score = score,
                            nodeIndex = targetNodeIndex,
                            answerNorm = TextNormalizer.normalizeChoice(item.correctAnswerContent),
                            answerResolution = ansRes,
                            evidence = evidence,
                            ambiguityFlags = ambiguityFlags
                        )
                    )
                }
            }

            if (candidates.isEmpty()) {
                if (logicalConflictSeen && logicalConflictCandidate != null) {
                    results.add(
                        MatchResult(
                            questionId = logicalConflictCandidate.item.id,
                            quizId = logicalConflictCandidate.item.quizId,
                            normalizedSeenQuestion = seenNorm,
                            decision = MatchDecision.BLOCK_NO_AUTO,
                            stage = MatchStage.NO_MATCH,
                            confidenceScore = 0.0,
                            matchedNodeIndex = -1,
                            matchedAnswerContent = null,
                            reason = "Blocked: logical/negation conflict detected between visible question and saved record",
                            answerStatus = AnswerVerificationStatus.LOGICAL_CONFLICT,
                            ambiguityFlags = listOf("LOGICAL_CONFLICT_STEM")
                        )
                    )
                }
                continue
            }

            // Rank strongest hits first
            val strongHits = candidates.filter {
                it.stage == MatchStage.EXACT_NORMALIZED || it.stage == MatchStage.FINGERPRINT
            }.ifEmpty { candidates }.sortedByDescending { it.score }

            val best = strongHits.first()
            val distinctAnswers = strongHits
                .filter { it.score >= best.score - config.minCandidateMargin }
                .map { it.answerNorm }
                .distinct()

            val runnerUpDifferentAnswer = strongHits.firstOrNull { it.answerNorm != best.answerNorm }
            val margin = if (runnerUpDifferentAnswer != null) best.score - runnerUpDifferentAnswer.score else 1.0

            val summaries = strongHits.take(4).map {
                MatchCandidateSummary(
                    questionId = it.item.id,
                    quizId = it.item.quizId,
                    stage = it.stage,
                    score = it.score,
                    answerContent = it.item.correctAnswerContent,
                    isVerified = it.item.isVerified
                )
            }

            val flags = best.ambiguityFlags.toMutableList()
            val (decision, reason) = when {
                distinctAnswers.size > 1 -> {
                    flags.add("CONFLICTING_SAVED_ANSWERS")
                    MatchDecision.CONFLICT_MANUAL_REVIEW to
                        "Multiple saved records disagree on the correct answer content (${distinctAnswers.size} competing answers)"
                }
                best.answerResolution.status == AnswerVerificationStatus.DUPLICATE_CHOICES -> {
                    MatchDecision.CONFLICT_MANUAL_REVIEW to best.answerResolution.reason
                }
                best.answerResolution.status == AnswerVerificationStatus.AMBIGUOUS_NEAR_DUPLICATE -> {
                    MatchDecision.CONFLICT_MANUAL_REVIEW to best.answerResolution.reason
                }
                best.answerResolution.status == AnswerVerificationStatus.LOGICAL_CONFLICT -> {
                    MatchDecision.BLOCK_NO_AUTO to best.answerResolution.reason
                }
                best.answerResolution.status == AnswerVerificationStatus.MISSING_CHOICE ||
                    best.answerResolution.status == AnswerVerificationStatus.NO_MATCH -> {
                    MatchDecision.BLOCK_NO_AUTO to best.answerResolution.reason
                }
                !best.item.isVerified && config.requireVerifiedForAuto -> {
                    MatchDecision.CONFIRM_REQUIRED to
                        "Matched (${best.stage.name}) but saved answer is not user-verified"
                }
                best.item.verificationStatus != "VERIFIED" && config.requireVerifiedForAuto -> {
                    MatchDecision.CONFIRM_REQUIRED to
                        "Matched (${best.stage.name}) with status ${best.item.verificationStatus} — verification required"
                }
                margin < config.minCandidateMargin && runnerUpDifferentAnswer != null -> {
                    flags.add("LOW_CANDIDATE_MARGIN")
                    MatchDecision.CONFIRM_REQUIRED to
                        "Competing candidate is too close (margin ${"%.2f".format(margin)}) — confirmation required"
                }
                (best.stage == MatchStage.EXACT_NORMALIZED || best.stage == MatchStage.FINGERPRINT) &&
                    best.score >= config.minAutoConfidence &&
                    best.answerResolution.status == AnswerVerificationStatus.UNIQUE_EXACT_MATCH &&
                    best.nodeIndex >= 0 -> {
                    MatchDecision.AUTO_SELECT to
                        "Verified exact/fingerprint match (${"%.0f".format(best.score * 100)}%) by unique answer content"
                }
                best.stage == MatchStage.FUZZY_LEXICAL &&
                    (best.answerResolution.status == AnswerVerificationStatus.UNIQUE_EXACT_MATCH ||
                        (config.allowFuzzyChoiceConfirmation &&
                            best.answerResolution.status == AnswerVerificationStatus.UNIQUE_FUZZY_MATCH)) -> {
                    MatchDecision.CONFIRM_REQUIRED to
                        "Lexical/OCR variation detected (${"%.0f".format(best.score * 100)}%) — verify before selecting"
                }
                best.stage == MatchStage.SEMANTIC_SIMILARITY -> {
                    // Semantic similarity must NEVER independently authorize automatic selection
                    MatchDecision.CONFIRM_REQUIRED to
                        "Semantic-only similarity (${"%.0f".format(best.score * 100)}%) — manual confirmation required"
                }
                else -> {
                    MatchDecision.BLOCK_NO_AUTO to
                        "Confidence insufficient for auto-selection (${"%.0f".format(best.score * 100)}%)"
                }
            }

            results.add(
                MatchResult(
                    questionId = best.item.id,
                    quizId = best.item.quizId,
                    normalizedSeenQuestion = seenNorm,
                    decision = decision,
                    stage = best.stage,
                    confidenceScore = best.score,
                    matchedNodeIndex = best.nodeIndex,
                    matchedAnswerContent = best.item.correctAnswerContent,
                    reason = reason,
                    marginToRunnerUp = margin,
                    answerStatus = best.answerResolution.status,
                    competingCandidates = summaries,
                    ambiguityFlags = flags.distinct(),
                    evidence = best.evidence
                )
            )
        }

        return results
    }

    private fun noMatch(normQuestion: String, reason: String) = MatchResult(
        questionId = null,
        quizId = null,
        normalizedSeenQuestion = normQuestion,
        decision = MatchDecision.NO_MATCH,
        stage = MatchStage.NO_MATCH,
        confidenceScore = 0.0,
        matchedNodeIndex = -1,
        matchedAnswerContent = null,
        reason = reason
    )

    private fun computeChoiceSetSimilarity(shownNorm: List<String>, savedNorm: List<String>): Double {
        if (shownNorm.size != savedNorm.size || shownNorm.isEmpty()) return 0.0
        val used = BooleanArray(savedNorm.size)
        var total = 0.0
        for (s in shownNorm) {
            var bestIdx = -1
            var bestSim = 0.0
            for (j in savedNorm.indices) {
                if (used[j]) continue
                if (TextNormalizer.hasLogicalConflict(s, savedNorm[j])) continue
                val sim = if (s == savedNorm[j]) 1.0 else combinedLexicalSimilarity(s, savedNorm[j])
                if (sim > bestSim) {
                    bestSim = sim
                    bestIdx = j
                }
            }
            if (bestIdx >= 0) {
                used[bestIdx] = true
                total += bestSim
            }
        }
        return total / shownNorm.size
    }

    /**
     * Combined deterministic lexical similarity combining:
     * - Dice bigram coefficient
     * - Levenshtein edit ratio
     * - Character 3-gram Jaccard
     * - Word bigram / token overlap
     */
    internal fun combinedLexicalSimilarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val dice = diceCoefficient(a, b)
        val lev = levenshteinRatio(a, b)
        val char3 = charNgramJaccard(a, b, 3)
        val wordOverlap = tokenOverlapRatio(a, b)
        val wordBigram = wordNgramOverlap(a, b, 2)
        val composite = 0.30 * dice + 0.30 * lev + 0.20 * char3 + 0.12 * wordOverlap + 0.08 * wordBigram
        return max(composite, min(dice, lev))
    }

    internal fun diceCoefficient(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.length < 2 || b.length < 2) return 0.0
        val countsB = HashMap<String, Int>(b.length)
        for (i in 0 until b.length - 1) {
            val bg = b.substring(i, i + 2)
            countsB[bg] = (countsB[bg] ?: 0) + 1
        }
        var matches = 0
        for (i in 0 until a.length - 1) {
            val bg = a.substring(i, i + 2)
            val c = countsB[bg] ?: 0
            if (c > 0) {
                matches++
                countsB[bg] = c - 1
            }
        }
        val total = (a.length - 1) + (b.length - 1)
        return if (total == 0) 0.0 else (2.0 * matches) / total
    }

    internal fun levenshteinRatio(a: String, b: String): Double {
        if (a == b) return 1.0
        val maxLen = max(a.length, b.length)
        if (maxLen == 0) return 1.0
        if (abs(a.length - b.length).toDouble() / maxLen > 0.65) {
            return 1.0 - (abs(a.length - b.length).toDouble() / maxLen)
        }
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            curr.copyInto(prev)
        }
        return 1.0 - (prev[b.length].toDouble() / maxLen)
    }

    internal fun charNgramJaccard(a: String, b: String, n: Int): Double {
        if (a == b) return 1.0
        if (a.length < n || b.length < n) return diceCoefficient(a, b)
        val setA = a.windowed(n).toSet()
        val setB = b.windowed(n).toSet()
        val inter = (setA intersect setB).size.toDouble()
        val union = (setA union setB).size.toDouble()
        return if (union == 0.0) 0.0 else inter / union
    }

    internal fun tokenOverlapRatio(a: String, b: String): Double {
        val tokensA = TextNormalizer.tokenizeNormalized(a).toSet()
        val tokensB = TextNormalizer.tokenizeNormalized(b).toSet()
        if (tokensA.isEmpty() || tokensB.isEmpty()) return 0.0
        val inter = (tokensA intersect tokensB).size.toDouble()
        return inter / max(tokensA.size, tokensB.size)
    }

    internal fun wordNgramOverlap(a: String, b: String, n: Int): Double {
        val tokensA = TextNormalizer.tokenizeNormalized(a)
        val tokensB = TextNormalizer.tokenizeNormalized(b)
        if (tokensA.size < n || tokensB.size < n) return tokenOverlapRatio(a, b)
        val ngramsA = tokensA.windowed(n).toSet()
        val ngramsB = tokensB.windowed(n).toSet()
        val inter = (ngramsA intersect ngramsB).size.toDouble()
        val union = (ngramsA union ngramsB).size.toDouble()
        return if (union == 0.0) 0.0 else inter / union
    }

    internal fun cosineTokenSimilarity(a: String, b: String): Double {
        val tokensA = TextNormalizer.tokenize(a)
        val tokensB = TextNormalizer.tokenize(b)
        if (tokensA.isEmpty() || tokensB.isEmpty()) return 0.0
        val freqA = tokensA.groupingBy { it }.eachCount()
        val freqB = tokensB.groupingBy { it }.eachCount()
        val vocab = freqA.keys union freqB.keys
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (w in vocab) {
            val va = (freqA[w] ?: 0).toDouble()
            val vb = (freqB[w] ?: 0).toDouble()
            dot += va * vb
            normA += va * va
            normB += vb * vb
        }
        return if (normA == 0.0 || normB == 0.0) 0.0 else dot / (sqrt(normA) * sqrt(normB))
    }

    internal fun jaccardTokenSimilarity(a: String, b: String): Double {
        val setA = TextNormalizer.tokenize(a).toSet()
        val setB = TextNormalizer.tokenize(b).toSet()
        if (setA.isEmpty() || setB.isEmpty()) return 0.0
        val intersection = (setA intersect setB).size.toDouble()
        val union = (setA union setB).size.toDouble()
        return if (union == 0.0) 0.0 else intersection / union
    }

    private data class PreparedCandidate(
        val item: SavedQuestionCandidate,
        val normQuestion: String,
        val stemFp: String,
        val signedNumbers: List<String>,
        val normChoicesSorted: List<String>,
        val normChoices: List<String>
    )

    private data class CandidateEval(
        val item: SavedQuestionCandidate,
        val stage: MatchStage,
        val score: Double,
        val nodeIndex: Int,
        val answerNorm: String,
        val answerResolution: AnswerResolution,
        val evidence: List<String>,
        val ambiguityFlags: List<String>
    )
}

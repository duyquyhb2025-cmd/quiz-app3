package com.quizkey.app.correction

import androidx.room.withTransaction
import com.quizkey.app.autoselect.AutoSelectState
import com.quizkey.app.database.CorrectionHistoryEntity
import com.quizkey.app.database.QuizDatabase
import com.quizkey.app.database.VerificationStatus
import com.quizkey.app.database.parseChoicesMap
import com.quizkey.app.database.toChoicesJson
import com.quizkey.app.matching.TextNormalizer

/**
 * Handles manual error correction and answer-key updates transactionally:
 * recalculates normalized text, SHA-256 full & stem fingerprints, choice mapping,
 * persists revision/correction history, and invalidates the automation cache.
 */
object CorrectionManager {

    suspend fun updateQuestionAnswer(
        db: QuizDatabase,
        questionId: Long,
        newQuestionText: String,
        newChoices: LinkedHashMap<String, String>,
        newCorrectLabel: String,
        markVerified: Boolean,
        newStatus: VerificationStatus = if (markVerified) VerificationStatus.VERIFIED else VerificationStatus.UNVERIFIED,
        reason: String = "Manual edit"
    ): Boolean {
        val trimmedQuestion = newQuestionText.trim()
        val cleanedChoices = linkedMapOf<String, String>()
        newChoices.forEach { (k, v) ->
            val label = k.trim().uppercase()
            val text = v.trim()
            if (label.isNotEmpty() && text.isNotEmpty()) {
                cleanedChoices[label] = text
            }
        }
        val effectiveLabel = newCorrectLabel.trim().uppercase()
        if (trimmedQuestion.isEmpty() || cleanedChoices.size < 2 || !cleanedChoices.containsKey(effectiveLabel)) {
            return false
        }

        val updatedOk = db.withTransaction {
            val existing = db.questionDao().getById(questionId) ?: return@withTransaction false
            val effectiveContent = cleanedChoices[effectiveLabel]!!
            val normQ = TextNormalizer.normalizeQuestion(trimmedQuestion)
            val stemFp = TextNormalizer.computeStemFingerprint(normQ)
            val fp = TextNormalizer.computeFingerprint(trimmedQuestion, cleanedChoices.values.toList())
            val nextRevision = existing.revision + 1
            val nextCorrectionCount = existing.correctionCount + 1
            val effectiveVerified = markVerified && newStatus == VerificationStatus.VERIFIED
            val now = System.currentTimeMillis()

            val updated = existing.copy(
                originalQuestion = trimmedQuestion,
                normalizedQuestion = normQ,
                choicesJson = cleanedChoices.toChoicesJson(),
                correctAnswerLabel = effectiveLabel,
                correctAnswerContent = effectiveContent,
                fingerprint = fp,
                stemFingerprint = stemFp,
                isVerified = effectiveVerified,
                verificationStatus = newStatus.name,
                revision = nextRevision,
                correctionCount = nextCorrectionCount,
                updatedAt = now
            )
            db.questionDao().update(updated)

            db.correctionHistoryDao().insert(
                CorrectionHistoryEntity(
                    questionId = existing.id,
                    previousQuestionText = existing.originalQuestion,
                    newQuestionText = trimmedQuestion,
                    previousAnswerLabel = existing.correctAnswerLabel,
                    previousAnswerContent = existing.correctAnswerContent,
                    newAnswerLabel = effectiveLabel,
                    newAnswerContent = effectiveContent,
                    previousStatus = existing.verificationStatus,
                    newStatus = newStatus.name,
                    reason = reason.ifBlank { "Manual edit" },
                    revision = nextRevision,
                    correctedAt = now
                )
            )

            db.quizDao().getQuizById(existing.quizId)?.let { quiz ->
                db.quizDao().update(quiz.copy(updatedAt = now))
            }
            true
        }

        if (updatedOk) {
            AutoSelectState.invalidateCache()
            AutoSelectState.resetSession()
        }
        return updatedOk
    }

    suspend fun setVerified(
        db: QuizDatabase,
        questionId: Long,
        verified: Boolean,
        reason: String = if (verified) "User verified answer" else "Marked unverified"
    ) {
        val status = if (verified) VerificationStatus.VERIFIED else VerificationStatus.UNVERIFIED
        updateVerificationStatus(db, questionId, status, reason)
    }

    suspend fun updateVerificationStatus(
        db: QuizDatabase,
        questionId: Long,
        status: VerificationStatus,
        reason: String = "Status changed to ${status.name}"
    ) {
        val updated = db.withTransaction {
            val existing = db.questionDao().getById(questionId) ?: return@withTransaction false
            if (existing.verificationStatus == status.name && existing.isVerified == (status == VerificationStatus.VERIFIED)) {
                return@withTransaction false
            }
            val now = System.currentTimeMillis()
            val nextRevision = existing.revision + 1
            val isVerified = status == VerificationStatus.VERIFIED
            db.questionDao().update(
                existing.copy(
                    isVerified = isVerified,
                    verificationStatus = status.name,
                    revision = nextRevision,
                    updatedAt = now
                )
            )
            db.correctionHistoryDao().insert(
                CorrectionHistoryEntity(
                    questionId = existing.id,
                    previousQuestionText = existing.originalQuestion,
                    newQuestionText = existing.originalQuestion,
                    previousAnswerLabel = existing.correctAnswerLabel,
                    previousAnswerContent = existing.correctAnswerContent,
                    newAnswerLabel = existing.correctAnswerLabel,
                    newAnswerContent = existing.correctAnswerContent,
                    previousStatus = existing.verificationStatus,
                    newStatus = status.name,
                    reason = reason,
                    revision = nextRevision,
                    correctedAt = now
                )
            )
            db.quizDao().getQuizById(existing.quizId)?.let { quiz ->
                db.quizDao().update(quiz.copy(updatedAt = now))
            }
            true
        }
        if (updated) {
            AutoSelectState.invalidateCache()
            AutoSelectState.resetSession()
        }
    }

    suspend fun quickCorrectByLabel(
        db: QuizDatabase,
        questionId: Long,
        correctLabel: String,
        reason: String = "Quick answer correction"
    ): Boolean {
        val existing = db.questionDao().getById(questionId) ?: return false
        val choices = existing.parseChoicesMap()
        if (!choices.containsKey(correctLabel.uppercase())) return false
        return updateQuestionAnswer(
            db = db,
            questionId = questionId,
            newQuestionText = existing.originalQuestion,
            newChoices = choices,
            newCorrectLabel = correctLabel,
            markVerified = true,
            newStatus = VerificationStatus.VERIFIED,
            reason = reason
        )
    }
}

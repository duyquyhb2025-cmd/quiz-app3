package com.quizkey.app.database

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class VerificationStatus {
    AI_PROPOSED,
    UNVERIFIED,
    VERIFIED,
    NEEDS_REVIEW,
    REJECTED;

    companion object {
        fun fromString(raw: String?, isVerifiedFallback: Boolean = false): VerificationStatus {
            return entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                ?: if (isVerifiedFallback) VERIFIED else UNVERIFIED
        }
    }
}

@Entity(tableName = "quizzes")
data class QuizEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val description: String = "",
    val autoSelectEnabled: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "questions",
    foreignKeys = [
        ForeignKey(
            entity = QuizEntity::class,
            parentColumns = ["id"],
            childColumns = ["quizId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["quizId"]),
        Index(value = ["fingerprint"], unique = false),
        Index(value = ["stemFingerprint"], unique = false),
        Index(value = ["normalizedQuestion"], unique = false)
    ]
)
data class QuestionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val quizId: Long,
    val questionNumber: Int = 0,
    val originalQuestion: String,
    val normalizedQuestion: String,
    val choicesJson: String,          // JSON object mapping original label ("A") -> choice text
    val correctAnswerLabel: String,   // Original label for display only (never used alone for matching)
    val correctAnswerContent: String, // Actual answer content used for matching
    val fingerprint: String,          // SHA-256 of normalized question + sorted normalized choices
    val stemFingerprint: String = "", // SHA-256 of normalized question stem only
    val aiExplanation: String = "",
    val aiConfidence: String = "medium",
    val isVerified: Boolean = false,  // Never auto-select unless user verifies
    val verificationStatus: String = if (isVerified) VerificationStatus.VERIFIED.name else VerificationStatus.UNVERIFIED.name,
    val confidenceMetadata: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val revision: Int = 1,
    val correctionCount: Int = 0
)

@Entity(
    tableName = "correction_history",
    foreignKeys = [
        ForeignKey(
            entity = QuestionEntity::class,
            parentColumns = ["id"],
            childColumns = ["questionId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["questionId"])]
)
data class CorrectionHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val questionId: Long,
    val previousQuestionText: String,
    val newQuestionText: String,
    val previousAnswerLabel: String,
    val previousAnswerContent: String,
    val newAnswerLabel: String,
    val newAnswerContent: String,
    val previousStatus: String,
    val newStatus: String,
    val reason: String = "",
    val revision: Int,
    val correctedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "selection_logs",
    indices = [
        Index(value = ["questionId"]),
        Index(value = ["quizId"])
    ]
)
data class SelectionLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val questionId: Long?,
    val quizId: Long? = null,
    val seenQuestion: String,
    val selectedAnswer: String?,
    val decision: String,
    val stage: String,
    val confidence: Double,
    val verificationResult: String = "",
    val notes: String = "",
    val timestamp: Long = System.currentTimeMillis()
)

data class QuizWithStats(
    val id: Long,
    val name: String,
    val description: String,
    val autoSelectEnabled: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
    val questionCount: Int,
    val verifiedCount: Int,
    val unverifiedCount: Int,
    val needsReviewCount: Int
)

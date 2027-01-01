package com.quizkey.app.database

import android.content.Context
import android.util.Log
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.quizkey.app.matching.SavedQuestionCandidate
import com.quizkey.app.matching.TextNormalizer
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

@Database(
    entities = [
        QuizEntity::class,
        QuestionEntity::class,
        CorrectionHistoryEntity::class,
        SelectionLogEntity::class
    ],
    version = 2,
    exportSchema = true
)
abstract class QuizDatabase : RoomDatabase() {
    abstract fun quizDao(): QuizDao
    abstract fun questionDao(): QuestionDao
    abstract fun correctionHistoryDao(): CorrectionHistoryDao
    abstract fun selectionLogDao(): SelectionLogDao

    companion object {
        @Volatile
        private var INSTANCE: QuizDatabase? = null

        /**
         * Non-destructive migration from actual repository schema v1 to v2.
         * Preserves all existing quizzes, questions, answers, and selection logs.
         */
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // 1. quizzes: add per-quiz auto-select permission
                db.execSQL("ALTER TABLE quizzes ADD COLUMN autoSelectEnabled INTEGER NOT NULL DEFAULT 1")

                // 2. questions: add stemFingerprint, verificationStatus, confidenceMetadata, createdAt, revision, correctionCount
                db.execSQL("ALTER TABLE questions ADD COLUMN stemFingerprint TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE questions ADD COLUMN verificationStatus TEXT NOT NULL DEFAULT 'UNVERIFIED'")
                db.execSQL("ALTER TABLE questions ADD COLUMN confidenceMetadata TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE questions ADD COLUMN createdAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE questions ADD COLUMN revision INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE questions ADD COLUMN correctionCount INTEGER NOT NULL DEFAULT 0")

                // Backfill verificationStatus and createdAt safely from existing columns
                db.execSQL(
                    """
                    UPDATE questions
                    SET verificationStatus = CASE WHEN isVerified = 1 THEN 'VERIFIED' ELSE 'UNVERIFIED' END,
                        createdAt = updatedAt
                    """.trimIndent()
                )

                // Backfill indexes on questions
                db.execSQL("CREATE INDEX IF NOT EXISTS index_questions_stemFingerprint ON questions(stemFingerprint)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_questions_normalizedQuestion ON questions(normalizedQuestion)")

                // 3. correction_history table with cascading foreign key
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS correction_history (
                        id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        questionId INTEGER NOT NULL,
                        previousQuestionText TEXT NOT NULL,
                        newQuestionText TEXT NOT NULL,
                        previousAnswerLabel TEXT NOT NULL,
                        previousAnswerContent TEXT NOT NULL,
                        newAnswerLabel TEXT NOT NULL,
                        newAnswerContent TEXT NOT NULL,
                        previousStatus TEXT NOT NULL,
                        newStatus TEXT NOT NULL,
                        reason TEXT NOT NULL,
                        revision INTEGER NOT NULL,
                        correctedAt INTEGER NOT NULL,
                        FOREIGN KEY(questionId) REFERENCES questions(id) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS index_correction_history_questionId ON correction_history(questionId)")

                // 4. selection_logs: add quizId, verificationResult, notes
                db.execSQL("ALTER TABLE selection_logs ADD COLUMN quizId INTEGER")
                db.execSQL("ALTER TABLE selection_logs ADD COLUMN verificationResult TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE selection_logs ADD COLUMN notes TEXT NOT NULL DEFAULT ''")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_selection_logs_quizId ON selection_logs(quizId)")
            }
        }

        fun getInstance(context: Context): QuizDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    QuizDatabase::class.java,
                    "quiz_key.db"
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}

fun QuestionEntity.parseChoicesMap(): LinkedHashMap<String, String> {
    val map = linkedMapOf<String, String>()
    runCatching {
        val obj = JSONObject(choicesJson)
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            map[k] = obj.optString(k)
        }
    }.onFailure { e ->
        Log.w("QuizDatabase", "Failed to parse choicesJson for question $id: ${e.message}")
    }
    return map
}

fun Map<String, String>.toChoicesJson(): String {
    val obj = JSONObject()
    for ((k, v) in this) obj.put(k, v)
    return obj.toString()
}

fun QuestionEntity.toMatcherCandidate(quizAutoSelectEnabled: Boolean = true): SavedQuestionCandidate {
    val normQ = normalizedQuestion.ifBlank { TextNormalizer.normalizeQuestion(originalQuestion) }
    val stemFp = stemFingerprint.ifBlank { TextNormalizer.computeStemFingerprint(normQ) }
    return SavedQuestionCandidate(
        id = id,
        quizId = quizId,
        originalQuestion = originalQuestion,
        normalizedQuestion = normQ,
        choices = parseChoicesMap().values.toList(),
        correctAnswerContent = correctAnswerContent,
        fingerprint = fingerprint,
        isVerified = isVerified,
        stemFingerprint = stemFp,
        verificationStatus = verificationStatus,
        autoSelectEnabled = quizAutoSelectEnabled
    )
}

data class StagedBackupQuiz(
    val name: String,
    val description: String,
    val autoSelectEnabled: Boolean,
    val createdAt: Long,
    val updatedAt: Long,
    val questions: List<StagedBackupQuestion>
)

data class StagedBackupQuestion(
    val questionNumber: Int,
    val originalQuestion: String,
    val normalizedQuestion: String,
    val choicesJson: String,
    val correctAnswerLabel: String,
    val correctAnswerContent: String,
    val fingerprint: String,
    val stemFingerprint: String,
    val aiExplanation: String,
    val aiConfidence: String,
    val isVerified: Boolean,
    val verificationStatus: String,
    val confidenceMetadata: String,
    val createdAt: Long,
    val updatedAt: Long,
    val revision: Int,
    val correctionCount: Int,
    val history: List<StagedCorrectionEntry>
)

data class StagedCorrectionEntry(
    val previousQuestionText: String,
    val newQuestionText: String,
    val previousAnswerLabel: String,
    val previousAnswerContent: String,
    val newAnswerLabel: String,
    val newAnswerContent: String,
    val previousStatus: String,
    val newStatus: String,
    val reason: String,
    val revision: Int,
    val correctedAt: Long
)

data class BackupValidationResult(
    val isValid: Boolean,
    val schemaVersion: Int = 0,
    val checksumVerified: Boolean = false,
    val stagedQuizzes: List<StagedBackupQuiz> = emptyList(),
    val errors: List<String> = emptyList(),
    val skippedDuplicates: Int = 0
)

data class BackupImportReport(
    val importedQuizzes: Int,
    val importedQuestions: Int,
    val skippedDuplicates: Int,
    val schemaVersion: Int,
    val checksumVerified: Boolean
)

/**
 * Exports and imports the local database as portable, checksummed JSON.
 *
 * Guarantees:
 * - Backward compatible with backup schema v1 and v2
 * - SHA-256 integrity checksum verification
 * - Full staging & validation BEFORE any database write
 * - Transactional import with automatic rollback on failure
 * - Duplicate fingerprint prevention inside each quiz
 */
object DatabaseBackupManager {

    const val CURRENT_BACKUP_VERSION = 2
    private const val MAX_SUPPORTED_VERSION = 2

    fun computePayloadChecksum(quizzesArrayJson: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(quizzesArrayJson.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * Pure validation & staging pass (safe to run without touching the database).
     */
    fun validateAndStage(rawJson: String): BackupValidationResult {
        if (rawJson.isBlank()) {
            return BackupValidationResult(isValid = false, errors = listOf("Backup payload is empty."))
        }

        val root = try {
            JSONObject(rawJson)
        } catch (e: Exception) {
            return BackupValidationResult(
                isValid = false,
                errors = listOf("Malformed JSON: ${e.message}")
            )
        }

        if (!root.has("version")) {
            return BackupValidationResult(isValid = false, errors = listOf("Missing required 'version' field."))
        }
        val version = root.optInt("version", -1)
        if (version < 1 || version > MAX_SUPPORTED_VERSION) {
            return BackupValidationResult(
                isValid = false,
                errors = listOf("Unsupported backup schema version: $version (supported: 1..$MAX_SUPPORTED_VERSION).")
            )
        }

        val quizzesArr = root.optJSONArray("quizzes")
            ?: return BackupValidationResult(
                isValid = false,
                schemaVersion = version,
                errors = listOf("Missing required 'quizzes' array.")
            )

        // Verify integrity checksum when present (v2 exports always include it)
        var checksumVerified = false
        val declaredChecksum = root.optString("checksum", "")
        if (declaredChecksum.isNotBlank()) {
            val computed = computePayloadChecksum(quizzesArr.toString())
            if (!computed.equals(declaredChecksum, ignoreCase = true)) {
                return BackupValidationResult(
                    isValid = false,
                    schemaVersion = version,
                    errors = listOf("Integrity checksum mismatch — backup file may be corrupted or modified.")
                )
            }
            checksumVerified = true
        }

        val staged = mutableListOf<StagedBackupQuiz>()
        val errors = mutableListOf<String>()
        var skippedDuplicates = 0

        for (i in 0 until quizzesArr.length()) {
            val qObj = quizzesArr.optJSONObject(i)
            if (qObj == null) {
                errors.add("Quiz entry at index $i is not a valid JSON object.")
                continue
            }
            val name = qObj.optString("name", "").trim()
            if (name.isEmpty()) {
                errors.add("Quiz entry at index $i is missing a non-empty 'name'.")
                continue
            }
            val questionsArr = qObj.optJSONArray("questions")
            if (questionsArr == null) {
                errors.add("Quiz '$name' is missing a 'questions' array.")
                continue
            }

            val seenFingerprints = mutableSetOf<String>()
            val stagedQuestions = mutableListOf<StagedBackupQuestion>()
            val now = System.currentTimeMillis()

            for (j in 0 until questionsArr.length()) {
                val item = questionsArr.optJSONObject(j)
                if (item == null) {
                    errors.add("Quiz '$name' question #$j is not a valid JSON object.")
                    continue
                }
                val originalQ = item.optString("originalQuestion", "").trim()
                if (originalQ.isEmpty()) {
                    errors.add("Quiz '$name' question #$j has empty 'originalQuestion'.")
                    continue
                }
                val choicesJson = item.optString("choicesJson", "")
                val choicesObj = try {
                    JSONObject(choicesJson)
                } catch (_: Exception) {
                    errors.add("Quiz '$name' question #$j has malformed 'choicesJson'.")
                    continue
                }
                val choicesMap = linkedMapOf<String, String>()
                val keys = choicesObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = choicesObj.optString(k, "").trim()
                    if (v.isNotEmpty()) choicesMap[k] = v
                }
                if (choicesMap.size < 2) {
                    errors.add("Quiz '$name' question #$j must contain at least 2 valid choices.")
                    continue
                }
                val correctAnswerContent = item.optString("correctAnswerContent", "").trim()
                if (correctAnswerContent.isEmpty()) {
                    errors.add("Quiz '$name' question #$j is missing 'correctAnswerContent'.")
                    continue
                }

                val normQ = item.optString("normalizedQuestion").ifBlank {
                    TextNormalizer.normalizeQuestion(originalQ)
                }
                val fp = item.optString("fingerprint").ifBlank {
                    TextNormalizer.computeFingerprint(originalQ, choicesMap.values.toList())
                }
                if (!seenFingerprints.add(fp)) {
                    skippedDuplicates++
                    continue
                }
                val stemFp = item.optString("stemFingerprint").ifBlank {
                    TextNormalizer.computeStemFingerprint(normQ)
                }
                val isVerified = item.optBoolean("isVerified", false)
                val status = VerificationStatus.fromString(
                    item.optString("verificationStatus", ""),
                    isVerifiedFallback = isVerified
                ).name

                val historyList = mutableListOf<StagedCorrectionEntry>()
                val histArr = item.optJSONArray("correctionHistory")
                if (histArr != null) {
                    for (h in 0 until histArr.length()) {
                        val hObj = histArr.optJSONObject(h) ?: continue
                        historyList.add(
                            StagedCorrectionEntry(
                                previousQuestionText = hObj.optString("previousQuestionText", ""),
                                newQuestionText = hObj.optString("newQuestionText", originalQ),
                                previousAnswerLabel = hObj.optString("previousAnswerLabel", ""),
                                previousAnswerContent = hObj.optString("previousAnswerContent", ""),
                                newAnswerLabel = hObj.optString("newAnswerLabel", ""),
                                newAnswerContent = hObj.optString("newAnswerContent", correctAnswerContent),
                                previousStatus = hObj.optString("previousStatus", ""),
                                newStatus = hObj.optString("newStatus", status),
                                reason = hObj.optString("reason", ""),
                                revision = hObj.optInt("revision", 1),
                                correctedAt = hObj.optLong("correctedAt", now)
                            )
                        )
                    }
                }

                stagedQuestions.add(
                    StagedBackupQuestion(
                        questionNumber = item.optInt("questionNumber", j + 1),
                        originalQuestion = originalQ,
                        normalizedQuestion = normQ,
                        choicesJson = choicesMap.toChoicesJson(),
                        correctAnswerLabel = item.optString("correctAnswerLabel", ""),
                        correctAnswerContent = correctAnswerContent,
                        fingerprint = fp,
                        stemFingerprint = stemFp,
                        aiExplanation = item.optString("aiExplanation", ""),
                        aiConfidence = item.optString("aiConfidence", "medium"),
                        isVerified = isVerified && status == VerificationStatus.VERIFIED.name,
                        verificationStatus = status,
                        confidenceMetadata = item.optString("confidenceMetadata", ""),
                        createdAt = item.optLong("createdAt", item.optLong("updatedAt", now)),
                        updatedAt = item.optLong("updatedAt", now),
                        revision = item.optInt("revision", 1).coerceAtLeast(1),
                        correctionCount = item.optInt("correctionCount", 0).coerceAtLeast(0),
                        history = historyList
                    )
                )
            }

            staged.add(
                StagedBackupQuiz(
                    name = name,
                    description = qObj.optString("description", ""),
                    autoSelectEnabled = qObj.optBoolean("autoSelectEnabled", true),
                    createdAt = qObj.optLong("createdAt", now),
                    updatedAt = qObj.optLong("updatedAt", now),
                    questions = stagedQuestions
                )
            )
        }

        if (errors.isNotEmpty()) {
            return BackupValidationResult(
                isValid = false,
                schemaVersion = version,
                checksumVerified = checksumVerified,
                errors = errors,
                skippedDuplicates = skippedDuplicates
            )
        }

        return BackupValidationResult(
            isValid = true,
            schemaVersion = version,
            checksumVerified = checksumVerified,
            stagedQuizzes = staged,
            skippedDuplicates = skippedDuplicates
        )
    }

    suspend fun exportToJson(db: QuizDatabase): String {
        val root = JSONObject()
        root.put("version", CURRENT_BACKUP_VERSION)
        root.put("exportedAt", System.currentTimeMillis())

        val quizzesArr = JSONArray()
        for (quiz in db.quizDao().getAllQuizzes()) {
            val qObj = JSONObject()
                .put("name", quiz.name)
                .put("description", quiz.description)
                .put("autoSelectEnabled", quiz.autoSelectEnabled)
                .put("createdAt", quiz.createdAt)
                .put("updatedAt", quiz.updatedAt)

            val questionsArr = JSONArray()
            for (item in db.questionDao().getQuestionsForQuiz(quiz.id)) {
                val histArr = JSONArray()
                for (h in db.correctionHistoryDao().getHistoryForQuestion(item.id)) {
                    histArr.put(
                        JSONObject()
                            .put("previousQuestionText", h.previousQuestionText)
                            .put("newQuestionText", h.newQuestionText)
                            .put("previousAnswerLabel", h.previousAnswerLabel)
                            .put("previousAnswerContent", h.previousAnswerContent)
                            .put("newAnswerLabel", h.newAnswerLabel)
                            .put("newAnswerContent", h.newAnswerContent)
                            .put("previousStatus", h.previousStatus)
                            .put("newStatus", h.newStatus)
                            .put("reason", h.reason)
                            .put("revision", h.revision)
                            .put("correctedAt", h.correctedAt)
                    )
                }
                questionsArr.put(
                    JSONObject()
                        .put("questionNumber", item.questionNumber)
                        .put("originalQuestion", item.originalQuestion)
                        .put("normalizedQuestion", item.normalizedQuestion)
                        .put("choicesJson", item.choicesJson)
                        .put("correctAnswerLabel", item.correctAnswerLabel)
                        .put("correctAnswerContent", item.correctAnswerContent)
                        .put("fingerprint", item.fingerprint)
                        .put("stemFingerprint", item.stemFingerprint)
                        .put("aiExplanation", item.aiExplanation)
                        .put("aiConfidence", item.aiConfidence)
                        .put("isVerified", item.isVerified)
                        .put("verificationStatus", item.verificationStatus)
                        .put("confidenceMetadata", item.confidenceMetadata)
                        .put("createdAt", item.createdAt)
                        .put("updatedAt", item.updatedAt)
                        .put("revision", item.revision)
                        .put("correctionCount", item.correctionCount)
                        .put("correctionHistory", histArr)
                )
            }
            qObj.put("questions", questionsArr)
            quizzesArr.put(qObj)
        }
        root.put("checksum", computePayloadChecksum(quizzesArr.toString()))
        root.put("quizzes", quizzesArr)
        return root.toString(2)
    }

    /**
     * Validates and stages the entire backup before writing anything, then imports
     * inside a single Room transaction so any failure rolls back completely.
     */
    suspend fun importFromJson(db: QuizDatabase, rawJson: String): BackupImportReport {
        val validation = validateAndStage(rawJson)
        if (!validation.isValid) {
            throw IllegalArgumentException(
                "Backup rejected: ${validation.errors.take(3).joinToString(" | ")}"
            )
        }

        var importedQuizzes = 0
        var importedQuestions = 0
        var skippedDuplicates = validation.skippedDuplicates

        db.withTransaction {
            for (stagedQuiz in validation.stagedQuizzes) {
                val existingQuiz = db.quizDao().findByName(stagedQuiz.name)
                val quizId = existingQuiz?.id ?: db.quizDao().insert(
                    QuizEntity(
                        name = stagedQuiz.name,
                        description = stagedQuiz.description,
                        autoSelectEnabled = stagedQuiz.autoSelectEnabled,
                        createdAt = stagedQuiz.createdAt,
                        updatedAt = System.currentTimeMillis()
                    )
                ).also { importedQuizzes++ }

                for (sq in stagedQuiz.questions) {
                    // Prevent exact duplicate fingerprint entries inside the same quiz
                    if (db.questionDao().findByQuizAndFingerprint(quizId, sq.fingerprint) != null) {
                        skippedDuplicates++
                        continue
                    }
                    val questionId = db.questionDao().insert(
                        QuestionEntity(
                            quizId = quizId,
                            questionNumber = sq.questionNumber,
                            originalQuestion = sq.originalQuestion,
                            normalizedQuestion = sq.normalizedQuestion,
                            choicesJson = sq.choicesJson,
                            correctAnswerLabel = sq.correctAnswerLabel,
                            correctAnswerContent = sq.correctAnswerContent,
                            fingerprint = sq.fingerprint,
                            stemFingerprint = sq.stemFingerprint,
                            aiExplanation = sq.aiExplanation,
                            aiConfidence = sq.aiConfidence,
                            isVerified = sq.isVerified,
                            verificationStatus = sq.verificationStatus,
                            confidenceMetadata = sq.confidenceMetadata,
                            createdAt = sq.createdAt,
                            updatedAt = sq.updatedAt,
                            revision = sq.revision,
                            correctionCount = sq.correctionCount
                        )
                    )
                    importedQuestions++

                    if (sq.history.isNotEmpty()) {
                        db.correctionHistoryDao().insertAll(
                            sq.history.map { h ->
                                CorrectionHistoryEntity(
                                    questionId = questionId,
                                    previousQuestionText = h.previousQuestionText,
                                    newQuestionText = h.newQuestionText,
                                    previousAnswerLabel = h.previousAnswerLabel,
                                    previousAnswerContent = h.previousAnswerContent,
                                    newAnswerLabel = h.newAnswerLabel,
                                    newAnswerContent = h.newAnswerContent,
                                    previousStatus = h.previousStatus,
                                    newStatus = h.newStatus,
                                    reason = h.reason,
                                    revision = h.revision,
                                    correctedAt = h.correctedAt
                                )
                            }
                        )
                    }
                }
            }
        }

        return BackupImportReport(
            importedQuizzes = importedQuizzes,
            importedQuestions = importedQuestions,
            skippedDuplicates = skippedDuplicates,
            schemaVersion = validation.schemaVersion,
            checksumVerified = validation.checksumVerified
        )
    }
}

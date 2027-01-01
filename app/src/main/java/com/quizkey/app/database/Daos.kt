package com.quizkey.app.database

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface QuizDao {
    @Query(
        """
        SELECT q.id, q.name, q.description, q.autoSelectEnabled, q.createdAt, q.updatedAt,
               COUNT(ques.id) AS questionCount,
               COALESCE(SUM(CASE WHEN ques.isVerified = 1 AND ques.verificationStatus = 'VERIFIED' THEN 1 ELSE 0 END), 0) AS verifiedCount,
               COALESCE(SUM(CASE WHEN ques.isVerified = 0 AND ques.verificationStatus IN ('UNVERIFIED', 'AI_PROPOSED') THEN 1 ELSE 0 END), 0) AS unverifiedCount,
               COALESCE(SUM(CASE WHEN ques.verificationStatus IN ('NEEDS_REVIEW', 'REJECTED') THEN 1 ELSE 0 END), 0) AS needsReviewCount
        FROM quizzes q
        LEFT JOIN questions ques ON q.id = ques.quizId
        GROUP BY q.id
        ORDER BY q.updatedAt DESC
        """
    )
    fun observeQuizzesWithStats(): Flow<List<QuizWithStats>>

    @Query("SELECT * FROM quizzes ORDER BY updatedAt DESC")
    suspend fun getAllQuizzes(): List<QuizEntity>

    @Query("SELECT * FROM quizzes WHERE id = :quizId LIMIT 1")
    suspend fun getQuizById(quizId: Long): QuizEntity?

    @Query("SELECT * FROM quizzes WHERE name = :name LIMIT 1")
    suspend fun findByName(name: String): QuizEntity?

    @Query("UPDATE quizzes SET autoSelectEnabled = :enabled, updatedAt = :updatedAt WHERE id = :quizId")
    suspend fun setAutoSelectEnabled(quizId: Long, enabled: Boolean, updatedAt: Long = System.currentTimeMillis())

    @Query("UPDATE quizzes SET name = :name, description = :description, updatedAt = :updatedAt WHERE id = :quizId")
    suspend fun updateMetadata(quizId: Long, name: String, description: String, updatedAt: Long = System.currentTimeMillis())

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(quiz: QuizEntity): Long

    @Update
    suspend fun update(quiz: QuizEntity)

    @Delete
    suspend fun delete(quiz: QuizEntity)

    @Query("DELETE FROM quizzes WHERE id = :quizId")
    suspend fun deleteById(quizId: Long)

    @Query("DELETE FROM quizzes")
    suspend fun deleteAll()
}

@Dao
interface QuestionDao {
    @Query("SELECT * FROM questions WHERE quizId = :quizId ORDER BY questionNumber ASC, id ASC")
    fun observeQuestionsForQuiz(quizId: Long): Flow<List<QuestionEntity>>

    @Query("SELECT * FROM questions WHERE quizId = :quizId ORDER BY questionNumber ASC, id ASC")
    suspend fun getQuestionsForQuiz(quizId: Long): List<QuestionEntity>

    @Query("SELECT * FROM questions ORDER BY updatedAt DESC")
    suspend fun getAllQuestions(): List<QuestionEntity>

    @Query(
        """
        SELECT ques.* FROM questions ques
        INNER JOIN quizzes q ON q.id = ques.quizId
        WHERE q.autoSelectEnabled = 1
        ORDER BY ques.updatedAt DESC
        """
    )
    suspend fun getQuestionsForAutoSelect(): List<QuestionEntity>

    @Query("SELECT * FROM questions WHERE fingerprint = :fingerprint")
    suspend fun findAllByFingerprint(fingerprint: String): List<QuestionEntity>

    @Query("SELECT * FROM questions WHERE fingerprint = :fingerprint LIMIT 1")
    suspend fun findByFingerprint(fingerprint: String): QuestionEntity?

    @Query("SELECT * FROM questions WHERE quizId = :quizId AND fingerprint = :fingerprint LIMIT 1")
    suspend fun findByQuizAndFingerprint(quizId: Long, fingerprint: String): QuestionEntity?

    @Query("SELECT * FROM questions WHERE stemFingerprint = :stemFingerprint")
    suspend fun findByStemFingerprint(stemFingerprint: String): List<QuestionEntity>

    @Query("SELECT * FROM questions WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): QuestionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(questions: List<QuestionEntity>): List<Long>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(question: QuestionEntity): Long

    @Update
    suspend fun update(question: QuestionEntity)

    @Delete
    suspend fun delete(question: QuestionEntity)

    @Query("DELETE FROM questions WHERE id = :questionId")
    suspend fun deleteById(questionId: Long)

    @Query("DELETE FROM questions")
    suspend fun deleteAll()
}

@Dao
interface CorrectionHistoryDao {
    @Query("SELECT * FROM correction_history WHERE questionId = :questionId ORDER BY correctedAt DESC, id DESC")
    fun observeHistoryForQuestion(questionId: Long): Flow<List<CorrectionHistoryEntity>>

    @Query("SELECT * FROM correction_history WHERE questionId = :questionId ORDER BY correctedAt DESC, id DESC")
    suspend fun getHistoryForQuestion(questionId: Long): List<CorrectionHistoryEntity>

    @Insert
    suspend fun insert(entry: CorrectionHistoryEntity): Long

    @Insert
    suspend fun insertAll(entries: List<CorrectionHistoryEntity>)

    @Query("DELETE FROM correction_history WHERE questionId = :questionId")
    suspend fun deleteForQuestion(questionId: Long)

    @Query("DELETE FROM correction_history")
    suspend fun deleteAll()
}

@Dao
interface SelectionLogDao {
    @Query("SELECT * FROM selection_logs ORDER BY timestamp DESC LIMIT 150")
    fun observeRecentLogs(): Flow<List<SelectionLogEntity>>

    @Insert
    suspend fun insert(log: SelectionLogEntity)

    @Query("DELETE FROM selection_logs WHERE quizId = :quizId")
    suspend fun deleteByQuizId(quizId: Long)

    @Query("DELETE FROM selection_logs")
    suspend fun deleteAll()
}

package com.quizkey.app.ui

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.withTransaction
import com.quizkey.app.ai.AiConfigStore
import com.quizkey.app.ai.AiSettings
import com.quizkey.app.ai.AiSolverEngine
import com.quizkey.app.autoselect.AutoSelectState
import com.quizkey.app.autoselect.AutomationMode
import com.quizkey.app.correction.CorrectionManager
import com.quizkey.app.database.CorrectionHistoryEntity
import com.quizkey.app.database.DatabaseBackupManager
import com.quizkey.app.database.QuestionEntity
import com.quizkey.app.database.QuizDatabase
import com.quizkey.app.database.QuizEntity
import com.quizkey.app.database.QuizWithStats
import com.quizkey.app.database.SelectionLogEntity
import com.quizkey.app.database.VerificationStatus
import com.quizkey.app.database.toChoicesJson
import com.quizkey.app.matching.ParsedQuestion
import com.quizkey.app.matching.QuestionMatcher
import com.quizkey.app.matching.ScannedQuestion
import com.quizkey.app.matching.TextNormalizer
import com.quizkey.app.ocr.OcrEngine
import com.quizkey.app.ocr.OcrExtractionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class DraftAnswerItem(
    val number: Int,
    val questionText: String,
    val choices: LinkedHashMap<String, String>,
    val answerLabel: String,
    val explanation: String,
    val confidence: String,
    val ambiguity: String = "",
    val status: VerificationStatus = VerificationStatus.UNVERIFIED,
    val isVerified: Boolean = false // Never treat AI predictions as verified automatically
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val db = QuizDatabase.getInstance(application)
    private var openQuizJob: Job? = null
    private var historyJob: Job? = null
    private var aiSolveJob: Job? = null

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    val quizzes: StateFlow<List<QuizWithStats>> = combine(
        db.quizDao().observeQuizzesWithStats(),
        _searchQuery
    ) { list, query ->
        if (query.isBlank()) list
        else list.filter {
            it.name.contains(query, ignoreCase = true) ||
                it.description.contains(query, ignoreCase = true)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val recentLogs: StateFlow<List<SelectionLogEntity>> = db.selectionLogDao()
        .observeRecentLogs()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _selectedQuizQuestions = MutableStateFlow<List<QuestionEntity>>(emptyList())
    val selectedQuizQuestions: StateFlow<List<QuestionEntity>> = _selectedQuizQuestions.asStateFlow()

    private val _selectedQuiz = MutableStateFlow<QuizEntity?>(null)
    val selectedQuiz: StateFlow<QuizEntity?> = _selectedQuiz.asStateFlow()

    private val _correctionHistory = MutableStateFlow<List<CorrectionHistoryEntity>>(emptyList())
    val correctionHistory: StateFlow<List<CorrectionHistoryEntity>> = _correctionHistory.asStateFlow()

    private val _draftQuizName = MutableStateFlow("")
    val draftQuizName: StateFlow<String> = _draftQuizName.asStateFlow()

    private val _scannedText = MutableStateFlow("")
    val scannedText: StateFlow<String> = _scannedText.asStateFlow()

    private val _lastOcrResult = MutableStateFlow<OcrExtractionResult?>(null)
    val lastOcrResult: StateFlow<OcrExtractionResult?> = _lastOcrResult.asStateFlow()

    private val _draftAnswers = MutableStateFlow<List<DraftAnswerItem>>(emptyList())
    val draftAnswers: StateFlow<List<DraftAnswerItem>> = _draftAnswers.asStateFlow()

    private val _aiSettings = MutableStateFlow(AiConfigStore.load(application))
    val aiSettings: StateFlow<AiSettings> = _aiSettings.asStateFlow()

    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val _isOnline = MutableStateFlow(checkConnectivity())
    val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    private val _backupJsonPreview = MutableStateFlow("")
    val backupJsonPreview: StateFlow<String> = _backupJsonPreview.asStateFlow()

    private val _lastBackupStatus = MutableStateFlow<String?>(null)
    val lastBackupStatus: StateFlow<String?> = _lastBackupStatus.asStateFlow()

    val autoSelectArmed: StateFlow<Boolean> = AutoSelectState.isArmedFlow
    val serviceConnected: StateFlow<Boolean> = AutoSelectState.serviceConnectedFlow
    val automationMode: StateFlow<AutomationMode> = AutoSelectState.modeFlow
    val verifiedOnly: StateFlow<Boolean> = AutoSelectState.verifiedOnlyFlow
    val automationStatus: StateFlow<String> = AutoSelectState.lastStatusFlow
    val cooldownMs: StateFlow<Long> = AutoSelectState.cooldownMsFlow

    fun clearStatus() { _statusMessage.value = null }
    fun reportMessage(msg: String) { _statusMessage.value = msg }
    fun setSearchQuery(q: String) { _searchQuery.value = q }
    fun setDraftQuizName(name: String) { _draftQuizName.value = name }
    fun setScannedText(text: String) { _scannedText.value = text }

    fun refreshConnectivity() {
        _isOnline.value = checkConnectivity()
    }

    private fun checkConnectivity(): Boolean {
        return runCatching {
            val cm = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }.getOrDefault(false)
    }

    fun appendScannedText(text: String) {
        if (text.isBlank()) return
        _scannedText.value = if (_scannedText.value.isBlank()) text.trim()
        else _scannedText.value.trimEnd() + "\n\n" + text.trim()
    }

    fun handleScreenshotOcrResult(result: OcrExtractionResult) {
        _lastOcrResult.value = result
        appendScannedText(result.text)
        val confText = result.averageConfidence?.let { " (avg conf ${(it * 100).toInt()}%)" } ?: ""
        _statusMessage.value = "Screenshot OCR complete$confText. Review text before solving."
    }

    fun toggleAutoSelect(enabled: Boolean) {
        AutoSelectState.isArmed = enabled
        AutoSelectState.resetSession()
        _statusMessage.value = if (enabled) {
            "Automation armed (${AutoSelectState.modeFlow.value.displayName})."
        } else {
            "Automation paused."
        }
    }

    fun updateAutomationSettings(
        mode: AutomationMode = AutoSelectState.modeFlow.value,
        verifiedOnly: Boolean = AutoSelectState.verifiedOnlyFlow.value,
        strictMatching: Boolean = AutoSelectState.getMatchingConfig().fuzzyQuestionThreshold >= 0.88,
        cooldownMs: Long = AutoSelectState.cooldownMsFlow.value
    ) {
        AutoSelectState.updateSettings(
            context = getApplication(),
            mode = mode,
            verifiedOnly = verifiedOnly,
            strictMatching = strictMatching,
            cooldownMs = cooldownMs
        )
        _statusMessage.value = "Automation settings updated (${mode.displayName})."
    }

    fun saveAiSettings(settings: AiSettings) {
        val validationError = if (settings.apiKey.isNotBlank()) AiConfigStore.validateSettings(settings) else null
        if (validationError != null) {
            _statusMessage.value = "Invalid AI settings: $validationError"
            return
        }
        AiConfigStore.save(getApplication(), settings)
        _aiSettings.value = settings
        val storageNote = if (AiConfigStore.isEncryptedStorageActive) "encrypted" else "private fallback (Keystore unavailable)"
        _statusMessage.value = "AI configuration saved ($storageNote)."
    }

    fun processImageUri(uri: Uri) {
        processMultipleImageUris(listOf(uri))
    }

    fun processMultipleImageUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _isBusy.value = true
            runCatching { OcrEngine.recognizeMultipleUris(getApplication(), uris) }
                .onSuccess { result ->
                    _lastOcrResult.value = result
                    appendScannedText(result.text)
                    val confPct = result.averageConfidence?.let { " · conf ${(it * 100).toInt()}%" } ?: ""
                    val ambigCount = result.ambiguousTokens.size
                    val ambigNote = if (ambigCount > 0) " · $ambigCount ambiguous token(s)" else ""
                    _statusMessage.value = "OCR extracted ${uris.size} page(s)$confPct$ambigNote. Review before solving."
                }
                .onFailure { e ->
                    _statusMessage.value = "OCR failed: ${e.message}"
                }
            _isBusy.value = false
        }
    }

    fun parseCurrentTextToDrafts() {
        val parsed = QuestionMatcher.parseQuizText(_scannedText.value)
        _draftAnswers.value = parsed.mapIndexed { idx, p -> p.toDraftItem(idx + 1) }
        _statusMessage.value = if (parsed.isEmpty()) {
            "No structured questions found. Use blank lines or numbered stems (1./Câu 1:) and A./B./C./D. choices."
        } else {
            "Parsed ${parsed.size} question(s). Verify answers before saving."
        }
    }

    fun getScannedPreviewQuestions(): List<ScannedQuestion> {
        val ocr = _lastOcrResult.value
        return QuestionMatcher.parseStructuredQuestions(
            rawText = _scannedText.value,
            ocrConfidence = ocr?.averageConfidence,
            lowConfidenceLines = ocr?.lowConfidenceLines.orEmpty(),
            ambiguousTokens = ocr?.ambiguousTokens.orEmpty()
        )
    }

    fun solveWithAi(onSuccess: () -> Unit = {}) {
        aiSolveJob?.cancel()
        aiSolveJob = viewModelScope.launch {
            _isBusy.value = true
            refreshConnectivity()
            try {
                // Preserve original OCR _scannedText intact; populate _draftAnswers from structured proposals
                val result = AiSolverEngine.solve(_scannedText.value, _aiSettings.value)
                result.onSuccess { resp ->
                    _draftAnswers.value = resp.proposals.map { p ->
                        DraftAnswerItem(
                            number = p.number,
                            questionText = p.questionText,
                            choices = LinkedHashMap(p.choices),
                            answerLabel = p.proposedAnswerLabel,
                            explanation = p.explanation,
                            confidence = p.confidence,
                            ambiguity = p.ambiguity,
                            status = p.status,
                            isVerified = false // AI predictions are NEVER auto-verified
                        )
                    }
                    val parserNote = if (resp.usedFallbackParser) " (text fallback)" else ""
                    _statusMessage.value = "AI proposed ${resp.proposals.size} unverified answers (${resp.modelUsed})$parserNote. Review before verifying."
                    onSuccess()
                }.onFailure { e ->
                    _statusMessage.value = "AI solve failed: ${e.message}"
                }
            } catch (_: CancellationException) {
                _statusMessage.value = "AI request cancelled."
            } finally {
                _isBusy.value = false
            }
        }
    }

    fun cancelAiSolve() {
        aiSolveJob?.cancel()
        aiSolveJob = null
        _isBusy.value = false
    }

    fun updateDraftChoiceLabel(index: Int, newLabel: String) {
        _draftAnswers.value = _draftAnswers.value.mapIndexed { i, item ->
            if (i == index) {
                val upper = newLabel.uppercase()
                if (item.choices.containsKey(upper)) {
                    item.copy(
                        answerLabel = upper,
                        status = VerificationStatus.VERIFIED,
                        isVerified = true,
                        ambiguity = ""
                    )
                } else item
            } else item
        }
    }

    fun updateDraftQuestionAndChoices(
        index: Int,
        newQuestionText: String,
        newChoices: LinkedHashMap<String, String>,
        newLabel: String,
        newStatus: VerificationStatus
    ) {
        _draftAnswers.value = _draftAnswers.value.mapIndexed { i, item ->
            if (i == index) {
                val effLabel = newLabel.uppercase().takeIf { newChoices.containsKey(it) }
                    ?: newChoices.keys.firstOrNull() ?: item.answerLabel
                item.copy(
                    questionText = newQuestionText.trim(),
                    choices = LinkedHashMap(newChoices),
                    answerLabel = effLabel,
                    status = newStatus,
                    isVerified = newStatus == VerificationStatus.VERIFIED
                )
            } else item
        }
    }

    fun toggleDraftVerified(index: Int, verified: Boolean) {
        _draftAnswers.value = _draftAnswers.value.mapIndexed { i, item ->
            if (i == index) {
                val newStatus = if (verified) VerificationStatus.VERIFIED else VerificationStatus.UNVERIFIED
                item.copy(isVerified = verified, status = newStatus)
            } else item
        }
    }

    fun setDraftStatus(index: Int, status: VerificationStatus) {
        _draftAnswers.value = _draftAnswers.value.mapIndexed { i, item ->
            if (i == index) {
                item.copy(
                    status = status,
                    isVerified = status == VerificationStatus.VERIFIED
                )
            } else item
        }
    }

    fun verifyAllDrafts() {
        _draftAnswers.value = _draftAnswers.value.map {
            if (it.choices.containsKey(it.answerLabel) && it.ambiguity.isBlank()) {
                it.copy(isVerified = true, status = VerificationStatus.VERIFIED)
            } else it
        }
    }

    fun saveDraftQuiz(onSaved: (Long) -> Unit = {}) {
        val name = _draftQuizName.value.trim().ifBlank { "Untitled Quiz" }
        val items = _draftAnswers.value
        if (items.isEmpty()) {
            _statusMessage.value = "Nothing to save. Extract or parse questions first."
            return
        }
        viewModelScope.launch {
            var savedCount = 0
            var verifiedCount = 0
            val savedQuizId = db.withTransaction {
                val now = System.currentTimeMillis()
                val quizId = db.quizDao().insert(QuizEntity(name = name, createdAt = now, updatedAt = now))
                val seenFps = mutableSetOf<String>()
                val entities = items.mapNotNull { item ->
                    val content = item.choices[item.answerLabel] ?: return@mapNotNull null
                    val fp = TextNormalizer.computeFingerprint(item.questionText, item.choices.values.toList())
                    if (!seenFps.add(fp)) return@mapNotNull null
                    val normQ = TextNormalizer.normalizeQuestion(item.questionText)
                    val isVerified = item.isVerified && item.status == VerificationStatus.VERIFIED
                    QuestionEntity(
                        quizId = quizId,
                        questionNumber = item.number,
                        originalQuestion = item.questionText.trim(),
                        normalizedQuestion = normQ,
                        choicesJson = item.choices.toChoicesJson(),
                        correctAnswerLabel = item.answerLabel,
                        correctAnswerContent = content.trim(),
                        fingerprint = fp,
                        stemFingerprint = TextNormalizer.computeStemFingerprint(normQ),
                        aiExplanation = item.explanation,
                        aiConfidence = item.confidence,
                        isVerified = isVerified,
                        verificationStatus = item.status.name,
                        confidenceMetadata = if (item.ambiguity.isNotBlank()) "ambiguity=${item.ambiguity}" else "source=draft",
                        createdAt = now,
                        updatedAt = now,
                        revision = 1,
                        correctionCount = 0
                    )
                }
                if (entities.isNotEmpty()) {
                    db.questionDao().insertAll(entities)
                    savedCount = entities.size
                    verifiedCount = entities.count { it.isVerified }
                }
                quizId
            }
            AutoSelectState.invalidateCache()
            AutoSelectState.resetSession()
            _statusMessage.value = "Saved '$name' ($savedCount questions, $verifiedCount verified)."
            onSaved(savedQuizId)
        }
    }

    fun openQuiz(quizId: Long) {
        // Cancel previous Flow collector to prevent cross-quiz state races
        openQuizJob?.cancel()
        openQuizJob = viewModelScope.launch {
            _selectedQuiz.value = db.quizDao().getQuizById(quizId)
            db.questionDao().observeQuestionsForQuiz(quizId).collect { list ->
                _selectedQuizQuestions.value = list
            }
        }
    }

    fun loadCorrectionHistory(questionId: Long) {
        historyJob?.cancel()
        historyJob = viewModelScope.launch {
            db.correctionHistoryDao().observeHistoryForQuestion(questionId).collect { list ->
                _correctionHistory.value = list
            }
        }
    }

    fun updateQuizMetadata(quizId: Long, name: String, description: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            db.quizDao().updateMetadata(quizId, trimmed, description.trim())
            if (_selectedQuiz.value?.id == quizId) {
                _selectedQuiz.value = db.quizDao().getQuizById(quizId)
            }
            _statusMessage.value = "Updated quiz '$trimmed'."
        }
    }

    fun setQuizAutoSelectEnabled(quizId: Long, enabled: Boolean) {
        viewModelScope.launch {
            db.quizDao().setAutoSelectEnabled(quizId, enabled)
            if (_selectedQuiz.value?.id == quizId) {
                _selectedQuiz.value = db.quizDao().getQuizById(quizId)
            }
            AutoSelectState.invalidateCache()
            AutoSelectState.resetSession()
            _statusMessage.value = if (enabled) "Auto-Select enabled for this quiz." else "Auto-Select disabled for this quiz."
        }
    }

    fun correctSavedAnswer(questionId: Long, newLabel: String) {
        viewModelScope.launch {
            val ok = CorrectionManager.quickCorrectByLabel(db, questionId, newLabel)
            _statusMessage.value = if (ok) {
                "Updated answer key to choice $newLabel and recorded revision."
            } else {
                "Could not update answer key."
            }
        }
    }

    fun updateSavedQuestion(
        questionId: Long,
        newQuestionText: String,
        newChoices: LinkedHashMap<String, String>,
        newLabel: String,
        newStatus: VerificationStatus,
        reason: String
    ) {
        viewModelScope.launch {
            val ok = CorrectionManager.updateQuestionAnswer(
                db = db,
                questionId = questionId,
                newQuestionText = newQuestionText,
                newChoices = newChoices,
                newCorrectLabel = newLabel,
                markVerified = newStatus == VerificationStatus.VERIFIED,
                newStatus = newStatus,
                reason = reason
            )
            _statusMessage.value = if (ok) {
                "Question updated, fingerprints recalculated, revision saved."
            } else {
                "Invalid edit: ensure non-empty question, at least 2 choices, and valid answer label."
            }
        }
    }

    fun setSavedVerified(questionId: Long, verified: Boolean) {
        viewModelScope.launch {
            CorrectionManager.setVerified(db, questionId, verified)
        }
    }

    fun setSavedStatus(questionId: Long, status: VerificationStatus) {
        viewModelScope.launch {
            CorrectionManager.updateVerificationStatus(db, questionId, status)
        }
    }

    fun deleteSavedQuestion(questionId: Long) {
        viewModelScope.launch {
            db.questionDao().deleteById(questionId)
            AutoSelectState.invalidateCache()
            AutoSelectState.resetSession()
            _statusMessage.value = "Deleted question."
        }
    }

    fun deleteQuiz(quizId: Long, onDone: () -> Unit = {}) {
        viewModelScope.launch {
            db.withTransaction {
                db.selectionLogDao().deleteByQuizId(quizId)
                db.quizDao().deleteById(quizId)
            }
            AutoSelectState.invalidateCache()
            AutoSelectState.resetSession()
            _statusMessage.value = "Quiz and all related answer records deleted."
            onDone()
        }
    }

    fun clearSelectionLogs() {
        viewModelScope.launch {
            db.selectionLogDao().deleteAll()
            _statusMessage.value = "Selection logs cleared."
        }
    }

    fun clearAllData() {
        viewModelScope.launch {
            db.withTransaction {
                db.correctionHistoryDao().deleteAll()
                db.questionDao().deleteAll()
                db.quizDao().deleteAll()
                db.selectionLogDao().deleteAll()
            }
            AutoSelectState.invalidateCache()
            AutoSelectState.resetSession()
            _backupJsonPreview.value = ""
            _lastBackupStatus.value = null
            _statusMessage.value = "All stored answer data cleared."
        }
    }

    fun exportBackupJson() {
        viewModelScope.launch {
            runCatching { DatabaseBackupManager.exportToJson(db) }
                .onSuccess { json ->
                    _backupJsonPreview.value = json
                    _lastBackupStatus.value = "Generated v${DatabaseBackupManager.CURRENT_BACKUP_VERSION} checksummed backup (${json.length} chars)."
                    _statusMessage.value = "Backup JSON generated locally (with SHA-256 checksum)."
                }
                .onFailure { e ->
                    _statusMessage.value = "Export failed: ${e.message}"
                }
        }
    }

    fun exportBackupToUri(uri: Uri) {
        viewModelScope.launch {
            runCatching {
                val json = DatabaseBackupManager.exportToJson(db)
                withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(json.toByteArray(Charsets.UTF_8))
                    } ?: error("Could not open output file.")
                }
                json
            }.onSuccess { json ->
                _backupJsonPreview.value = json
                _lastBackupStatus.value = "Saved backup file (${json.length} chars)."
                _statusMessage.value = "Backup exported to file successfully."
            }.onFailure { e ->
                _statusMessage.value = "File export failed: ${e.message}"
            }
        }
    }

    fun importBackupJson(rawJson: String) {
        viewModelScope.launch {
            runCatching { DatabaseBackupManager.importFromJson(db, rawJson) }
                .onSuccess { report ->
                    AutoSelectState.invalidateCache()
                    AutoSelectState.resetSession()
                    val checksumNote = if (report.checksumVerified) "checksum OK" else "no checksum (v${report.schemaVersion})"
                    val dupNote = if (report.skippedDuplicates > 0) ", ${report.skippedDuplicates} duplicates skipped" else ""
                    val msg = "Restored ${report.importedQuestions} question(s) across ${report.importedQuizzes} new quiz(zes) ($checksumNote$dupNote)."
                    _lastBackupStatus.value = msg
                    _statusMessage.value = msg
                }
                .onFailure { e ->
                    val msg = "Import rejected (existing data preserved): ${e.message}"
                    _lastBackupStatus.value = msg
                    _statusMessage.value = msg
                }
        }
    }

    fun importBackupFromUri(uri: Uri) {
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    getApplication<Application>().contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
                        it.readText()
                    } ?: error("Could not read backup file.")
                }
            }.onSuccess { rawJson ->
                importBackupJson(rawJson)
            }.onFailure { e ->
                _statusMessage.value = "Could not open backup file: ${e.message}"
            }
        }
    }

    private fun ParsedQuestion.toDraftItem(fallbackNum: Int): DraftAnswerItem {
        val label = answerLabel?.takeIf { choices.containsKey(it) } ?: choices.keys.firstOrNull() ?: "A"
        val status = if (ambiguity != null || answerLabel == null) {
            VerificationStatus.NEEDS_REVIEW
        } else {
            VerificationStatus.UNVERIFIED
        }
        return DraftAnswerItem(
            number = number ?: fallbackNum,
            questionText = questionText,
            choices = LinkedHashMap(choices),
            answerLabel = label,
            explanation = explanation ?: "",
            confidence = confidence ?: "medium",
            ambiguity = ambiguity ?: "",
            status = status,
            isVerified = false
        )
    }
}

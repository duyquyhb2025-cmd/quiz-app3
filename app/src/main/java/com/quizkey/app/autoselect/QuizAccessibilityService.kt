package com.quizkey.app.autoselect

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.quizkey.app.database.QuizDatabase
import com.quizkey.app.database.SelectionLogEntity
import com.quizkey.app.database.toMatcherCandidate
import com.quizkey.app.matching.MatchDecision
import com.quizkey.app.matching.MatchingConfig
import com.quizkey.app.matching.QuestionMatcher
import com.quizkey.app.matching.SavedQuestionCandidate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class AutomationMode(val displayName: String, val description: String) {
    OFF("Off", "Automation disabled"),
    DRY_RUN("Dry Run", "Matches & logs only — never clicks anything"),
    CONFIRM_BEFORE_SELECT("Confirm Only", "Alerts with matched answer — user taps manually"),
    AUTO_SELECT("Auto-Select", "Selects verified exact/fingerprint content matches only")
}

/**
 * Shared reactive runtime state & settings for user-authorized automation.
 * Always defaults to disarmed (isArmed = false) on cold start.
 */
object AutoSelectState {
    private const val PREFS_NAME = "quiz_key_automation_prefs"
    private const val KEY_MODE = "mode"
    private const val KEY_VERIFIED_ONLY = "verified_only"
    private const val KEY_COOLDOWN_MS = "cooldown_ms"
    private const val KEY_STRICT_MODE = "strict_matching"

    private val _isArmed = MutableStateFlow(false)
    val isArmedFlow: StateFlow<Boolean> = _isArmed.asStateFlow()

    private val _serviceConnected = MutableStateFlow(false)
    val serviceConnectedFlow: StateFlow<Boolean> = _serviceConnected.asStateFlow()

    private val _mode = MutableStateFlow(AutomationMode.DRY_RUN)
    val modeFlow: StateFlow<AutomationMode> = _mode.asStateFlow()

    private val _verifiedOnly = MutableStateFlow(true)
    val verifiedOnlyFlow: StateFlow<Boolean> = _verifiedOnly.asStateFlow()

    private val _strictMatching = MutableStateFlow(true)
    val strictMatchingFlow: StateFlow<Boolean> = _strictMatching.asStateFlow()

    private val _cooldownMs = MutableStateFlow(600L)
    val cooldownMsFlow: StateFlow<Long> = _cooldownMs.asStateFlow()

    private val _lastStatus = MutableStateFlow("Idle")
    val lastStatusFlow: StateFlow<String> = _lastStatus.asStateFlow()

    var isArmed: Boolean
        get() = _isArmed.value
        set(value) {
            _isArmed.value = value
            _lastStatus.value = if (value) "Armed (${_mode.value.displayName})" else "Paused"
        }

    var serviceConnected: Boolean
        get() = _serviceConnected.value
        set(value) {
            _serviceConnected.value = value
            if (!value) {
                _isArmed.value = false
                _lastStatus.value = "Service disconnected"
            } else {
                _lastStatus.value = if (_isArmed.value) "Armed (${_mode.value.displayName})" else "Connected (Paused)"
            }
        }

    var autoTapVerifiedOnly: Boolean
        get() = _verifiedOnly.value
        set(value) { _verifiedOnly.value = value }

    val cacheVersion = AtomicLong(1L)

    private val selectedQuestionTimestamps = mutableMapOf<String, Long>()
    private const val DUPLICATE_WINDOW_MS = 10_000L

    fun loadPrefs(context: Context) {
        val p = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedMode = runCatching {
            AutomationMode.valueOf(p.getString(KEY_MODE, AutomationMode.DRY_RUN.name) ?: AutomationMode.DRY_RUN.name)
        }.getOrDefault(AutomationMode.DRY_RUN)
        _mode.value = savedMode
        _verifiedOnly.value = p.getBoolean(KEY_VERIFIED_ONLY, true)
        _strictMatching.value = p.getBoolean(KEY_STRICT_MODE, true)
        _cooldownMs.value = p.getLong(KEY_COOLDOWN_MS, 600L).coerceIn(300L, 5_000L)
    }

    fun updateSettings(
        context: Context,
        mode: AutomationMode = _mode.value,
        verifiedOnly: Boolean = _verifiedOnly.value,
        strictMatching: Boolean = _strictMatching.value,
        cooldownMs: Long = _cooldownMs.value
    ) {
        val clampedCooldown = cooldownMs.coerceIn(300L, 5_000L)
        _mode.value = mode
        _verifiedOnly.value = verifiedOnly
        _strictMatching.value = strictMatching
        _cooldownMs.value = clampedCooldown
        if (mode == AutomationMode.OFF) {
            _isArmed.value = false
        }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_MODE, mode.name)
            .putBoolean(KEY_VERIFIED_ONLY, verifiedOnly)
            .putBoolean(KEY_STRICT_MODE, strictMatching)
            .putLong(KEY_COOLDOWN_MS, clampedCooldown)
            .apply()
        _lastStatus.value = if (_isArmed.value) "Armed (${mode.displayName})" else "Paused (${mode.displayName})"
        resetSession()
    }

    fun updateStatus(status: String) {
        _lastStatus.value = status
    }

    fun getMatchingConfig(): MatchingConfig {
        val base = if (_strictMatching.value) MatchingConfig.STRICT else MatchingConfig.BALANCED
        return base.copy(requireVerifiedForAuto = _verifiedOnly.value)
    }

    fun canHandleNow(key: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        synchronized(selectedQuestionTimestamps) {
            val last = selectedQuestionTimestamps[key]
            if (last != null && (nowMs - last) < DUPLICATE_WINDOW_MS) {
                false
            } else {
                selectedQuestionTimestamps[key] = nowMs
                true
            }
        }

    fun markHandled(key: String): Boolean = canHandleNow(key)

    fun invalidateCache() {
        cacheVersion.incrementAndGet()
    }

    fun resetSession() = synchronized(selectedQuestionTimestamps) {
        selectedQuestionTimestamps.clear()
    }

    /**
     * Prevents automation from ever clicking assessment submission buttons.
     */
    fun isSubmitActionText(text: String): Boolean {
        val lower = text.trim().lowercase()
        val forbidden = listOf(
            "submit", "nộp bài", "finish attempt", "finish quiz", "complete test",
            "complete quiz", "kết thúc", "gửi bài", "end exam", "turn in"
        )
        return forbidden.any { lower == it || lower.contains(it) }
    }
}

/**
 * Coordinate-independent AccessibilityService enforcing:
 *   DETECT -> EXTRACT -> MATCH -> VERIFY -> RESOLVE OPTION -> SELECT -> CONFIRM RESULT
 *
 * Key safety guarantees:
 * - Only runs when explicitly armed by the user AND mode != OFF
 * - Respects per-quiz autoSelectEnabled permissions
 * - Uses memory-cached question bank invalidated on DB/correction changes
 * - Prevents overlapping scans and duplicate clicks
 * - Never interacts with editable/password inputs or submit buttons
 * - Verifies post-click selection state via node.refresh()
 */
class QuizAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isScanning = AtomicBoolean(false)
    private var lastScanTimeMs = 0L

    @Volatile
    private var cachedCandidates: List<SavedQuestionCandidate> = emptyList()

    @Volatile
    private var loadedCacheVersion: Long = -1L

    override fun onServiceConnected() {
        super.onServiceConnected()
        AutoSelectState.loadPrefs(applicationContext)
        AutoSelectState.serviceConnected = true
    }

    override fun onUnbind(intent: Intent?): Boolean {
        AutoSelectState.serviceConnected = false
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {
        AutoSelectState.updateStatus("Interrupted")
    }

    override fun onDestroy() {
        AutoSelectState.serviceConnected = false
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val mode = AutoSelectState.modeFlow.value
        if (!AutoSelectState.isArmed || mode == AutomationMode.OFF) return

        val now = System.currentTimeMillis()
        val cooldown = AutoSelectState.cooldownMsFlow.value
        if (now - lastScanTimeMs < cooldown) return
        if (!isScanning.compareAndSet(false, true)) return
        lastScanTimeMs = now

        val root = rootInActiveWindow
        if (root == null || root.packageName?.toString() == packageName) {
            isScanning.set(false)
            return
        }

        val collected = mutableListOf<Pair<String, AccessibilityNodeInfo>>()
        collectVisibleNodes(root, collected, depth = 0)
        if (collected.isEmpty()) {
            isScanning.set(false)
            return
        }

        val texts = collected.map { it.first }
        serviceScope.launch {
            try {
                val db = QuizDatabase.getInstance(applicationContext)
                val saved = getCachedCandidates(db)
                if (saved.isEmpty()) return@launch

                val config = AutoSelectState.getMatchingConfig()
                val matches = QuestionMatcher.matchScreenNodes(texts, saved, config)

                for (hit in matches) {
                    val sessionKey = "${hit.questionId ?: hit.normalizedSeenQuestion}::${hit.normalizedSeenQuestion}"
                    if (!AutoSelectState.canHandleNow(sessionKey)) continue

                    var selectedAnswer: String? = null
                    var verificationResult = "NOT_CLICKED"
                    var notes = hit.reason

                    val targetNode = collected.getOrNull(hit.matchedNodeIndex)?.second
                    val targetLabel = texts.getOrNull(hit.matchedNodeIndex).orEmpty()

                    when {
                        mode == AutomationMode.DRY_RUN -> {
                            verificationResult = "DRY_RUN_MATCH"
                            notes = "Dry-run only: ${hit.reason}"
                        }
                        mode == AutomationMode.CONFIRM_BEFORE_SELECT -> {
                            verificationResult = "CONFIRM_PENDING"
                        }
                        hit.decision == MatchDecision.AUTO_SELECT &&
                            AutoSelectState.isSubmitActionText(targetLabel) -> {
                            verificationResult = "BLOCKED_SUBMIT_GUARD"
                            notes = "Blocked by assessment submit-button safety guard"
                        }
                        hit.decision == MatchDecision.AUTO_SELECT && targetNode != null -> {
                            // Perform click on main thread and verify actual UI state afterwards
                            val clickOutcome = withContext(Dispatchers.Main) {
                                clickAndVerify(targetNode)
                            }
                            verificationResult = clickOutcome.first
                            if (clickOutcome.second) {
                                selectedAnswer = hit.matchedAnswerContent
                            }
                            notes = "${clickOutcome.third} | ${hit.reason}"
                        }
                        hit.decision == MatchDecision.CONFLICT_MANUAL_REVIEW -> {
                            verificationResult = "CONFLICT"
                        }
                        hit.decision == MatchDecision.CONFIRM_REQUIRED -> {
                            verificationResult = "CONFIRM_REQUIRED"
                        }
                        else -> {
                            verificationResult = "BLOCKED"
                        }
                    }

                    db.selectionLogDao().insert(
                        SelectionLogEntity(
                            questionId = hit.questionId,
                            quizId = hit.quizId,
                            seenQuestion = hit.normalizedSeenQuestion,
                            selectedAnswer = selectedAnswer,
                            decision = hit.decision.name,
                            stage = hit.stage.name,
                            confidence = hit.confidenceScore,
                            verificationResult = verificationResult,
                            notes = notes.take(300)
                        )
                    )

                    val userMsg = when (verificationResult) {
                        "VERIFIED_SELECTED" -> "Selected & verified: ${hit.matchedAnswerContent}"
                        "ALREADY_SELECTED" -> "Already selected: ${hit.matchedAnswerContent}"
                        "UNVERIFIED_AFTER_CLICK" -> "Tapped (state unverified): ${hit.matchedAnswerContent}"
                        "CLICK_FAILED" -> "Selection failed — please tap manually"
                        "DRY_RUN_MATCH" -> "[Dry Run] ${hit.decision.name}: ${hit.matchedAnswerContent ?: "none"}"
                        "CONFIRM_PENDING", "CONFIRM_REQUIRED" -> "Confirm match: ${hit.matchedAnswerContent}"
                        "BLOCKED_SUBMIT_GUARD" -> "Blocked unsafe submit interaction"
                        "CONFLICT" -> "Conflict detected — manual review required"
                        else -> "Blocked (${hit.decision.name}) — manual review"
                    }
                    AutoSelectState.updateStatus(userMsg)
                    mainHandler.post {
                        Toast.makeText(applicationContext, userMsg, Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                AutoSelectState.updateStatus("Scan error: ${e.message}")
            } finally {
                isScanning.set(false)
            }
        }
    }

    private suspend fun getCachedCandidates(db: QuizDatabase): List<SavedQuestionCandidate> {
        val targetVersion = AutoSelectState.cacheVersion.get()
        if (loadedCacheVersion != targetVersion) {
            val fresh = db.questionDao().getQuestionsForAutoSelect().map {
                it.toMatcherCandidate(quizAutoSelectEnabled = true)
            }
            cachedCandidates = fresh
            loadedCacheVersion = targetVersion
        }
        return cachedCandidates
    }

    private fun collectVisibleNodes(
        node: AccessibilityNodeInfo,
        out: MutableList<Pair<String, AccessibilityNodeInfo>>,
        depth: Int
    ) {
        if (depth > MAX_TREE_DEPTH || out.size >= MAX_COLLECTED_NODES) return
        if (node.isPassword || node.isEditable) return

        val label = (node.text ?: node.contentDescription)?.toString()?.trim()
        if (node.isVisibleToUser && !label.isNullOrEmpty()) {
            out.add(label to node)
        }
        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (out.size >= MAX_COLLECTED_NODES) break
            val child = node.getChild(i) ?: continue
            collectVisibleNodes(child, out, depth + 1)
        }
    }

    private suspend fun clickAndVerify(node: AccessibilityNodeInfo): Triple<String, Boolean, String> {
        if (!node.refresh()) {
            return Triple("CLICK_FAILED", false, "Target UI node became stale before click")
        }
        var current: AccessibilityNodeInfo? = node
        var hops = 0
        while (current != null && !current.isClickable && !current.isCheckable && hops < 5) {
            current = current.parent
            hops++
        }
        val clickable = current ?: return Triple("CLICK_FAILED", false, "No clickable parent found")
        if (!clickable.isEnabled) {
            return Triple("CLICK_FAILED", false, "Target choice is currently disabled")
        }
        // Never re-tap an already selected radio/checkbox to avoid accidentally unchecking it
        if (clickable.isChecked || clickable.isSelected) {
            return Triple("ALREADY_SELECTED", true, "Choice was already selected")
        }

        val clicked = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (!clicked) {
            return Triple("CLICK_FAILED", false, "Accessibility ACTION_CLICK returned false")
        }

        // Wait briefly for UI framework to update selection state, then verify
        delay(120L)
        clickable.refresh()
        node.refresh()
        val verified = clickable.isChecked || clickable.isSelected || node.isChecked || node.isSelected
        return if (verified) {
            Triple("VERIFIED_SELECTED", true, "Click confirmed via checked/selected state")
        } else {
            Triple("UNVERIFIED_AFTER_CLICK", false, "Click dispatched but UI did not expose checked/selected state")
        }
    }

    companion object {
        private const val MAX_TREE_DEPTH = 40
        private const val MAX_COLLECTED_NODES = 600
    }
}

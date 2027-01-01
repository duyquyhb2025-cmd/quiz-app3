package com.quizkey.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.quizkey.app.database.CorrectionHistoryEntity
import com.quizkey.app.database.QuestionEntity
import com.quizkey.app.database.VerificationStatus
import com.quizkey.app.database.parseChoicesMap
import com.quizkey.app.matching.TextNormalizer
import com.quizkey.app.ui.MainViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun QuizDetailsScreen(
    quizId: Long,
    vm: MainViewModel,
    onBack: () -> Unit
) {
    LaunchedEffect(quizId) { vm.openQuiz(quizId) }
    val quiz by vm.selectedQuiz.collectAsState()
    val questions by vm.selectedQuizQuestions.collectAsState()
    val history by vm.correctionHistory.collectAsState()

    var filterText by remember { mutableStateOf("") }
    var editingQuestion by remember { mutableStateOf<QuestionEntity?>(null) }
    var historyQuestion by remember { mutableStateOf<QuestionEntity?>(null) }
    var showDeleteQuizConfirm by remember { mutableStateOf(false) }

    val filtered = remember(questions, filterText) {
        if (filterText.isBlank()) questions
        else questions.filter {
            it.originalQuestion.contains(filterText, ignoreCase = true) ||
                it.correctAnswerContent.contains(filterText, ignoreCase = true)
        }
    }

    if (showDeleteQuizConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteQuizConfirm = false },
            title = { Text("Delete this quiz?") },
            text = { Text("All ${questions.size} questions and revision history will be permanently removed.") },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteQuizConfirm = false
                    vm.deleteQuiz(quizId, onDone = onBack)
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { showDeleteQuizConfirm = false }) { Text("Cancel") } }
        )
    }

    editingQuestion?.let { q ->
        SavedQuestionEditDialog(
            question = q,
            onDismiss = { editingQuestion = null },
            onSave = { newText, newChoices, newLabel, newStatus, reason ->
                vm.updateSavedQuestion(q.id, newText, newChoices, newLabel, newStatus, reason)
                editingQuestion = null
            }
        )
    }

    historyQuestion?.let { q ->
        LaunchedEffect(q.id) { vm.loadCorrectionHistory(q.id) }
        CorrectionHistoryDialog(
            question = q,
            history = history,
            onDismiss = { historyQuestion = null }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onBack) { Text("< Back") }
            TextButton(onClick = { showDeleteQuizConfirm = true }) { Text("Delete Quiz") }
        }

        Text(quiz?.name ?: "Quiz Details", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                "${questions.size} questions · ${questions.count { it.isVerified }} verified",
                style = MaterialTheme.typography.bodySmall
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Auto-Select", style = MaterialTheme.typography.labelSmall)
                Switch(
                    checked = quiz?.autoSelectEnabled ?: true,
                    onCheckedChange = { vm.setQuizAutoSelectEnabled(quizId, it) }
                )
            }
        }

        OutlinedTextField(
            value = filterText,
            onValueChange = { filterText = it },
            label = { Text("Filter questions or answers") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            items(filtered, key = { it.id }) { q ->
                val choices = q.parseChoicesMap()
                val targetNorm = TextNormalizer.normalizeChoice(q.correctAnswerContent)
                val matchingCount = choices.values.count { TextNormalizer.normalizeChoice(it) == targetNorm }

                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "Q${q.questionNumber} · ${q.verificationStatus} · rev ${q.revision} · FP ${q.fingerprint.take(8)}",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(if (q.isVerified) "Verified" else "Unverified", style = MaterialTheme.typography.labelSmall)
                                Checkbox(
                                    checked = q.isVerified,
                                    onCheckedChange = { vm.setSavedVerified(q.id, it) }
                                )
                            }
                        }

                        if (matchingCount > 1) {
                            Text(
                                "Warning: $matchingCount choices have identical text — auto-select will block this question until clarified.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }

                        Text(q.originalQuestion, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Saved answer content: ${q.correctAnswerContent}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )

                        choices.entries.forEach { (label, text) ->
                            val isSelected = if (matchingCount == 1) {
                                TextNormalizer.normalizeChoice(text) == targetNorm
                            } else {
                                label.equals(q.correctAnswerLabel, ignoreCase = true)
                            }
                            FilterChip(
                                selected = isSelected,
                                onClick = { vm.correctSavedAnswer(q.id, label) },
                                label = { Text("$label. $text") },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { editingQuestion = q }) { Text("Edit") }
                            OutlinedButton(onClick = { historyQuestion = q }) { Text("History (${q.correctionCount})") }
                            TextButton(onClick = { vm.deleteSavedQuestion(q.id) }) { Text("Delete") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SavedQuestionEditDialog(
    question: QuestionEntity,
    onDismiss: () -> Unit,
    onSave: (String, LinkedHashMap<String, String>, String, VerificationStatus, String) -> Unit
) {
    val origChoices = remember(question.id) { question.parseChoicesMap() }
    var qText by remember(question.id) { mutableStateOf(question.originalQuestion) }
    var selectedLabel by remember(question.id) {
        mutableStateOf(question.correctAnswerLabel.ifBlank { origChoices.keys.firstOrNull() ?: "A" })
    }
    var status by remember(question.id) {
        mutableStateOf(VerificationStatus.fromString(question.verificationStatus, question.isVerified))
    }
    var reason by remember(question.id) { mutableStateOf("") }
    val editedChoices = remember(question.id) { mutableStateMapOf<String, String>().apply { putAll(origChoices) } }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit Question Q${question.questionNumber}") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = qText,
                    onValueChange = { qText = it },
                    label = { Text("Question Stem") },
                    modifier = Modifier.fillMaxWidth()
                )
                origChoices.keys.forEach { label ->
                    OutlinedTextField(
                        value = editedChoices[label] ?: "",
                        onValueChange = { editedChoices[label] = it },
                        label = { Text("Choice $label") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Text("Correct Answer Label", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    origChoices.keys.forEach { label ->
                        FilterChip(
                            selected = selectedLabel == label,
                            onClick = { selectedLabel = label },
                            label = { Text(label) }
                        )
                    }
                }
                Text("Verification Status", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        VerificationStatus.VERIFIED,
                        VerificationStatus.UNVERIFIED,
                        VerificationStatus.NEEDS_REVIEW
                    ).forEach { st ->
                        FilterChip(
                            selected = status == st,
                            onClick = { status = st },
                            label = { Text(st.name.take(8)) }
                        )
                    }
                }
                OutlinedTextField(
                    value = reason,
                    onValueChange = { reason = it },
                    label = { Text("Correction reason (optional)") },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(onClick = {
                val map = LinkedHashMap<String, String>()
                origChoices.keys.forEach { k ->
                    val v = editedChoices[k]?.trim().orEmpty()
                    if (v.isNotEmpty()) map[k] = v
                }
                onSave(qText, map, selectedLabel, status, reason.ifBlank { "Manual edit" })
            }) { Text("Save Revision") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun CorrectionHistoryDialog(
    question: QuestionEntity,
    history: List<CorrectionHistoryEntity>,
    onDismiss: () -> Unit
) {
    val fmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Revision History · Q${question.questionNumber}") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (history.isEmpty()) {
                    Text("No revisions recorded yet for this question.", style = MaterialTheme.typography.bodySmall)
                } else {
                    history.forEach { entry ->
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    "Rev ${entry.revision} · ${fmt.format(Date(entry.correctedAt))}",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    "${entry.previousAnswerLabel}: '${entry.previousAnswerContent}' → ${entry.newAnswerLabel}: '${entry.newAnswerContent}'",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                Text(
                                    "Status: ${entry.previousStatus} → ${entry.newStatus}",
                                    style = MaterialTheme.typography.labelSmall
                                )
                                if (entry.reason.isNotBlank()) {
                                    Text("Reason: ${entry.reason}", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } }
    )
}

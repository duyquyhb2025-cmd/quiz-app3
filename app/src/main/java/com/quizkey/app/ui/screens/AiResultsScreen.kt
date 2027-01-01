package com.quizkey.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import com.quizkey.app.database.VerificationStatus
import com.quizkey.app.ui.DraftAnswerItem
import com.quizkey.app.ui.MainViewModel

@Composable
fun AiResultsScreen(
    vm: MainViewModel,
    onBack: () -> Unit,
    onSaved: (Long) -> Unit
) {
    val drafts by vm.draftAnswers.collectAsState()
    var editingIndex by remember { mutableStateOf<Int?>(null) }

    editingIndex?.let { idx ->
        drafts.getOrNull(idx)?.let { item ->
            DraftEditDialog(
                item = item,
                onDismiss = { editingIndex = null },
                onSave = { qText, choices, label, status ->
                    vm.updateDraftQuestionAndChoices(idx, qText, choices, label, status)
                    editingIndex = null
                }
            )
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        TextButton(onClick = onBack) { Text("< Back") }
        Text("AI Results & Verification", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(
            "AI predictions start AI_PROPOSED / NEEDS_REVIEW. Review carefully and verify before trusting for auto-select.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { vm.verifyAllDrafts() },
                enabled = drafts.isNotEmpty(),
                modifier = Modifier.weight(1f)
            ) {
                Text("Verify Clear (${drafts.count { it.isVerified }}/${drafts.size})")
            }
            Button(
                onClick = { vm.saveDraftQuiz(onSaved = onSaved) },
                enabled = drafts.isNotEmpty(),
                modifier = Modifier.weight(1f)
            ) {
                Text("Save Quiz Key")
            }
        }

        if (drafts.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(
                    "No parsed questions yet. Go back to Scan Questions to capture OCR text or parse manually.",
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                itemsIndexed(drafts) { index, item ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = when (item.status) {
                                VerificationStatus.NEEDS_REVIEW, VerificationStatus.REJECTED ->
                                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
                                VerificationStatus.VERIFIED ->
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f)
                                else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                            }
                        )
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    "Q${item.number} · ${item.status.name} · ${item.confidence}",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        if (item.isVerified) "Verified" else "Unverified",
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                    Checkbox(
                                        checked = item.isVerified,
                                        onCheckedChange = { vm.toggleDraftVerified(index, it) }
                                    )
                                }
                            }

                            if (item.ambiguity.isNotBlank()) {
                                Text(
                                    "Warning: ${item.ambiguity}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }

                            Text(item.questionText, style = MaterialTheme.typography.bodyMedium)

                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                item.choices.entries.forEach { (label, text) ->
                                    FilterChip(
                                        selected = item.answerLabel == label,
                                        onClick = { vm.updateDraftChoiceLabel(index, label) },
                                        label = { Text("$label. $text") },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }

                            if (item.explanation.isNotBlank()) {
                                Text(
                                    "Why: ${item.explanation}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                TextButton(onClick = { editingIndex = index }) { Text("Edit") }
                                TextButton(onClick = { vm.setDraftStatus(index, VerificationStatus.NEEDS_REVIEW) }) {
                                    Text("Flag Review")
                                }
                                TextButton(onClick = { vm.setDraftStatus(index, VerificationStatus.REJECTED) }) {
                                    Text("Reject")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DraftEditDialog(
    item: DraftAnswerItem,
    onDismiss: () -> Unit,
    onSave: (String, LinkedHashMap<String, String>, String, VerificationStatus) -> Unit
) {
    var qText by remember { mutableStateOf(item.questionText) }
    var selectedLabel by remember { mutableStateOf(item.answerLabel) }
    var status by remember { mutableStateOf(item.status) }
    val editedChoices = remember { mutableStateMapOf<String, String>().apply { putAll(item.choices) } }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit Q${item.number}") },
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
                item.choices.keys.forEach { label ->
                    OutlinedTextField(
                        value = editedChoices[label] ?: "",
                        onValueChange = { editedChoices[label] = it },
                        label = { Text("Choice $label") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Text("Correct Answer Label", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    item.choices.keys.forEach { label ->
                        FilterChip(
                            selected = selectedLabel == label,
                            onClick = { selectedLabel = label },
                            label = { Text(label) }
                        )
                    }
                }
                Text("Status", style = MaterialTheme.typography.labelMedium)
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
            }
        },
        confirmButton = {
            Button(onClick = {
                val map = LinkedHashMap<String, String>()
                item.choices.keys.forEach { k ->
                    val v = editedChoices[k]?.trim().orEmpty()
                    if (v.isNotEmpty()) map[k] = v
                }
                onSave(qText, map, selectedLabel, status)
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

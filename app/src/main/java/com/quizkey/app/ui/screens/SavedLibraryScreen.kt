package com.quizkey.app.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.quizkey.app.database.QuizWithStats
import com.quizkey.app.ui.MainViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SavedLibraryScreen(
    vm: MainViewModel,
    onBack: () -> Unit,
    onOpenQuiz: (Long) -> Unit
) {
    val quizzes by vm.quizzes.collectAsState()
    val query by vm.searchQuery.collectAsState()
    val fmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }
    var deleteTarget by remember { mutableStateOf<QuizWithStats?>(null) }
    var editTarget by remember { mutableStateOf<QuizWithStats?>(null) }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete '${target.name}'?") },
            text = { Text("This permanently deletes all ${target.questionCount} questions, answers, and correction history in this quiz.") },
            confirmButton = {
                TextButton(onClick = {
                    vm.deleteQuiz(target.id)
                    deleteTarget = null
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("Cancel") } }
        )
    }

    editTarget?.let { target ->
        var name by remember { mutableStateOf(target.name) }
        var desc by remember { mutableStateOf(target.description) }
        AlertDialog(
            onDismissRequest = { editTarget = null },
            title = { Text("Edit Quiz Details") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Quiz Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = desc,
                        onValueChange = { desc = it },
                        label = { Text("Description (optional)") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        vm.updateQuizMetadata(target.id, name, desc)
                        editTarget = null
                    },
                    enabled = name.isNotBlank()
                ) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { editTarget = null }) { Text("Cancel") } }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TextButton(onClick = onBack) { Text("< Back") }
        Text("Saved Quiz Library", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

        OutlinedTextField(
            value = query,
            onValueChange = { vm.setSearchQuery(it) },
            label = { Text("Search saved quizzes (name or description)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        if (quizzes.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(
                    if (query.isBlank()) "No saved quizzes yet. Scan or import questions to build your offline answer library."
                    else "No saved quizzes match '$query'.",
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(quizzes, key = { it.id }) { q ->
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenQuiz(q.id) }
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(q.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                    if (q.description.isNotBlank()) {
                                        Text(
                                            q.description,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Text(
                                        "${q.questionCount} questions · ${q.verifiedCount} verified · ${q.unverifiedCount} unverified · ${q.needsReviewCount} review",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                    Text(
                                        "Updated: ${fmt.format(Date(q.updatedAt))}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("Auto", style = MaterialTheme.typography.labelSmall)
                                    Switch(
                                        checked = q.autoSelectEnabled,
                                        onCheckedChange = { vm.setQuizAutoSelectEnabled(q.id, it) }
                                    )
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = { onOpenQuiz(q.id) }) { Text("Open") }
                                TextButton(onClick = { editTarget = q }) { Text("Edit") }
                                TextButton(onClick = { deleteTarget = q }) { Text("Delete") }
                            }
                        }
                    }
                }
            }
        }
    }
}

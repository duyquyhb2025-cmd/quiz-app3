package com.quizkey.app.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.quizkey.app.ui.MainViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DataManagementScreen(
    vm: MainViewModel,
    onBack: () -> Unit
) {
    val backupJson by vm.backupJsonPreview.collectAsState()
    val lastBackupStatus by vm.lastBackupStatus.collectAsState()
    val logs by vm.recentLogs.collectAsState()
    var importText by remember { mutableStateOf("") }
    var showClearConfirm by remember { mutableStateOf(false) }
    val fmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }

    val saveFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri -> uri?.let { vm.exportBackupToUri(it) } }

    val openFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { vm.importBackupFromUri(it) } }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("Clear all stored data?") },
            text = { Text("This permanently deletes every saved quiz, answer key, revision history, and selection log on this device.") },
            confirmButton = {
                TextButton(onClick = {
                    vm.clearAllData()
                    showClearConfirm = false
                }) { Text("Clear All") }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("Cancel") }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TextButton(onClick = onBack) { Text("< Back") }
        Text("Data Management & Backup", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(
            "Backups include schema version v2, SHA-256 checksum validation, duplicate detection, and transactional rollback on corrupt files.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        lastBackupStatus?.let { msg ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(msg, modifier = Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall)
            }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { saveFileLauncher.launch("quizkey_backup_v2.json") },
                modifier = Modifier.weight(1f)
            ) { Text("Save Backup File") }
            OutlinedButton(
                onClick = { openFileLauncher.launch(arrayOf("application/json", "text/plain")) },
                modifier = Modifier.weight(1f)
            ) { Text("Import File") }
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { vm.exportBackupJson() }, modifier = Modifier.weight(1f)) {
                Text("Preview JSON")
            }
            OutlinedButton(onClick = { showClearConfirm = true }, modifier = Modifier.weight(1f)) {
                Text("Clear All Data")
            }
        }

        if (backupJson.isNotBlank()) {
            OutlinedTextField(
                value = backupJson,
                onValueChange = {},
                readOnly = true,
                label = { Text("Exported Backup JSON (v2 + SHA-256)") },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(160.dp)
            )
        }

        OutlinedTextField(
            value = importText,
            onValueChange = { importText = it },
            label = { Text("Paste Backup JSON to Restore (v1 or v2)") },
            modifier = Modifier
                .fillMaxWidth()
                .height(140.dp)
        )
        OutlinedButton(
            onClick = { vm.importBackupJson(importText) },
            enabled = importText.isNotBlank(),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Validate & Restore from JSON")
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("Selection Logs (${logs.size})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (logs.isNotEmpty()) {
                TextButton(onClick = { vm.clearSelectionLogs() }) { Text("Clear Logs") }
            }
        }

        if (logs.isEmpty()) {
            Text(
                "No automation events logged yet.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            logs.take(25).forEach { log ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            "${log.decision} · ${log.stage} · ${"%.0f".format(log.confidence * 100)}% · ${log.verificationResult.ifBlank { "LOGGED" }}",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(log.seenQuestion, style = MaterialTheme.typography.bodySmall)
                        if (!log.selectedAnswer.isNullOrBlank()) {
                            Text("Selected: ${log.selectedAnswer}", style = MaterialTheme.typography.labelSmall)
                        }
                        if (log.notes.isNotBlank()) {
                            Text(log.notes, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(fmt.format(Date(log.timestamp)), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

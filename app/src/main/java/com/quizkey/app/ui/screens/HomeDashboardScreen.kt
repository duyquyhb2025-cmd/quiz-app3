package com.quizkey.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.quizkey.app.ui.MainViewModel
import com.quizkey.app.ui.Routes

@Composable
fun HomeDashboardScreen(
    vm: MainViewModel,
    onNavigate: (String) -> Unit
) {
    LaunchedEffect(Unit) { vm.refreshConnectivity() }

    val quizzes by vm.quizzes.collectAsState()
    val armed by vm.autoSelectArmed.collectAsState()
    val connected by vm.serviceConnected.collectAsState()
    val mode by vm.automationMode.collectAsState()
    val autoStatus by vm.automationStatus.collectAsState()
    val isOnline by vm.isOnline.collectAsState()

    val totalQuestions = quizzes.sumOf { it.questionCount }
    val totalVerified = quizzes.sumOf { it.verifiedCount }
    val totalUnverified = quizzes.sumOf { it.unverifiedCount }
    val totalNeedsReview = quizzes.sumOf { it.needsReviewCount }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Quiz Key",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "Offline content-based answer recognition",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            AssistChip(
                onClick = { vm.refreshConnectivity() },
                label = { Text(if (isOnline) "Online" else "Offline") }
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            StatCard("Quizzes", quizzes.size.toString(), Modifier.weight(1f))
            StatCard("Questions", totalQuestions.toString(), Modifier.weight(1f))
            StatCard("Verified", totalVerified.toString(), Modifier.weight(1f))
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            StatCard("Unverified", totalUnverified.toString(), Modifier.weight(1f))
            StatCard("Needs Review", totalNeedsReview.toString(), Modifier.weight(1f))
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = if (armed) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.surfaceVariant
            )
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = if (armed) "Automation ARMED · ${mode.displayName}" else "Automation PAUSED · ${mode.displayName}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Service: ${if (connected) "Connected" else "Not enabled"} · $autoStatus",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Switch(checked = armed, onCheckedChange = { vm.toggleAutoSelect(it) })
            }
        }

        Button(
            onClick = { onNavigate(Routes.SCAN) },
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
        ) {
            Text("Scan Questions (Camera / Screenshot / Images)")
        }

        OutlinedButton(
            onClick = { onNavigate(Routes.LIBRARY) },
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
        ) {
            Text("Saved Quiz Library (${quizzes.size})")
        }

        OutlinedButton(
            onClick = { onNavigate(Routes.SETTINGS) },
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
        ) {
            Text("AI & Automation Settings")
        }

        OutlinedButton(
            onClick = { onNavigate(Routes.DATA) },
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
        ) {
            Text("Data Management & Backup")
        }

        Text(
            text = "All saved quizzes, matching, answer remapping, edits, and JSON backups work 100% offline. Internet is only used when invoking your configured AI provider.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(8.dp))
    }
}

@Composable
private fun StatCard(label: String, value: String, modifier: Modifier = Modifier) {
    Card(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(text = value, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text(text = label, style = MaterialTheme.typography.labelMedium)
        }
    }
}

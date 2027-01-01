package com.quizkey.app.ui.screens

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.quizkey.app.ai.AiConfigStore
import com.quizkey.app.ai.AiProvider
import com.quizkey.app.autoselect.AutoSelectState
import com.quizkey.app.autoselect.AutomationMode
import com.quizkey.app.ui.MainViewModel

@Composable
fun AutoSelectSettingsScreen(
    vm: MainViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val armed by vm.autoSelectArmed.collectAsState()
    val connected by vm.serviceConnected.collectAsState()
    val currentMode by vm.automationMode.collectAsState()
    val verifiedOnly by vm.verifiedOnly.collectAsState()
    val cooldownMs by vm.cooldownMs.collectAsState()
    val savedAi by vm.aiSettings.collectAsState()

    var provider by remember(savedAi) { mutableStateOf(savedAi.provider) }
    var apiKey by remember(savedAi) { mutableStateOf(savedAi.apiKey) }
    var endpoint by remember(savedAi) { mutableStateOf(savedAi.endpoint) }
    var model by remember(savedAi) { mutableStateOf(savedAi.model) }
    var readTimeoutSec by remember(savedAi) { mutableStateOf((savedAi.readTimeoutMs / 1000).toString()) }
    var maxRetries by remember(savedAi) { mutableStateOf(savedAi.maxRetries.toString()) }
    var strictMatching by remember { mutableStateOf(AutoSelectState.getMatchingConfig().fuzzyQuestionThreshold >= 0.88) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TextButton(onClick = onBack) { Text("< Back") }
        Text("Automation & AI Settings", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Accessibility Automation", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    "Service status: ${if (connected) "Connected" else "Not enabled"}",
                    style = MaterialTheme.typography.bodySmall
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Global Automation Armed")
                    Switch(checked = armed, onCheckedChange = { vm.toggleAutoSelect(it) })
                }

                Text("Interaction Mode", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        AutomationMode.DRY_RUN,
                        AutomationMode.CONFIRM_BEFORE_SELECT,
                        AutomationMode.AUTO_SELECT
                    ).forEach { m ->
                        FilterChip(
                            selected = currentMode == m,
                            onClick = { vm.updateAutomationSettings(mode = m, verifiedOnly = verifiedOnly, strictMatching = strictMatching, cooldownMs = cooldownMs) },
                            label = { Text(m.displayName) }
                        )
                    }
                }
                Text(currentMode.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Verified answers only")
                    Switch(
                        checked = verifiedOnly,
                        onCheckedChange = {
                            vm.updateAutomationSettings(mode = currentMode, verifiedOnly = it, strictMatching = strictMatching, cooldownMs = cooldownMs)
                        }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Strict matching thresholds")
                    Switch(
                        checked = strictMatching,
                        onCheckedChange = {
                            strictMatching = it
                            vm.updateAutomationSettings(mode = currentMode, verifiedOnly = verifiedOnly, strictMatching = it, cooldownMs = cooldownMs)
                        }
                    )
                }

                Text("Scan Cooldown: ${cooldownMs}ms", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(400L, 600L, 1000L, 2000L).forEach { cd ->
                        FilterChip(
                            selected = cooldownMs == cd,
                            onClick = {
                                vm.updateAutomationSettings(mode = currentMode, verifiedOnly = verifiedOnly, strictMatching = strictMatching, cooldownMs = cd)
                            },
                            label = { Text("${cd}ms") }
                        )
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { vm.toggleAutoSelect(false) },
                        modifier = Modifier.weight(1f)
                    ) { Text("Pause / Stop") }
                    OutlinedButton(
                        onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                        modifier = Modifier.weight(1f)
                    ) { Text("System Settings") }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("AI Provider", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    if (AiConfigStore.isEncryptedStorageActive) "Credential storage: Android Keystore encrypted"
                    else "Warning: Keystore unavailable — private fallback prefs active",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (AiConfigStore.isEncryptedStorageActive) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.error
                )

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AiProvider.entries.forEach { p ->
                        FilterChip(
                            selected = provider == p,
                            onClick = {
                                provider = p
                                endpoint = p.defaultEndpoint
                                model = p.defaultModel
                            },
                            label = { Text(p.displayName.substringBefore(" ")) }
                        )
                    }
                }
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("API Key (stored locally, never logged)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = endpoint,
                    onValueChange = { endpoint = it },
                    label = { Text("Endpoint URL (HTTPS required)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("Model Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = readTimeoutSec,
                        onValueChange = { readTimeoutSec = it.filter(Char::isDigit) },
                        label = { Text("Timeout (s)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = maxRetries,
                        onValueChange = { maxRetries = it.filter(Char::isDigit) },
                        label = { Text("Max Retries") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                Button(
                    onClick = {
                        val timeoutMs = ((readTimeoutSec.toIntOrNull() ?: 90) * 1000).coerceIn(5_000, 300_000)
                        val retries = (maxRetries.toIntOrNull() ?: 2).coerceIn(0, 5)
                        vm.saveAiSettings(
                            savedAi.copy(
                                provider = provider,
                                apiKey = apiKey,
                                endpoint = endpoint,
                                model = model,
                                readTimeoutMs = timeoutMs,
                                maxRetries = retries
                            )
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Save AI Configuration")
                }
            }
        }
    }
}

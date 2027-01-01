package com.quizkey.app.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.quizkey.app.scanner.CameraScanner
import com.quizkey.app.scanner.ScreenCaptureService
import com.quizkey.app.ui.MainViewModel

@Composable
fun ScanQuestionsScreen(
    vm: MainViewModel,
    onBack: () -> Unit,
    onOpenResults: () -> Unit
) {
    val context = LocalContext.current
    val quizName by vm.draftQuizName.collectAsState()
    val scannedText by vm.scannedText.collectAsState()
    val ocrResult by vm.lastOcrResult.collectAsState()
    val busy by vm.isBusy.collectAsState()
    var cameraUri by remember { mutableStateOf<Uri?>(null) }

    val multiImagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris -> if (uris.isNotEmpty()) vm.processMultipleImageUris(uris) }

    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { ok -> if (ok) cameraUri?.let { vm.processImageUri(it) } }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            val uri = CameraScanner.createTempImageUri(context)
            cameraUri = uri
            cameraLauncher.launch(uri)
        } else {
            vm.reportMessage("Camera permission denied. Use image import or screenshot instead.")
        }
    }

    val projectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            ScreenCaptureService.lastStructuredResultCallback = { ocrRes ->
                vm.handleScreenshotOcrResult(ocrRes)
            }
            ScreenCaptureService.lastErrorCallback = { err ->
                vm.reportMessage(err)
            }
            val svcIntent = Intent(context, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, res.resultCode)
                putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, res.data)
            }
            context.startForegroundService(svcIntent)
        } else {
            vm.reportMessage("Screen capture cancelled.")
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TextButton(onClick = onBack) { Text("< Back") }
        Text("Scan Questions & OCR Review", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

        if (busy) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            TextButton(onClick = { vm.cancelAiSolve() }) { Text("Cancel Active AI Request") }
        }

        OutlinedTextField(
            value = quizName,
            onValueChange = { vm.setDraftQuizName(it) },
            label = { Text("Quiz Name / Identifier") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED
                    if (hasPerm) {
                        val uri = CameraScanner.createTempImageUri(context)
                        cameraUri = uri
                        cameraLauncher.launch(uri)
                    } else {
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                },
                modifier = Modifier.weight(1f)
            ) { Text("Camera OCR") }

            OutlinedButton(
                onClick = { multiImagePicker.launch("image/*") },
                modifier = Modifier.weight(1f)
            ) { Text("Import Images") }
        }

        OutlinedButton(
            onClick = {
                val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                projectionLauncher.launch(mgr.createScreenCaptureIntent())
            },
            modifier = Modifier.fillMaxWidth()
        ) { Text("Capture Screenshot (MediaProjection)") }

        ocrResult?.let { ocr ->
            val conf = ocr.averageConfidence?.let { "${(it * 100).toInt()}%" } ?: "N/A"
            val hasWarning = ocr.lowConfidenceLines.isNotEmpty() || ocr.ambiguousTokens.isNotEmpty()
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (hasWarning) MaterialTheme.colorScheme.tertiaryContainer
                    else MaterialTheme.colorScheme.secondaryContainer
                )
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "OCR Quality · ${ocr.pageCount} page(s) · Avg confidence: $conf",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold
                    )
                    if (ocr.lowConfidenceLines.isNotEmpty()) {
                        Text(
                            "Low-confidence lines (${ocr.lowConfidenceLines.size}): ${ocr.lowConfidenceLines.take(2).joinToString(" | ")}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    if (ocr.ambiguousTokens.isNotEmpty()) {
                        Text(
                            "Check ambiguous tokens: ${ocr.ambiguousTokens.take(8).joinToString(", ")}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }

        OutlinedTextField(
            value = scannedText,
            onValueChange = { vm.setScannedText(it) },
            label = { Text("OCR Review Text (edit numbers, symbols & line breaks)") },
            placeholder = {
                Text("1. What is 5+10?\nA. 12\nB. 15\nC. 18\nD. 20\nAnswer: B")
            },
            modifier = Modifier
                .fillMaxWidth()
                .height(260.dp)
        )

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { vm.solveWithAi(onSuccess = onOpenResults) },
                enabled = !busy && scannedText.isNotBlank(),
                modifier = Modifier.weight(1f)
            ) { Text("Solve with AI") }

            OutlinedButton(
                onClick = {
                    vm.parseCurrentTextToDrafts()
                    onOpenResults()
                },
                enabled = scannedText.isNotBlank(),
                modifier = Modifier.weight(1f)
            ) { Text("Parse Only (Offline)") }
        }
    }
}

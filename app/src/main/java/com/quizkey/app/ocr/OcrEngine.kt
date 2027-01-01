package com.quizkey.app.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.quizkey.app.matching.QuestionMatcher
import com.quizkey.app.matching.ScannedQuestion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.max

data class OcrExtractionResult(
    val text: String,
    val averageConfidence: Float?,
    val lowConfidenceLines: List<String>,
    val ambiguousTokens: List<String>,
    val pageCount: Int = 1,
    val structuredQuestions: List<ScannedQuestion> = emptyList()
)

/**
 * Wraps Google ML Kit Text Recognition with:
 * - Memory-safe image downsampling (prevents OOM on high-resolution photos)
 * - EXIF orientation correction
 * - Row-aware multi-column reading-order reconstruction
 * - OCR confidence & ambiguous token tracking
 * - Multi-page batch OCR support
 */
object OcrEngine {

    private const val MAX_IMAGE_DIMENSION = 2048
    private const val LOW_CONFIDENCE_THRESHOLD = 0.65f

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    private val ambiguousCharRegex = Regex("(?:[0O]{2,}|[1lI|]{2,}|\\?{2,}|\\uFFFD+)")

    suspend fun recognizeFromUri(context: Context, uri: Uri): String {
        return recognizeStructuredFromUri(context, uri).text
    }

    suspend fun recognizeStructuredFromUri(context: Context, uri: Uri): OcrExtractionResult =
        withContext(Dispatchers.IO) {
            val bitmap = decodeSampledOrientedBitmap(context, uri, MAX_IMAGE_DIMENSION)
            if (bitmap != null) {
                try {
                    val result = processImage(InputImage.fromBitmap(bitmap, 0))
                    val structured = QuestionMatcher.parseStructuredQuestions(
                        rawText = result.text,
                        ocrConfidence = result.averageConfidence,
                        lowConfidenceLines = result.lowConfidenceLines,
                        ambiguousTokens = result.ambiguousTokens,
                        imageRef = uri.toString()
                    )
                    result.copy(structuredQuestions = structured)
                } finally {
                    if (!bitmap.isRecycled) bitmap.recycle()
                }
            } else {
                // Fallback to ML Kit file path loader if custom decoding failed
                val image = InputImage.fromFilePath(context, uri)
                val result = processImage(image)
                val structured = QuestionMatcher.parseStructuredQuestions(
                    rawText = result.text,
                    ocrConfidence = result.averageConfidence,
                    lowConfidenceLines = result.lowConfidenceLines,
                    ambiguousTokens = result.ambiguousTokens,
                    imageRef = uri.toString()
                )
                result.copy(structuredQuestions = structured)
            }
        }

    suspend fun recognizeMultipleUris(context: Context, uris: List<Uri>): OcrExtractionResult {
        if (uris.isEmpty()) {
            return OcrExtractionResult("", null, emptyList(), emptyList(), pageCount = 0)
        }
        val texts = mutableListOf<String>()
        val lowLines = mutableListOf<String>()
        val ambig = mutableListOf<String>()
        val confidences = mutableListOf<Float>()
        val allStructured = mutableListOf<ScannedQuestion>()

        for (uri in uris) {
            val page = recognizeStructuredFromUri(context, uri)
            if (page.text.isNotBlank()) texts.add(page.text)
            lowLines.addAll(page.lowConfidenceLines)
            ambig.addAll(page.ambiguousTokens)
            page.averageConfidence?.let { confidences.add(it) }
            allStructured.addAll(page.structuredQuestions)
        }

        val combinedText = texts.joinToString("\n\n")
        val avgConf = if (confidences.isNotEmpty()) confidences.average().toFloat() else null
        return OcrExtractionResult(
            text = combinedText,
            averageConfidence = avgConf,
            lowConfidenceLines = lowLines.distinct(),
            ambiguousTokens = ambig.distinct(),
            pageCount = uris.size,
            structuredQuestions = allStructured
        )
    }

    suspend fun recognizeFromBitmap(bitmap: Bitmap): String {
        return recognizeStructuredFromBitmap(bitmap).text
    }

    suspend fun recognizeStructuredFromBitmap(bitmap: Bitmap): OcrExtractionResult {
        val scaled = scaleBitmapIfNeeded(bitmap, MAX_IMAGE_DIMENSION)
        return try {
            val result = processImage(InputImage.fromBitmap(scaled, 0))
            val structured = QuestionMatcher.parseStructuredQuestions(
                rawText = result.text,
                ocrConfidence = result.averageConfidence,
                lowConfidenceLines = result.lowConfidenceLines,
                ambiguousTokens = result.ambiguousTokens
            )
            result.copy(structuredQuestions = structured)
        } finally {
            if (scaled !== bitmap && !scaled.isRecycled) {
                scaled.recycle()
            }
        }
    }

    private suspend fun processImage(image: InputImage): OcrExtractionResult {
        return suspendCancellableCoroutine { cont ->
            recognizer.process(image)
                .addOnSuccessListener { result ->
                    if (cont.isActive) cont.resume(extractStructuredResult(result))
                }
                .addOnFailureListener { e ->
                    if (cont.isActive) cont.resumeWithException(e)
                }
        }
    }

    private fun extractStructuredResult(result: Text): OcrExtractionResult {
        val allLines = result.textBlocks.flatMap { it.lines }
        if (allLines.isEmpty()) {
            return OcrExtractionResult("", null, emptyList(), emptyList(), pageCount = 1)
        }

        // Cluster lines into reading rows so side-by-side choices (multi-column) stay ordered cleanly
        val lineHeights = allLines.mapNotNull { it.boundingBox?.height()?.takeIf { h -> h > 0 } }
        val medianHeight = if (lineHeights.isNotEmpty()) {
            val sorted = lineHeights.sorted()
            sorted[sorted.size / 2]
        } else 24
        val rowTolerance = max(10, (medianHeight * 0.55).toInt())

        val sortedLines = allLines.sortedWith(
            compareBy({ it.boundingBox?.centerY() ?: 0 }, { it.boundingBox?.left ?: 0 })
        )

        val rows = mutableListOf<MutableList<Text.Line>>()
        for (line in sortedLines) {
            val cy = line.boundingBox?.centerY() ?: 0
            val lastRow = rows.lastOrNull()
            if (lastRow == null) {
                rows.add(mutableListOf(line))
            } else {
                val rowCy = lastRow.map { it.boundingBox?.centerY() ?: 0 }.average().toInt()
                if (abs(cy - rowCy) <= rowTolerance) {
                    lastRow.add(line)
                } else {
                    rows.add(mutableListOf(line))
                }
            }
        }

        val lowConfidenceLines = mutableListOf<String>()
        val ambiguousTokens = mutableListOf<String>()
        val elementConfidences = mutableListOf<Float>()
        val formattedRows = mutableListOf<String>()

        var prevBottom: Int? = null
        val gapThreshold = max(18, (medianHeight * 1.15).toInt())

        for (row in rows) {
            row.sortBy { it.boundingBox?.left ?: 0 }
            val top = row.minOfOrNull { it.boundingBox?.top ?: 0 } ?: 0
            val bottom = row.maxOfOrNull { it.boundingBox?.bottom ?: 0 } ?: 0

            if (prevBottom != null && (top - prevBottom) > gapThreshold && formattedRows.isNotEmpty()) {
                formattedRows.add("") // Preserve paragraph / question boundary gap
            }

            // Detect wide horizontal separation (e.g., two-column choices on the same line)
            val rowTextBuilder = StringBuilder()
            var lastRight: Int? = null
            for (line in row) {
                val lineText = line.text.trim()
                if (lineText.isEmpty()) continue
                val left = line.boundingBox?.left ?: 0
                val right = line.boundingBox?.right ?: left
                if (rowTextBuilder.isNotEmpty()) {
                    val hGap = if (lastRight != null) left - lastRight else 0
                    if (hGap > medianHeight * 2.5) {
                        rowTextBuilder.append('\n')
                    } else {
                        rowTextBuilder.append(' ')
                    }
                }
                rowTextBuilder.append(lineText)
                lastRight = right

                val conf = line.confidence
                if (conf > 0f) {
                    elementConfidences.add(conf)
                    if (conf < LOW_CONFIDENCE_THRESHOLD) {
                        lowConfidenceLines.add(lineText)
                    }
                }
                for (el in line.elements) {
                    val elText = el.text.trim()
                    if (elText.isNotEmpty() && (el.confidence in 0.01f..LOW_CONFIDENCE_THRESHOLD || ambiguousCharRegex.containsMatchIn(elText))) {
                        ambiguousTokens.add(elText)
                    }
                }
            }
            if (rowTextBuilder.isNotEmpty()) {
                formattedRows.add(rowTextBuilder.toString())
            }
            prevBottom = bottom
        }

        val finalText = formattedRows.joinToString("\n")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
        val avgConf = if (elementConfidences.isNotEmpty()) {
            elementConfidences.average().toFloat()
        } else null

        return OcrExtractionResult(
            text = finalText,
            averageConfidence = avgConf,
            lowConfidenceLines = lowConfidenceLines.distinct().take(20),
            ambiguousTokens = ambiguousTokens.distinct().take(30),
            pageCount = 1
        )
    }

    private fun decodeSampledOrientedBitmap(context: Context, uri: Uri, maxDim: Int): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sampleSize = 1
            var w = bounds.outWidth
            var h = bounds.outHeight
            while (max(w, h) > maxDim * 2) {
                sampleSize *= 2
                w /= 2
                h /= 2
            }

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            } ?: return null

            val rotation = readExifRotation(context, uri)
            val rotated = if (rotation != 0f) {
                val matrix = Matrix().apply { postRotate(rotation) }
                Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also {
                    if (it !== decoded && !decoded.isRecycled) decoded.recycle()
                }
            } else {
                decoded
            }

            scaleBitmapIfNeeded(rotated, maxDim).also { scaled ->
                if (scaled !== rotated && !rotated.isRecycled) rotated.recycle()
            }
        }.getOrNull()
    }

    private fun readExifRotation(context: Context, uri: Uri): Float {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f
        }.getOrDefault(0f)
    }

    private fun scaleBitmapIfNeeded(bitmap: Bitmap, maxDim: Int): Bitmap {
        val largest = max(bitmap.width, bitmap.height)
        if (largest <= maxDim || largest <= 0) return bitmap
        val ratio = maxDim.toFloat() / largest.toFloat()
        val targetW = max(1, (bitmap.width * ratio).toInt())
        val targetH = max(1, (bitmap.height * ratio).toInt())
        return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
    }
}

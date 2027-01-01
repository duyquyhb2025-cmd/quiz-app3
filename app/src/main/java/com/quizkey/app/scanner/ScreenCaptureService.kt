package com.quizkey.app.scanner

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.ServiceCompat
import com.quizkey.app.ocr.OcrEngine
import com.quizkey.app.ocr.OcrExtractionResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.max

/**
 * User-authorized foreground MediaProjection service for capturing a single
 * screenshot and sending it through ML Kit OCR.
 *
 * Fixes Android 14+ MediaProjection callback registration requirement,
 * guards Image/Bitmap disposal in try/finally, prevents OOM with scaling,
 * and clears callbacks to prevent Activity/ViewModel leaks.
 */
class ScreenCaptureService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var pendingCaptureRunnable: Runnable? = null
    private var projectionCallback: MediaProjection.Callback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannel()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification("Capturing screen for OCR..."),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                0
            }
        )

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Activity.RESULT_OK || data == null) {
            deliverError("Screen capture permission was cancelled.")
            stopSelf()
            return START_NOT_STICKY
        }

        captureOnce(resultCode, data)
        return START_NOT_STICKY
    }

    private fun captureOnce(resultCode: Int, data: Intent) {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = try {
            mgr.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            deliverError("Could not start screen capture: ${e.message}")
            cleanupAndStop()
            return
        }
        if (projection == null) {
            deliverError("MediaProjection token was unavailable.")
            cleanupAndStop()
            return
        }
        mediaProjection = projection

        // Required on Android 14+ (API 34+) BEFORE createVirtualDisplay()
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                cleanupAndStop()
            }
        }
        projectionCallback = cb
        projection.registerCallback(cb, mainHandler)

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        val rawWidth = max(1, metrics.widthPixels)
        val rawHeight = max(1, metrics.heightPixels)
        val scale = if (max(rawWidth, rawHeight) > MAX_CAPTURE_DIM) {
            MAX_CAPTURE_DIM.toFloat() / max(rawWidth, rawHeight).toFloat()
        } else 1f
        val width = max(1, (rawWidth * scale).toInt())
        val height = max(1, (rawHeight * scale).toInt())
        val density = max(1, (metrics.densityDpi * scale).toInt())

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        try {
            virtualDisplay = projection.createVirtualDisplay(
                "QuizKeyScreenCapture",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                mainHandler
            )
        } catch (e: Exception) {
            deliverError("Virtual display creation failed: ${e.message}")
            cleanupAndStop()
            return
        }

        val captureTask = Runnable {
            executeCaptureFrame(reader, width, height)
        }
        pendingCaptureRunnable = captureTask
        mainHandler.postDelayed(captureTask, 400L)
    }

    private fun executeCaptureFrame(reader: ImageReader, width: Int, height: Int) {
        var image: Image? = null
        var rawBitmap: Bitmap? = null
        var cropped: Bitmap? = null
        try {
            image = reader.acquireLatestImage()
            if (image == null) {
                deliverError("Could not read screenshot frame.")
                cleanupAndStop()
                return
            }
            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * width
            val paddedWidth = width + if (pixelStride > 0) rowPadding / pixelStride else 0
            rawBitmap = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            rawBitmap.copyPixelsFromBuffer(plane.buffer)
            image.close()
            image = null

            cropped = if (paddedWidth != width) {
                Bitmap.createBitmap(rawBitmap, 0, 0, width, height)
            } else {
                rawBitmap
            }
            val finalBmp = cropped
            val extraRaw = if (rawBitmap !== cropped) rawBitmap else null
            rawBitmap = null
            cropped = null

            scope.launch {
                try {
                    val ocrResult = OcrEngine.recognizeStructuredFromBitmap(finalBmp)
                    deliverResult(ocrResult)
                } catch (e: Exception) {
                    deliverError("Screenshot OCR failed: ${e.message}")
                } finally {
                    if (!finalBmp.isRecycled) finalBmp.recycle()
                    if (extraRaw != null && !extraRaw.isRecycled) extraRaw.recycle()
                    mainHandler.post { cleanupAndStop() }
                }
            }
        } catch (oom: OutOfMemoryError) {
            deliverError("Out of memory while processing screenshot.")
            cleanupAndStop()
        } catch (e: Exception) {
            deliverError("Screenshot capture failed: ${e.message}")
            cleanupAndStop()
        } finally {
            runCatching { image?.close() }
            if (cropped != null && !cropped.isRecycled) cropped.recycle()
            if (rawBitmap != null && !rawBitmap.isRecycled) rawBitmap.recycle()
        }
    }

    private fun deliverResult(result: OcrExtractionResult) {
        val cb = lastStructuredResultCallback
        val legacyCb = lastResultCallback
        clearCallbacks()
        cb?.invoke(result)
        legacyCb?.invoke(result.text)
    }

    private fun deliverError(message: String) {
        val cb = lastErrorCallback
        clearCallbacks()
        cb?.invoke(message)
    }

    private fun cleanupAndStop() {
        pendingCaptureRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingCaptureRunnable = null
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        projectionCallback?.let { cb ->
            runCatching { mediaProjection?.unregisterCallback(cb) }
        }
        projectionCallback = null
        mediaProjection?.stop()
        mediaProjection = null
        stopSelf()
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Screen Capture OCR", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(text: String): Notification {
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Quiz Key")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .build()
    }

    override fun onDestroy() {
        pendingCaptureRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingCaptureRunnable = null
        clearCallbacks()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "quiz_key_capture"
        private const val NOTIFICATION_ID = 2001
        private const val MAX_CAPTURE_DIM = 1920
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        @Volatile
        var lastResultCallback: ((String) -> Unit)? = null

        @Volatile
        var lastStructuredResultCallback: ((OcrExtractionResult) -> Unit)? = null

        @Volatile
        var lastErrorCallback: ((String) -> Unit)? = null

        fun clearCallbacks() {
            lastResultCallback = null
            lastStructuredResultCallback = null
            lastErrorCallback = null
        }
    }
}

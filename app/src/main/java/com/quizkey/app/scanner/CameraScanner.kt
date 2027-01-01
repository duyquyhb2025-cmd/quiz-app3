package com.quizkey.app.scanner

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File

object CameraScanner {
    private const val MAX_CACHE_FILES = 15

    fun createTempImageUri(context: Context): Uri {
        val dir = File(context.cacheDir, "captures").apply { mkdirs() }
        pruneOldCaptures(dir)
        val file = File(dir, "scan_${System.currentTimeMillis()}.jpg")
        return FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
    }

    private fun pruneOldCaptures(dir: File) {
        val files = dir.listFiles()?.sortedByDescending { it.lastModified() } ?: return
        if (files.size > MAX_CACHE_FILES) {
            files.drop(MAX_CACHE_FILES).forEach { runCatching { it.delete() } }
        }
    }
}

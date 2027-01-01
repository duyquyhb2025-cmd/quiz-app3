package com.quizkey.app.workers

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.quizkey.app.database.DatabaseBackupManager
import com.quizkey.app.database.QuizDatabase
import java.io.File

/**
 * Periodically snapshots the local Room database atomically to an app-private JSON file
 * (preserving one previous snapshot) so verified answer keys can be recovered offline.
 */
class BackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        return runCatching {
            val db = QuizDatabase.getInstance(applicationContext)
            val json = DatabaseBackupManager.exportToJson(db)
            val validation = DatabaseBackupManager.validateAndStage(json)
            check(validation.isValid) { "Generated backup failed self-validation" }

            val dir = File(applicationContext.filesDir, "backups").apply { mkdirs() }
            val tempFile = File(dir, "quizkey_auto_backup.json.tmp")
            val targetFile = File(dir, "quizkey_auto_backup.json")
            val previousFile = File(dir, "quizkey_auto_backup.prev.json")

            tempFile.writeText(json, Charsets.UTF_8)
            if (targetFile.exists()) {
                if (previousFile.exists()) previousFile.delete()
                targetFile.copyTo(previousFile, overwrite = true)
            }
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            Result.success()
        }.getOrElse {
            Result.retry()
        }
    }
}

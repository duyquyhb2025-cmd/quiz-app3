package com.quizkey.app

import android.app.Application
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.quizkey.app.autoselect.AutoSelectState
import com.quizkey.app.workers.BackupWorker
import java.util.concurrent.TimeUnit

class QuizKeyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AutoSelectState.loadPrefs(this)
        val backupRequest = PeriodicWorkRequestBuilder<BackupWorker>(24, TimeUnit.HOURS).build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "daily_local_backup",
            ExistingPeriodicWorkPolicy.KEEP,
            backupRequest
        )
    }
}

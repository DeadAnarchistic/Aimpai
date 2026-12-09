package com.punk.aimpai

import android.content.Context
import androidx.work.*
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.TimeUnit

class MidnightPlaylistWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        return try {
            val db = LocalDatabase(applicationContext)
            AiDiagLog.log("ПЛЕЙЛИСТЫ", "Плановый запуск в полночь по МСК")
            OfflinePlaylistEngine.generateAutonomousWithDiscoveries(applicationContext, db)
            scheduleNextMidnightMsk(applicationContext)
            Result.success()
        } catch (e: Throwable) {
            AiDiagLog.error("ПЛЕЙЛИСТЫ", "Ошибка ночного воркера", e)
            Result.retry()
        }
    }

    companion object {
        private const val WORK_NAME = "ashfm_midnight_msk_playlists"

        fun scheduleNextMidnightMsk(context: Context) {
            val msk = TimeZone.getTimeZone("Europe/Moscow")
            val now = Calendar.getInstance(msk)
            val next = Calendar.getInstance(msk).apply {
                add(Calendar.DAY_OF_YEAR, 1)
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 2)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            val delayMs = (next.timeInMillis - now.timeInMillis).coerceAtLeast(60_000L)
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = OneTimeWorkRequestBuilder<MidnightPlaylistWorker>()
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                req
            )
        }
    }
}

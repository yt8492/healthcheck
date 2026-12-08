package com.yt8492.healthcheck

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import healthcheck.HealthRepository
import healthcheck.ReadFailure
import healthcheck.androidHealthRepository
import healthcheck.nowMillis
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first

private const val WORK_NAME = "heart-rate"

internal fun schedulePolling(context: Context, settings: HeartSettings) {
    val manager = WorkManager.getInstance(context)
    if (!settings.enabled) {
        manager.cancelUniqueWork(WORK_NAME)
        HeartNotifications(context).cancel()
        return
    }
    val work = PeriodicWorkRequestBuilder<HeartPollingWorker>(settings.intervalMinutes.toLong(), TimeUnit.MINUTES)
        .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
        .build()
    manager.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, work)
}

class HeartPollingWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val notifications = HeartNotifications(applicationContext)
        if (!notifications.allowed()) {
            return Result.success()
        }
        try {
            pollHeart(
                HeartSettingsStore(applicationContext.heartPreferences),
                androidHealthRepository(BuildConfig.API_ORIGIN),
                nowMillis(),
                notifications::post,
            )
        } catch (_: IOException) {
            // Leave the persisted settings and cursor intact until the next period.
            return Result.failure()
        }
        return Result.success()
    }
}

internal suspend fun pollHeart(
    store: HeartSettingsStore,
    repository: HealthRepository,
    now: Long,
    post: (HeartAlert, Int) -> Boolean,
) {
    val settings = store.settings.first()
    val range = settings.range(now) ?: return
    val response = try {
        repository.heart(range, "1m")
    } catch (_: ReadFailure) {
        // Keep the user's polling cadence even when the API is unavailable.
        return
    }
    if (response.status.state != "ok" || response.resolution != "1m") {
        return
    }
    store.process(settings, range, response.points) { post(it, requireNotNull(settings.threshold)) }
}

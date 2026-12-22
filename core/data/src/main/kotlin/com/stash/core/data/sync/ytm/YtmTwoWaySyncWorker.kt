package com.stash.core.data.sync.ytm

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import java.util.concurrent.TimeUnit

/**
 * Periodic two-way YTM playlist sync. Opt-in per playlist (link row enabled);
 * no links = no network. Network-connected constraint, exponential backoff.
 * Schedule from app startup / when the first link is created.
 */
@HiltWorker
class YtmTwoWaySyncWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted params: WorkerParameters,
    private val sync: YtmTwoWaySync,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val outcomes = runCatching { sync.syncAll() }.getOrElse { return Result.retry() }
        return if (outcomes.any { it is YtmSyncOutcome.Failed }) Result.retry() else Result.success()
    }

    companion object {
        private const val UNIQUE = "ytm_two_way_sync"
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<YtmTwoWaySyncWorker>(6, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(UNIQUE, ExistingPeriodicWorkPolicy.KEEP, request)
        }
        fun cancel(context: Context) = WorkManager.getInstance(context).cancelUniqueWork(UNIQUE)
    }
}

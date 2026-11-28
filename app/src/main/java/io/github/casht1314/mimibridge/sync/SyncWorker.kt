package io.github.casht1314.mimibridge.sync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.casht1314.mimibridge.storage.SyncInterval
import io.github.casht1314.mimibridge.storage.SyncStatus
import java.util.concurrent.TimeUnit

/**
 * 后台及一次性同步 Worker，与手动同步共用同一 SyncRepository 与 Mutex 串行执行。
 */
class SyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val repository = SyncRepository(applicationContext)
        val summary = repository.syncNow()
        return when (summary.status) {
            SyncStatus.TRANSIENT_ERROR -> Result.retry()
            else -> Result.success()
        }
    }

    companion object {
        const val UNIQUE_PERIODIC_WORK = "mimi_bridge_periodic_sync"
        const val UNIQUE_MANUAL_WORK = "mimi_bridge_manual_sync"

        private val networkConstraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        /**
         * 应用后台同步周期设置：30 分钟 / 1 小时 / 3 小时 / 仅手动（取消周期任务）。
         */
        fun applyPeriodicSchedule(context: Context, interval: SyncInterval) {
            val wm = WorkManager.getInstance(context.applicationContext)
            if (interval == SyncInterval.MANUAL_ONLY) {
                wm.cancelUniqueWork(UNIQUE_PERIODIC_WORK)
                return
            }

            val request = PeriodicWorkRequestBuilder<SyncWorker>(
                interval.intervalMinutes,
                TimeUnit.MINUTES
            )
                .setConstraints(networkConstraints)
                .build()

            wm.enqueueUniquePeriodicWork(
                UNIQUE_PERIODIC_WORK,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }

        /**
         * 触发唯一一次性手动同步任务。
         */
        fun enqueueManualSync(context: Context) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(networkConstraints)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(
                    UNIQUE_MANUAL_WORK,
                    ExistingWorkPolicy.KEEP,
                    request
                )
        }

        /**
         * 取消所有已调度的周期与手动任务（用于退出登录）。
         */
        fun cancelAll(context: Context) {
            val wm = WorkManager.getInstance(context.applicationContext)
            wm.cancelUniqueWork(UNIQUE_PERIODIC_WORK)
            wm.cancelUniqueWork(UNIQUE_MANUAL_WORK)
        }
    }
}

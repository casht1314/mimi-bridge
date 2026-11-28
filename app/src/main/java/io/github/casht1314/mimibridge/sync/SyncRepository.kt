package io.github.casht1314.mimibridge.sync

import android.content.Context
import android.util.Log
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.Record
import io.github.casht1314.mimibridge.cloud.XiaomiAuthException
import io.github.casht1314.mimibridge.cloud.XiaomiCloudClient
import io.github.casht1314.mimibridge.cloud.XiaomiCloudException
import io.github.casht1314.mimibridge.cloud.XiaomiSession
import io.github.casht1314.mimibridge.health.HealthConnectAvailability
import io.github.casht1314.mimibridge.health.HealthMetric
import io.github.casht1314.mimibridge.health.HealthPermissions
import io.github.casht1314.mimibridge.health.HealthRecords
import io.github.casht1314.mimibridge.health.PreparedHealthRecord
import io.github.casht1314.mimibridge.storage.CredentialVault
import io.github.casht1314.mimibridge.storage.IdempotentLedger
import io.github.casht1314.mimibridge.storage.LedgerDecision
import io.github.casht1314.mimibridge.storage.MetricSyncCount
import io.github.casht1314.mimibridge.storage.MetricWatermarkEntity
import io.github.casht1314.mimibridge.storage.RoomSyncStateStore
import io.github.casht1314.mimibridge.storage.SyncPreferences
import io.github.casht1314.mimibridge.storage.SyncStateDatabase
import io.github.casht1314.mimibridge.storage.SyncStateStore
import io.github.casht1314.mimibridge.storage.SyncStatus
import io.github.casht1314.mimibridge.storage.SyncSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate

interface HealthRecordWriter {
    suspend fun insertRecords(records: List<Record>)
}

class HealthConnectRecordWriter(
    private val client: HealthConnectClient
) : HealthRecordWriter {
    override suspend fun insertRecords(records: List<Record>) {
        if (records.isNotEmpty()) {
            client.insertRecords(records)
        }
    }
}

data class WriteBatchResult(
    val written: Int,
    val skipped: Int,
    val failed: Int
)

/**
 * 端侧同步编排器：
 * - 通过进程级 Mutex 串行化手动与后台同步；
 * - 仅拉取并写入已授权的 Health Connect 指标；
 * - 首次回看 7 天，后续从水位重叠回看 2 天；
 * - 批量写入失败时自动降级为逐条写入。
 */
class SyncRepository(
    context: Context,
    private val vault: CredentialVault = CredentialVault(context),
    private val preferences: SyncPreferences = SyncPreferences(context),
    private val stateStore: SyncStateStore = RoomSyncStateStore(
        SyncStateDatabase.getInstance(context).syncStateDao()
    )
) {
    private val appContext = context.applicationContext
    private val ledger = IdempotentLedger(stateStore)

    private val cloudClient = XiaomiCloudClient(
        sessionManager = XiaomiSession(),
        credentialsProvider = {
            vault.load() ?: throw XiaomiAuthException.PermanentAuthFailure(
                diagCode = "MISSING_LOCAL_CREDENTIALS",
                message = "未配置小米账号凭证"
            )
        },
        onPassTokenRefreshed = { newToken ->
            vault.updatePassToken(newToken)
        }
    )

    fun clearSession() {
        cloudClient.clearSession()
    }

    suspend fun clearLocalAccountAndState() {
        syncMutex.withLock {
            cloudClient.clearSession()
            vault.clear()
            stateStore.clearAll()
        }
    }

    suspend fun syncNow(): SyncSummary = syncMutex.withLock {
        withContext(Dispatchers.IO) {
            val nowMillis = System.currentTimeMillis()
            val credentials = vault.load()
            if (credentials == null) {
                return@withContext saveSummary(
                    SyncSummary(
                        timestampMillis = nowMillis,
                        status = SyncStatus.NO_CREDENTIALS,
                        stage = "凭证检查",
                        message = "请先填写并保存小米 userId 与 passToken"
                    )
                )
            }

            if (HealthPermissions.getSdkStatus(appContext) != HealthConnectAvailability.AVAILABLE) {
                return@withContext saveSummary(
                    SyncSummary(
                        timestampMillis = nowMillis,
                        status = SyncStatus.NO_PERMISSIONS,
                        stage = "Health Connect 检查",
                        message = "当前设备 Health Connect 不可用或需要更新"
                    )
                )
            }

            val hcClient = HealthConnectClient.getOrCreate(appContext)
            val grantedPermissions = HealthPermissions.getGrantedPermissions(hcClient)
            val grantedMetrics = HealthPermissions.grantedMetrics(grantedPermissions)
            if (grantedMetrics.isEmpty()) {
                return@withContext saveSummary(
                    SyncSummary(
                        timestampMillis = nowMillis,
                        status = SyncStatus.NO_PERMISSIONS,
                        stage = "权限检查",
                        message = "尚未授予任何 Health Connect 写入权限"
                    )
                )
            }

            val writer = HealthConnectRecordWriter(hcClient)
            val accountNamespace = IdempotentLedger.sha256Hex(credentials.userId)
            val today = Instant.ofEpochMilli(nowMillis).atZone(Normalize.SHANGHAI_ZONE).toLocalDate()
            val counts = mutableListOf<MetricSyncCount>()
            var anyFailed = false

            try {
                // 1. 步数 / 距离 / 活动热量
                val activityMetrics = setOf(
                    HealthMetric.STEPS,
                    HealthMetric.DISTANCE,
                    HealthMetric.ACTIVE_CALORIES
                ).intersect(grantedMetrics)
                if (activityMetrics.isNotEmpty()) {
                    val (startSec, endSec) = computeTimeWindow(WATERMARK_ACTIVITY, today)
                    val stepsResp = cloudClient.fetchFitnessData("steps", startSec, endSec)
                    val caloriesItems = if (HealthMetric.ACTIVE_CALORIES in activityMetrics) {
                        cloudClient.fetchFitnessData("calories", startSec, endSec).items
                    } else {
                        emptyList()
                    }
                    val daily = Normalize.aggregateDailyActivity(
                        stepsRecords = stepsResp.items,
                        caloriesRecords = caloriesItems,
                        accountNamespace = accountNamespace
                    )
                    val prepared = HealthRecords.fromDailyActivity(accountNamespace, daily, activityMetrics)
                    val res = writePreparedRecordsWithFallback(prepared, ledger, writer)
                    if (res.failed > 0) anyFailed = true
                    counts.add(MetricSyncCount("步数/距离/热量", daily.size, res.written, res.skipped, res.failed))
                    if (res.failed == 0) updateWatermark(WATERMARK_ACTIVITY, today, endSec, nowMillis)
                }

                // 2. 普通心率
                if (HealthMetric.HEART_RATE in grantedMetrics) {
                    val (startSec, endSec) = computeTimeWindow(HealthMetric.HEART_RATE.metricKey, today)
                    val resp = cloudClient.fetchFitnessData("heart_rate", startSec, endSec)
                    val normalized = Normalize.normalizeHeartRateRecords(resp.items, accountNamespace)
                    val prepared = HealthRecords.fromHeartRate(accountNamespace, normalized)
                    val res = writePreparedRecordsWithFallback(prepared, ledger, writer)
                    if (res.failed > 0) anyFailed = true
                    counts.add(MetricSyncCount("心率", normalized.size, res.written, res.skipped, res.failed))
                    if (res.failed == 0) updateWatermark(HealthMetric.HEART_RATE.metricKey, today, endSec, nowMillis)
                }

                // 3. 静息心率
                if (HealthMetric.RESTING_HEART_RATE in grantedMetrics) {
                    val (startSec, endSec) = computeTimeWindow(HealthMetric.RESTING_HEART_RATE.metricKey, today)
                    val resp = cloudClient.fetchFitnessData("resting_heart_rate", startSec, endSec)
                    val normalized = Normalize.normalizeRestingHeartRateRecords(resp.items, accountNamespace)
                    val prepared = HealthRecords.fromRestingHeartRate(accountNamespace, normalized)
                    val res = writePreparedRecordsWithFallback(prepared, ledger, writer)
                    if (res.failed > 0) anyFailed = true
                    counts.add(MetricSyncCount("静息心率", normalized.size, res.written, res.skipped, res.failed))
                    if (res.failed == 0) updateWatermark(HealthMetric.RESTING_HEART_RATE.metricKey, today, endSec, nowMillis)
                }

                // 4. 睡眠
                if (HealthMetric.SLEEP in grantedMetrics) {
                    val (startSec, endSec) = computeTimeWindow(HealthMetric.SLEEP.metricKey, today)
                    val resp = cloudClient.fetchFitnessData("sleep", startSec, endSec)
                    val normalized = Normalize.normalizeSleepRecords(resp.items, accountNamespace)
                    val prepared = HealthRecords.fromSleepSessions(accountNamespace, normalized)
                    val res = writePreparedRecordsWithFallback(prepared, ledger, writer)
                    if (res.failed > 0) anyFailed = true
                    counts.add(MetricSyncCount("睡眠", normalized.size, res.written, res.skipped, res.failed))
                    if (res.failed == 0) updateWatermark(HealthMetric.SLEEP.metricKey, today, endSec, nowMillis)
                }

                // 5. 血氧
                if (HealthMetric.OXYGEN_SATURATION in grantedMetrics) {
                    val (startSec, endSec) = computeTimeWindow(HealthMetric.OXYGEN_SATURATION.metricKey, today)
                    val resp = cloudClient.fetchFitnessData("spo2", startSec, endSec)
                    val normalized = Normalize.normalizeSpO2Records(resp.items, accountNamespace)
                    val prepared = HealthRecords.fromSpO2(accountNamespace, normalized)
                    val res = writePreparedRecordsWithFallback(prepared, ledger, writer)
                    if (res.failed > 0) anyFailed = true
                    counts.add(MetricSyncCount("血氧", normalized.size, res.written, res.skipped, res.failed))
                    if (res.failed == 0) updateWatermark(HealthMetric.OXYGEN_SATURATION.metricKey, today, endSec, nowMillis)
                }

                // 6. 体重 / 体脂
                val bodyMetrics = setOf(HealthMetric.WEIGHT, HealthMetric.BODY_FAT).intersect(grantedMetrics)
                if (bodyMetrics.isNotEmpty()) {
                    val (startSec, endSec) = computeTimeWindow(WATERMARK_BODY, today)
                    val resp = cloudClient.fetchFitnessData("weight", startSec, endSec)
                    val normalized = Normalize.normalizeBodyMeasurements(resp.items, accountNamespace)
                    val prepared = HealthRecords.fromBodyMeasurements(accountNamespace, normalized, bodyMetrics)
                    val res = writePreparedRecordsWithFallback(prepared, ledger, writer)
                    if (res.failed > 0) anyFailed = true
                    counts.add(MetricSyncCount("体重/体脂", normalized.size, res.written, res.skipped, res.failed))
                    if (res.failed == 0) updateWatermark(WATERMARK_BODY, today, endSec, nowMillis)
                }

                // 7. 运动记录
                if (HealthMetric.EXERCISE in grantedMetrics) {
                    val (startSec, endSec) = computeTimeWindow(HealthMetric.EXERCISE.metricKey, today)
                    val resp = cloudClient.fetchSportRecords(startSec, endSec)
                    val normalized = Normalize.normalizeSportRecords(resp.items, accountNamespace)
                    val prepared = HealthRecords.fromSportRecords(accountNamespace, normalized)
                    val res = writePreparedRecordsWithFallback(prepared, ledger, writer)
                    if (res.failed > 0) anyFailed = true
                    counts.add(MetricSyncCount("运动", normalized.size, res.written, res.skipped, res.failed))
                    if (res.failed == 0) updateWatermark(HealthMetric.EXERCISE.metricKey, today, endSec, nowMillis)
                }

                val totalWritten = counts.sumOf { it.written }
                val totalSkipped = counts.sumOf { it.skipped }
                val totalFailed = counts.sumOf { it.failed }
                Log.i(
                    LOG_TAG,
                    "sync result=${if (anyFailed) "PARTIAL_FAILURE" else "SUCCESS"} " +
                        "metrics=${counts.size} written=$totalWritten skipped=$totalSkipped failed=$totalFailed"
                )
                val summary = if (anyFailed) {
                    SyncSummary(
                        timestampMillis = nowMillis,
                        status = SyncStatus.PARTIAL_FAILURE,
                        stage = "写入完成（部分失败）",
                        message = "已写入 $totalWritten 条，跳过 $totalSkipped 条，部分记录写入失败将在下次重试",
                        metricCounts = counts
                    )
                } else {
                    SyncSummary(
                        timestampMillis = nowMillis,
                        status = SyncStatus.SUCCESS,
                        stage = "同步完成",
                        message = "成功写入 $totalWritten 条，内容未变跳过 $totalSkipped 条",
                        metricCounts = counts
                    )
                }
                saveSummary(summary)
            } catch (_: XiaomiAuthException.VerificationRequired) {
                Log.w(LOG_TAG, "sync result=VERIFICATION_REQUIRED")
                saveSummary(
                    SyncSummary(
                        timestampMillis = nowMillis,
                        status = SyncStatus.VERIFICATION_REQUIRED,
                        stage = "二次验证",
                        message = XiaomiSession.VERIFICATION_REQUIRED_MESSAGE,
                        metricCounts = counts
                    )
                )
            } catch (e: XiaomiAuthException) {
                Log.w(LOG_TAG, "sync result=AUTH_FAILED diag=${e.diagCode}")
                saveSummary(
                    SyncSummary(
                        timestampMillis = nowMillis,
                        status = SyncStatus.AUTH_FAILED,
                        stage = "账号鉴权",
                        message = "登录授权失败 [${e.diagCode}]，请检查 userId 与最新的 passToken",
                        metricCounts = counts
                    )
                )
            } catch (e: XiaomiCloudException.TransientFailure) {
                Log.w(LOG_TAG, "sync result=TRANSIENT_ERROR")
                saveSummary(
                    SyncSummary(
                        timestampMillis = nowMillis,
                        status = SyncStatus.TRANSIENT_ERROR,
                        stage = "网络请求",
                        message = "小米云端暂时不可用或网络波动，请稍后重试",
                        metricCounts = counts
                    )
                )
            } catch (_: Exception) {
                Log.w(LOG_TAG, "sync result=UNEXPECTED_ERROR")
                saveSummary(
                    SyncSummary(
                        timestampMillis = nowMillis,
                        status = SyncStatus.TRANSIENT_ERROR,
                        stage = "同步异常",
                        message = "同步过程中发生异常，请稍后重试",
                        metricCounts = counts
                    )
                )
            }
        }
    }

    private suspend fun computeTimeWindow(watermarkKey: String, today: LocalDate): Pair<Long, Long> {
        val wm = stateStore.getWatermark(watermarkKey)
        val startDate = if (wm == null) {
            today.minusDays(INITIAL_LOOKBACK_DAYS - 1L)
        } else {
            val saved = runCatching { LocalDate.parse(wm.lastSyncedDate) }.getOrNull()
            if (saved != null) saved.minusDays(OVERLAP_DAYS) else today.minusDays(INITIAL_LOOKBACK_DAYS - 1L)
        }
        val (startSec, _) = Normalize.shanghaiDayBounds(startDate)
        val (_, endSec) = Normalize.shanghaiDayBounds(today)
        return startSec to endSec
    }

    private suspend fun updateWatermark(
        watermarkKey: String,
        today: LocalDate,
        endSec: Long,
        nowMillis: Long
    ) {
        stateStore.upsertWatermark(
            MetricWatermarkEntity(
                metricKey = watermarkKey,
                lastSyncedDate = today.toString(),
                lastSyncedEpochSec = endSec,
                updatedAtMillis = nowMillis
            )
        )
    }

    private fun saveSummary(summary: SyncSummary): SyncSummary {
        preferences.saveLastSummary(summary)
        return summary
    }

    companion object {
        private const val LOG_TAG = "MimiBridgeSync"
        private val syncMutex = Mutex()
        private const val INITIAL_LOOKBACK_DAYS = 7L
        private const val OVERLAP_DAYS = 2L
        private const val BATCH_SIZE = 100
        private const val WATERMARK_ACTIVITY = "daily_activity"
        private const val WATERMARK_BODY = "body_measurements"

        /**
         * 使用幂等账本筛选变更记录并批量写入 Health Connect；
         * 若整批写入失败则降级为逐条写入，仅在写入成功后提交账本版本。
         */
        suspend fun writePreparedRecordsWithFallback(
            preparedRecords: List<PreparedHealthRecord>,
            ledger: IdempotentLedger,
            writer: HealthRecordWriter,
            batchSize: Int = BATCH_SIZE
        ): WriteBatchResult {
            data class PendingItem(
                val prepared: PreparedHealthRecord,
                val version: Long,
                val record: Record
            )

            var skipped = 0
            val pending = mutableListOf<PendingItem>()

            for (item in preparedRecords) {
                when (val decision = ledger.prepare(item.clientRecordId, item.contentHash)) {
                    LedgerDecision.Skip -> skipped++
                    is LedgerDecision.Write -> {
                        val hcRecord = item.buildRecord(decision.clientRecordId, decision.version)
                        pending.add(PendingItem(item, decision.version, hcRecord))
                    }
                }
            }

            if (pending.isEmpty()) {
                return WriteBatchResult(written = 0, skipped = skipped, failed = 0)
            }

            var written = 0
            var failed = 0

            for (chunk in pending.chunked(batchSize)) {
                val batchSucceeded = try {
                    writer.insertRecords(chunk.map { it.record })
                    true
                } catch (_: Exception) {
                    false
                }

                if (batchSucceeded) {
                    for (entry in chunk) {
                        ledger.commit(entry.prepared.clientRecordId, entry.prepared.contentHash, entry.version)
                        written++
                    }
                } else {
                    // 批量失败时降级为逐条写入，互不影响
                    for (entry in chunk) {
                        try {
                            writer.insertRecords(listOf(entry.record))
                            ledger.commit(entry.prepared.clientRecordId, entry.prepared.contentHash, entry.version)
                            written++
                        } catch (_: Exception) {
                            failed++
                        }
                    }
                }
            }

            return WriteBatchResult(written = written, skipped = skipped, failed = failed)
        }
    }
}

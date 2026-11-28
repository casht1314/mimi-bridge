package io.github.casht1314.mimibridge

import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.StepsRecord
import io.github.casht1314.mimibridge.health.HealthMetric
import io.github.casht1314.mimibridge.health.HealthPermissions
import io.github.casht1314.mimibridge.health.HealthRecords
import io.github.casht1314.mimibridge.storage.IdempotentLedger
import io.github.casht1314.mimibridge.storage.LedgerDecision
import io.github.casht1314.mimibridge.storage.MetricWatermarkEntity
import io.github.casht1314.mimibridge.storage.RecordLedgerEntity
import io.github.casht1314.mimibridge.storage.SyncStateStore
import io.github.casht1314.mimibridge.sync.ActiveKcalSource
import io.github.casht1314.mimibridge.sync.BodyMeasurementRecord
import io.github.casht1314.mimibridge.sync.DailyActivityRecord
import io.github.casht1314.mimibridge.sync.HealthRecordWriter
import io.github.casht1314.mimibridge.sync.HeartRateSample
import io.github.casht1314.mimibridge.sync.SyncRepository
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate

class SyncAndHealthTest {

    private class InMemorySyncStateStore : SyncStateStore {
        private val watermarks = mutableMapOf<String, MetricWatermarkEntity>()
        private val ledgers = mutableMapOf<String, RecordLedgerEntity>()

        override suspend fun getWatermark(metricKey: String): MetricWatermarkEntity? = watermarks[metricKey]
        override suspend fun upsertWatermark(entity: MetricWatermarkEntity) {
            watermarks[entity.metricKey] = entity
        }
        override suspend fun getLedger(clientRecordId: String): RecordLedgerEntity? = ledgers[clientRecordId]
        override suspend fun upsertLedger(entity: RecordLedgerEntity) {
            ledgers[entity.clientRecordId] = entity
        }
        override suspend fun clearAll() {
            watermarks.clear()
            ledgers.clear()
        }
    }

    @Test
    fun idempotentLedgerHandlesFirstWriteRetrySkipAndVersionIncrement() = runTest {
        val store = InMemorySyncStateStore()
        val ledger = IdempotentLedger(store)
        val recordId = IdempotentLedger.clientRecordId("acct-1", "steps", "2031-05-17")
        val hashV1 = IdempotentLedger.sha256Hex("steps|2031-05-17|1000")
        val hashV2 = IdempotentLedger.sha256Hex("steps|2031-05-17|1500")

        // 1. 首次准备 -> version = 1
        val d1 = ledger.prepare(recordId, hashV1)
        assertEquals(LedgerDecision.Write(recordId, 1L), d1)

        // 2. 写入失败未提交，重试同内容 -> 沿用 version = 1
        val dRetry = ledger.prepare(recordId, hashV1)
        assertEquals(LedgerDecision.Write(recordId, 1L), dRetry)

        // 3. 写入成功后提交 -> 再次准备同内容跳过
        ledger.commit(recordId, hashV1, 1L)
        val dSkip = ledger.prepare(recordId, hashV1)
        assertEquals(LedgerDecision.Skip, dSkip)

        // 4. 同日数据修订（内容指纹变更） -> 递增 version = 2
        val d2 = ledger.prepare(recordId, hashV2)
        assertEquals(LedgerDecision.Write(recordId, 2L), d2)
    }

    @Test
    fun partialPermissionsFilterMetricsAndRejectInvalidHealthBounds() {
        val grantedPerms = setOf(
            HealthMetric.STEPS.writePermission,
            HealthMetric.WEIGHT.writePermission
        )
        val granted = HealthPermissions.grantedMetrics(grantedPerms)
        assertEquals(setOf(HealthMetric.STEPS, HealthMetric.WEIGHT), granted)

        // 活动记录包含步数/距离/热量，且有 0 步非法值；仅应产出有效且已授权的 STEPS
        val daily = listOf(
            DailyActivityRecord(LocalDate.of(2031, 5, 17), 5000L, 3200.0, 220.0, ActiveKcalSource.CALORIES),
            DailyActivityRecord(LocalDate.of(2031, 5, 18), 0L, 100.0, 10.0, ActiveKcalSource.STEPS)
        )
        val preparedActivity = HealthRecords.fromDailyActivity("acct-1", daily, granted)
        assertEquals(1, preparedActivity.size)
        assertEquals(HealthMetric.STEPS, preparedActivity[0].metric)

        // 体重/体脂中仅授权 WEIGHT，BODY_FAT 不应产出
        val body = listOf(
            BodyMeasurementRecord(Instant.ofEpochSecond(1936742400), weightKg = 68.0, bodyFatPercent = 18.0, zoneOffsetSeconds = 28800)
        )
        val preparedBody = HealthRecords.fromBodyMeasurements("acct-1", body, granted)
        assertEquals(1, preparedBody.size)
        assertEquals(HealthMetric.WEIGHT, preparedBody[0].metric)

        // 心率过滤越界值（0 与 301 bpm）
        val hr = listOf(
            HeartRateSample(Instant.ofEpochSecond(1936742400), bpm = 0, type = 1, zoneOffsetSeconds = 28800),
            HeartRateSample(Instant.ofEpochSecond(1936742460), bpm = 75, type = 1, zoneOffsetSeconds = 28800),
            HeartRateSample(Instant.ofEpochSecond(1936742520), bpm = 301, type = 1, zoneOffsetSeconds = 28800)
        )
        val preparedHr = HealthRecords.fromHeartRate("acct-1", hr)
        assertEquals(1, preparedHr.size)
    }

    @Test
    fun batchInsertFailureFallsBackToPerRecordWriteAndCommitsOnlySucceeded() = runTest {
        val store = InMemorySyncStateStore()
        val ledger = IdempotentLedger(store)
        val days = listOf(
            DailyActivityRecord(LocalDate.of(2031, 5, 15), 1000L, 0.0, 0.0, ActiveKcalSource.STEPS),
            DailyActivityRecord(LocalDate.of(2031, 5, 16), 2000L, 0.0, 0.0, ActiveKcalSource.STEPS),
            DailyActivityRecord(LocalDate.of(2031, 5, 17), 3000L, 0.0, 0.0, ActiveKcalSource.STEPS)
        )
        val prepared = HealthRecords.fromDailyActivity("acct-1", days, setOf(HealthMetric.STEPS))
        assertEquals(3, prepared.size)

        // 模拟整批写入失败；降级逐条写入时，第 2 条（2000 步）失败，第 1/3 条成功
        val writer = object : HealthRecordWriter {
            override suspend fun insertRecords(records: List<Record>) {
                if (records.size > 1) {
                    throw RuntimeException("Simulated batch write failure")
                }
                val single = records.single() as StepsRecord
                if (single.count == 2000L) {
                    throw RuntimeException("Simulated single record failure")
                }
            }
        }

        val firstRun = SyncRepository.writePreparedRecordsWithFallback(prepared, ledger, writer)
        assertEquals(2, firstRun.written)
        assertEquals(0, firstRun.skipped)
        assertEquals(1, firstRun.failed)

        // 第二次重试（此时全部放行）：第 1/3 条应跳过，第 2 条沿用 version=1 写入成功
        val writtenVersions = mutableListOf<Long>()
        val okWriter = object : HealthRecordWriter {
            override suspend fun insertRecords(records: List<Record>) {
                records.forEach { rec ->
                    writtenVersions.add(rec.metadata.clientRecordVersion)
                }
            }
        }
        val secondRun = SyncRepository.writePreparedRecordsWithFallback(prepared, ledger, okWriter)
        assertEquals(1, secondRun.written)
        assertEquals(2, secondRun.skipped)
        assertEquals(0, secondRun.failed)
        assertEquals(listOf(1L), writtenVersions)
        assertTrue(store.getLedger(prepared[1].clientRecordId)?.committedVersion == 1L)
    }
}

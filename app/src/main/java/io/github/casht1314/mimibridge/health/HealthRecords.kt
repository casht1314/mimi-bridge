package io.github.casht1314.mimibridge.health

import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Percentage
import io.github.casht1314.mimibridge.storage.IdempotentLedger
import io.github.casht1314.mimibridge.sync.BodyMeasurementRecord
import io.github.casht1314.mimibridge.sync.DailyActivityRecord
import io.github.casht1314.mimibridge.sync.HeartRateSample
import io.github.casht1314.mimibridge.sync.Normalize
import io.github.casht1314.mimibridge.sync.NormalizedSleepSession
import io.github.casht1314.mimibridge.sync.RestingHeartRateRecord as NormalizedRestingHeartRate
import io.github.casht1314.mimibridge.sync.SleepStageType
import io.github.casht1314.mimibridge.sync.SpO2Sample
import io.github.casht1314.mimibridge.sync.SportRecord
import java.time.ZoneOffset
import java.util.Locale

/**
 * 待写入 Health Connect 的记录包装：携带稳定幂等 ID、内容指纹及按版本延迟构造的 Record。
 */
data class PreparedHealthRecord(
    val metric: HealthMetric,
    val clientRecordId: String,
    val contentHash: String,
    val buildRecord: (clientRecordId: String, version: Long) -> Record
)

/**
 * 将 `Normalize.kt` 领域模型映射为 Health Connect Record，
 * 统一使用 `Metadata.unknownRecordingMethod(clientRecordId, clientRecordVersion)` 并过滤非法数值边界。
 */
object HealthRecords {

    private val SHANGHAI_OFFSET: ZoneOffset = ZoneOffset.ofTotalSeconds(28800)
    private const val MIN_BPM = 1
    private const val MAX_BPM = 300
    private const val MAX_WEIGHT_KG = 1000.0

    fun fromDailyActivity(
        accountNamespace: String,
        days: List<DailyActivityRecord>,
        grantedMetrics: Set<HealthMetric>
    ): List<PreparedHealthRecord> {
        val result = mutableListOf<PreparedHealthRecord>()
        for (day in days) {
            val dayKey = day.date.toString()
            val startInstant = day.date.atStartOfDay(Normalize.SHANGHAI_ZONE).toInstant()
            val endInstant = day.date.plusDays(1).atStartOfDay(Normalize.SHANGHAI_ZONE).toInstant()

            if (HealthMetric.STEPS in grantedMetrics && day.steps > 0L) {
                val id = IdempotentLedger.clientRecordId(accountNamespace, HealthMetric.STEPS.metricKey, dayKey)
                val hash = IdempotentLedger.sha256Hex("steps|$dayKey|${day.steps}")
                result.add(
                    PreparedHealthRecord(HealthMetric.STEPS, id, hash) { recordId, version ->
                        StepsRecord(
                            startTime = startInstant,
                            startZoneOffset = SHANGHAI_OFFSET,
                            endTime = endInstant,
                            endZoneOffset = SHANGHAI_OFFSET,
                            count = day.steps,
                            metadata = metadata(recordId, version)
                        )
                    }
                )
            }

            if (HealthMetric.DISTANCE in grantedMetrics && day.distanceMeters > 0.0) {
                val id = IdempotentLedger.clientRecordId(accountNamespace, HealthMetric.DISTANCE.metricKey, dayKey)
                val hash = IdempotentLedger.sha256Hex("distance|$dayKey|${day.distanceMeters}")
                result.add(
                    PreparedHealthRecord(HealthMetric.DISTANCE, id, hash) { recordId, version ->
                        DistanceRecord(
                            startTime = startInstant,
                            startZoneOffset = SHANGHAI_OFFSET,
                            endTime = endInstant,
                            endZoneOffset = SHANGHAI_OFFSET,
                            distance = Length.meters(day.distanceMeters),
                            metadata = metadata(recordId, version)
                        )
                    }
                )
            }

            if (HealthMetric.ACTIVE_CALORIES in grantedMetrics && day.activeKcal > 0.0) {
                val id = IdempotentLedger.clientRecordId(accountNamespace, HealthMetric.ACTIVE_CALORIES.metricKey, dayKey)
                val hash = IdempotentLedger.sha256Hex("calories|$dayKey|${day.activeKcal}|${day.activeKcalSource.wireName}")
                result.add(
                    PreparedHealthRecord(HealthMetric.ACTIVE_CALORIES, id, hash) { recordId, version ->
                        ActiveCaloriesBurnedRecord(
                            startTime = startInstant,
                            startZoneOffset = SHANGHAI_OFFSET,
                            endTime = endInstant,
                            endZoneOffset = SHANGHAI_OFFSET,
                            energy = Energy.kilocalories(day.activeKcal),
                            metadata = metadata(recordId, version)
                        )
                    }
                )
            }
        }
        return result
    }

    fun fromHeartRate(
        accountNamespace: String,
        samples: List<HeartRateSample>
    ): List<PreparedHealthRecord> {
        return samples.mapNotNull { sample ->
            if (sample.bpm !in MIN_BPM..MAX_BPM) return@mapNotNull null
            val sourceKey = sample.time.epochSecond.toString()
            val id = IdempotentLedger.clientRecordId(accountNamespace, HealthMetric.HEART_RATE.metricKey, sourceKey)
            val hash = IdempotentLedger.sha256Hex("hr|$sourceKey|${sample.bpm}|${sample.zoneOffsetSeconds}")
            val offset = toZoneOffset(sample.zoneOffsetSeconds)
            PreparedHealthRecord(HealthMetric.HEART_RATE, id, hash) { recordId, version ->
                HeartRateRecord(
                    startTime = sample.time,
                    startZoneOffset = offset,
                    endTime = sample.time.plusSeconds(1L),
                    endZoneOffset = offset,
                    samples = listOf(HeartRateRecord.Sample(time = sample.time, beatsPerMinute = sample.bpm.toLong())),
                    metadata = metadata(recordId, version)
                )
            }
        }
    }

    fun fromRestingHeartRate(
        accountNamespace: String,
        records: List<NormalizedRestingHeartRate>
    ): List<PreparedHealthRecord> {
        return records.mapNotNull { rec ->
            if (rec.bpm !in MIN_BPM..MAX_BPM) return@mapNotNull null
            val dayKey = rec.statDate.toString()
            val id = IdempotentLedger.clientRecordId(accountNamespace, HealthMetric.RESTING_HEART_RATE.metricKey, dayKey)
            val hash = IdempotentLedger.sha256Hex("rhr|$dayKey|${rec.measuredAt.epochSecond}|${rec.bpm}|${rec.zoneOffsetSeconds}")
            val offset = toZoneOffset(rec.zoneOffsetSeconds)
            PreparedHealthRecord(HealthMetric.RESTING_HEART_RATE, id, hash) { recordId, version ->
                RestingHeartRateRecord(
                    time = rec.measuredAt,
                    zoneOffset = offset,
                    beatsPerMinute = rec.bpm.toLong(),
                    metadata = metadata(recordId, version)
                )
            }
        }
    }

    fun fromSleepSessions(
        accountNamespace: String,
        sessions: List<NormalizedSleepSession>
    ): List<PreparedHealthRecord> {
        return sessions.mapNotNull { session ->
            if (!session.endTime.isAfter(session.startTime)) return@mapNotNull null
            val sourceKey = "${session.startTime.epochSecond}-${session.endTime.epochSecond}"
            val stagesSig = session.stages.joinToString(",") {
                "${it.stage.code}:${it.startTime.epochSecond}-${it.endTime.epochSecond}"
            }
            val id = IdempotentLedger.clientRecordId(accountNamespace, HealthMetric.SLEEP.metricKey, sourceKey)
            val hash = IdempotentLedger.sha256Hex("sleep|$sourceKey|${session.zoneOffsetSeconds}|$stagesSig")
            val offset = toZoneOffset(session.zoneOffsetSeconds)
            val hcStages = session.stages.map { stage ->
                SleepSessionRecord.Stage(
                    startTime = stage.startTime,
                    endTime = stage.endTime,
                    stage = when (stage.stage) {
                        SleepStageType.DEEP -> SleepSessionRecord.STAGE_TYPE_DEEP
                        SleepStageType.LIGHT -> SleepSessionRecord.STAGE_TYPE_LIGHT
                        SleepStageType.REM -> SleepSessionRecord.STAGE_TYPE_REM
                        SleepStageType.AWAKE -> SleepSessionRecord.STAGE_TYPE_AWAKE
                    }
                )
            }
            PreparedHealthRecord(HealthMetric.SLEEP, id, hash) { recordId, version ->
                SleepSessionRecord(
                    startTime = session.startTime,
                    startZoneOffset = offset,
                    endTime = session.endTime,
                    endZoneOffset = offset,
                    metadata = metadata(recordId, version),
                    stages = hcStages
                )
            }
        }
    }

    fun fromSpO2(
        accountNamespace: String,
        samples: List<SpO2Sample>
    ): List<PreparedHealthRecord> {
        return samples.mapNotNull { sample ->
            if (sample.percentage <= 0.0 || sample.percentage > 100.0) return@mapNotNull null
            val sourceKey = sample.time.epochSecond.toString()
            val id = IdempotentLedger.clientRecordId(accountNamespace, HealthMetric.OXYGEN_SATURATION.metricKey, sourceKey)
            val hash = IdempotentLedger.sha256Hex("spo2|$sourceKey|${sample.percentage}|${sample.zoneOffsetSeconds}")
            val offset = toZoneOffset(sample.zoneOffsetSeconds)
            PreparedHealthRecord(HealthMetric.OXYGEN_SATURATION, id, hash) { recordId, version ->
                OxygenSaturationRecord(
                    time = sample.time,
                    zoneOffset = offset,
                    percentage = Percentage(sample.percentage),
                    metadata = metadata(recordId, version)
                )
            }
        }
    }

    fun fromBodyMeasurements(
        accountNamespace: String,
        records: List<BodyMeasurementRecord>,
        grantedMetrics: Set<HealthMetric>
    ): List<PreparedHealthRecord> {
        val result = mutableListOf<PreparedHealthRecord>()
        for (rec in records) {
            val sourceKey = rec.time.epochSecond.toString()
            val offset = toZoneOffset(rec.zoneOffsetSeconds)

            val weightKg = rec.weightKg
            if (HealthMetric.WEIGHT in grantedMetrics && weightKg != null && weightKg > 0.0 && weightKg <= MAX_WEIGHT_KG) {
                val id = IdempotentLedger.clientRecordId(accountNamespace, HealthMetric.WEIGHT.metricKey, sourceKey)
                val hash = IdempotentLedger.sha256Hex("weight|$sourceKey|$weightKg|${rec.zoneOffsetSeconds}")
                result.add(
                    PreparedHealthRecord(HealthMetric.WEIGHT, id, hash) { recordId, version ->
                        WeightRecord(
                            time = rec.time,
                            zoneOffset = offset,
                            weight = Mass.kilograms(weightKg),
                            metadata = metadata(recordId, version)
                        )
                    }
                )
            }

            val fatPct = rec.bodyFatPercent
            if (HealthMetric.BODY_FAT in grantedMetrics && fatPct != null && fatPct > 0.0 && fatPct <= 100.0) {
                val id = IdempotentLedger.clientRecordId(accountNamespace, HealthMetric.BODY_FAT.metricKey, sourceKey)
                val hash = IdempotentLedger.sha256Hex("body_fat|$sourceKey|$fatPct|${rec.zoneOffsetSeconds}")
                result.add(
                    PreparedHealthRecord(HealthMetric.BODY_FAT, id, hash) { recordId, version ->
                        BodyFatRecord(
                            time = rec.time,
                            zoneOffset = offset,
                            percentage = Percentage(fatPct),
                            metadata = metadata(recordId, version)
                        )
                    }
                )
            }
        }
        return result
    }

    fun fromSportRecords(
        accountNamespace: String,
        records: List<SportRecord>
    ): List<PreparedHealthRecord> {
        return records.mapNotNull { rec ->
            if (!rec.endTime.isAfter(rec.startTime)) return@mapNotNull null
            val sourceKey = "${rec.startTime.epochSecond}-${rec.endTime.epochSecond}"
            val exerciseType = mapExerciseType(rec.category, rec.sportType)
            val id = IdempotentLedger.clientRecordId(accountNamespace, HealthMetric.EXERCISE.metricKey, sourceKey)
            val hash = IdempotentLedger.sha256Hex(
                "sport|$sourceKey|$exerciseType|${rec.durationSeconds}|${rec.distanceMeters}|${rec.caloriesKcal}"
            )
            val offset = toZoneOffset(rec.zoneOffsetSeconds)
            PreparedHealthRecord(HealthMetric.EXERCISE, id, hash) { recordId, version ->
                ExerciseSessionRecord(
                    startTime = rec.startTime,
                    startZoneOffset = offset,
                    endTime = rec.endTime,
                    endZoneOffset = offset,
                    metadata = metadata(recordId, version),
                    exerciseType = exerciseType
                )
            }
        }
    }

    private fun metadata(clientRecordId: String, version: Long): Metadata =
        Metadata.unknownRecordingMethod(
            clientRecordId = clientRecordId,
            clientRecordVersion = version
        )

    private fun toZoneOffset(offsetSeconds: Int?): ZoneOffset? {
        if (offsetSeconds == null) return null
        return if (offsetSeconds in ZoneOffset.MIN.totalSeconds..ZoneOffset.MAX.totalSeconds) {
            ZoneOffset.ofTotalSeconds(offsetSeconds)
        } else {
            null
        }
    }

    internal fun mapExerciseType(category: String?, sportType: Int?): Int {
        val norm = category?.lowercase(Locale.US).orEmpty()
        return when {
            "treadmill" in norm || "indoor_run" in norm -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL
            "run" in norm -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING
            "walk" in norm -> ExerciseSessionRecord.EXERCISE_TYPE_WALKING
            "hik" in norm || "climb" in norm -> ExerciseSessionRecord.EXERCISE_TYPE_HIKING
            "cycl" in norm || "bike" in norm || "riding" in norm -> ExerciseSessionRecord.EXERCISE_TYPE_BIKING
            "swim" in norm -> ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL
            "yoga" in norm -> ExerciseSessionRecord.EXERCISE_TYPE_YOGA
            "badminton" in norm -> ExerciseSessionRecord.EXERCISE_TYPE_BADMINTON
            "basketball" in norm -> ExerciseSessionRecord.EXERCISE_TYPE_BASKETBALL
            "football" in norm || "soccer" in norm -> ExerciseSessionRecord.EXERCISE_TYPE_SOCCER
            "tennis" in norm -> ExerciseSessionRecord.EXERCISE_TYPE_TENNIS
            "rope" in norm || "jump" in norm -> ExerciseSessionRecord.EXERCISE_TYPE_CALISTHENICS
            "strength" in norm || "weight" in norm -> ExerciseSessionRecord.EXERCISE_TYPE_WEIGHTLIFTING
            sportType == 1 -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING
            sportType == 2 -> ExerciseSessionRecord.EXERCISE_TYPE_WALKING
            sportType == 3 -> ExerciseSessionRecord.EXERCISE_TYPE_BIKING
            sportType == 4 -> ExerciseSessionRecord.EXERCISE_TYPE_SWIMMING_POOL
            else -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT
        }
    }
}

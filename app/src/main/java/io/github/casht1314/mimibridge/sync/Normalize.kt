package io.github.casht1314.mimibridge.sync

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

enum class ActiveKcalSource(val wireName: String) {
    STEPS("steps"),
    CALORIES("calories")
}

data class DailyActivityRecord(
    val date: LocalDate,
    val steps: Long,
    val distanceMeters: Double,
    val activeKcal: Double,
    val activeKcalSource: ActiveKcalSource
)

enum class SleepStageType(val code: Int, val wireName: String) {
    DEEP(2, "deep"),
    LIGHT(3, "light"),
    REM(4, "rem"),
    AWAKE(5, "awake");

    companion object {
        fun fromCode(code: Int): SleepStageType? = entries.firstOrNull { it.code == code }
    }
}

data class SleepStage(
    val startTime: Instant,
    val endTime: Instant,
    val stage: SleepStageType
)

data class NormalizedSleepSession(
    val startTime: Instant,
    val endTime: Instant,
    val zoneOffsetSeconds: Int?,
    val sessionMinutes: Long,
    val asleepMinutes: Int?,
    val awakeMinutes: Int?,
    val inBedSeconds: Long?,
    val inBedMinutes: Long?,
    val stages: List<SleepStage>
)

data class HeartRateSample(
    val time: Instant,
    val bpm: Int,
    val type: Int?,
    val zoneOffsetSeconds: Int?
)

data class RestingHeartRateRecord(
    val statDate: LocalDate,
    val measuredAt: Instant,
    val bpm: Int,
    val zoneOffsetSeconds: Int?
)

data class BodyMeasurementRecord(
    val time: Instant,
    val weightKg: Double?,
    val bodyFatPercent: Double?,
    val zoneOffsetSeconds: Int?
)

data class SpO2Sample(
    val time: Instant,
    val percentage: Double,
    val zoneOffsetSeconds: Int?
)

data class SportRecord(
    val startTime: Instant,
    val endTime: Instant,
    val durationSeconds: Long,
    val distanceMeters: Double?,
    val caloriesKcal: Double?,
    val avgHeartRate: Int?,
    val maxHeartRate: Int?,
    val category: String?,
    val sportType: Int?,
    val zoneOffsetSeconds: Int?
)

/**
 * 小米云端原始健康记录的解析、去重与自然日/领域模型归一化。
 */
object Normalize {

    val SHANGHAI_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

    private val VERIFIED_ID_KEYS = listOf("record_id", "data_id", "id")

    /**
     * 按上海自然日生成当天 00:00:00 至 23:59:59 的 Unix 秒边界。
     */
    fun shanghaiDayBounds(date: LocalDate): Pair<Long, Long> {
        val start = date.atStartOfDay(SHANGHAI_ZONE).toEpochSecond()
        val end = date.plusDays(1).atStartOfDay(SHANGHAI_ZONE).toEpochSecond() - 1L
        return start to end
    }

    /**
     * 统一解析原始记录的 `value` 字段，兼容对象与 JSON 字符串两种形态。
     */
    fun parseValueObject(element: JsonElement?): JsonObject? {
        if (element == null || element.isJsonNull) return null
        if (element.isJsonObject) return element.asJsonObject
        if (element.isJsonPrimitive && element.asJsonPrimitive.isString) {
            val raw = element.asString.trim()
            if (raw.isEmpty()) return null
            return try {
                val parsed = JsonParser.parseString(raw)
                if (parsed.isJsonObject) parsed.asJsonObject else null
            } catch (_: Exception) {
                null
            }
        }
        return null
    }

    /**
     * 将分页拉取的 `steps` 原始记录与独立 `calories` 记录去重并按上海自然日聚合。
     * 独立 `calories` 有有效日值时覆盖当天的 `steps.calories` 回退口径。
     */
    fun aggregateDailyActivity(
        stepsRecords: List<JsonObject>,
        caloriesRecords: List<JsonObject> = emptyList(),
        accountNamespace: String = "default"
    ): List<DailyActivityRecord> {
        val dedupedSteps = deduplicateRawRecords(
            records = stepsRecords,
            accountNamespace = accountNamespace,
            defaultRawKey = "steps"
        ) { rec, value ->
            val steps = value.optionalLong("steps") ?: 0L
            val distance = value.optionalDouble("distance") ?: 0.0
            val calories = value.optionalDouble("calories") ?: 0.0
            val time = rec.optionalLong("time") ?: 0L
            "steps:$time:$steps:$distance:$calories"
        }

        val dedupedCalories = deduplicateRawRecords(
            records = caloriesRecords,
            accountNamespace = accountNamespace,
            defaultRawKey = "calories"
        ) { rec, value ->
            val calories = value.optionalDouble("calories") ?: 0.0
            val time = rec.optionalLong("time") ?: 0L
            "calories:$time:$calories"
        }

        data class DayAccumulator(
            var steps: Long = 0L,
            var distanceMeters: Double = 0.0,
            var stepsCalories: Double = 0.0,
            var explicitCalories: Double = 0.0,
            var hasExplicitCalories: Boolean = false
        )

        val byDate = sortedMapOf<LocalDate, DayAccumulator>()

        for ((rec, value) in dedupedSteps) {
            val epochSec = rec.optionalLong("time") ?: continue
            val date = Instant.ofEpochSecond(epochSec).atZone(SHANGHAI_ZONE).toLocalDate()
            val acc = byDate.getOrPut(date) { DayAccumulator() }
            acc.steps += (value.optionalLong("steps") ?: 0L).coerceAtLeast(0L)
            acc.distanceMeters += (value.optionalDouble("distance") ?: 0.0).coerceAtLeast(0.0)
            acc.stepsCalories += (value.optionalDouble("calories") ?: 0.0).coerceAtLeast(0.0)
        }

        for ((rec, value) in dedupedCalories) {
            val epochSec = rec.optionalLong("time") ?: continue
            val kcal = value.optionalDouble("calories") ?: continue
            if (kcal < 0.0) continue
            val date = Instant.ofEpochSecond(epochSec).atZone(SHANGHAI_ZONE).toLocalDate()
            val acc = byDate.getOrPut(date) { DayAccumulator() }
            acc.explicitCalories += kcal
            acc.hasExplicitCalories = true
        }

        return byDate.map { (date, acc) ->
            val useExplicit = acc.hasExplicitCalories && acc.explicitCalories > 0.0
            DailyActivityRecord(
                date = date,
                steps = acc.steps,
                distanceMeters = acc.distanceMeters,
                activeKcal = if (useExplicit) acc.explicitCalories else acc.stepsCalories,
                activeKcalSource = if (useExplicit) ActiveKcalSource.CALORIES else ActiveKcalSource.STEPS
            )
        }
    }

    /**
     * 解析并归一化睡眠记录：
     * - 起点依次取 `bedtime`、`device_bedtime`、`bed_timestamp`；
     * - 终点依次取 `wake_up_time`、`device_wake_up_time`、`out_bed_timestamp`、外层 `time`；
     * - 严格校验 `items[]` 四阶段（2/3/4/5）起止边界与非重叠约束，不伪造缺失分期；
     * - 统计分钟与在床秒数分开建模。
     */
    fun normalizeSleepRecords(
        records: List<JsonObject>,
        accountNamespace: String = "default"
    ): List<NormalizedSleepSession> {
        val deduped = deduplicateRawRecords(
            records = records,
            accountNamespace = accountNamespace,
            defaultRawKey = "sleep",
            intervalIdentityExtractor = { rec, value ->
                val start = extractSleepStart(value)
                val end = extractSleepEnd(rec, value)
                if (start != null && end != null) "$start-$end" else null
            }
        ) { rec, value ->
            val start = extractSleepStart(value)
            val end = extractSleepEnd(rec, value)
            val duration = value.optionalInt("duration")
            val awake = value.optionalInt("sleep_awake_duration")
            val bed = value.optionalLong("bed_duration")
            "sleep:$start:$end:$duration:$awake:$bed"
        }

        val sessions = mutableListOf<NormalizedSleepSession>()
        for ((rec, value) in deduped) {
            val startSec = extractSleepStart(value) ?: continue
            val endSec = extractSleepEnd(rec, value) ?: continue
            if (endSec <= startSec) continue

            val stages = parseValidatedSleepStages(value.get("items"), startSec, endSec)
            val bedDurationSec = value.optionalLong("bed_duration")?.takeIf { it >= 0L }

            sessions.add(
                NormalizedSleepSession(
                    startTime = Instant.ofEpochSecond(startSec),
                    endTime = Instant.ofEpochSecond(endSec),
                    zoneOffsetSeconds = rec.optionalInt("zone_offset"),
                    sessionMinutes = (endSec - startSec) / 60L,
                    asleepMinutes = value.optionalInt("duration")?.takeIf { it >= 0 },
                    awakeMinutes = value.optionalInt("sleep_awake_duration")?.takeIf { it >= 0 },
                    inBedSeconds = bedDurationSec,
                    inBedMinutes = bedDurationSec?.div(60L),
                    stages = stages
                )
            )
        }
        return sessions.sortedBy { it.startTime }
    }

    /**
     * 解析普通心率记录：取 `bpm`、`type` 与外层 `time`。
     */
    fun normalizeHeartRateRecords(
        records: List<JsonObject>,
        accountNamespace: String = "default"
    ): List<HeartRateSample> {
        val deduped = deduplicateRawRecords(
            records = records,
            accountNamespace = accountNamespace,
            defaultRawKey = "heart_rate"
        ) { rec, value ->
            "hr:${rec.optionalLong("time")}:${value.optionalInt("bpm")}:${value.optionalInt("type")}"
        }

        return deduped.mapNotNull { (rec, value) ->
            val timeSec = rec.optionalLong("time") ?: return@mapNotNull null
            val bpm = value.optionalInt("bpm")?.takeIf { it > 0 } ?: return@mapNotNull null
            HeartRateSample(
                time = Instant.ofEpochSecond(timeSec),
                bpm = bpm,
                type = value.optionalInt("type"),
                zoneOffsetSeconds = rec.optionalInt("zone_offset")
            )
        }.sortedBy { it.time }
    }

    /**
     * 解析静息心率记录：取原厂 `bpm` 与 `date_time`（缺失时回退外层 `time`），
     * 统计日与测量时刻分开建模，按 `statDate` 归并同日多条记录（优先保留 `update_time` / `measuredAt` 最新者）。
     */
    fun normalizeRestingHeartRateRecords(
        records: List<JsonObject>,
        accountNamespace: String = "default"
    ): List<RestingHeartRateRecord> {
        val deduped = deduplicateRawRecords(
            records = records,
            accountNamespace = accountNamespace,
            defaultRawKey = "resting_heart_rate"
        ) { rec, value ->
            val ts = value.optionalLong("date_time") ?: rec.optionalLong("time")
            "rhr:$ts:${value.optionalInt("bpm")}"
        }

        data class Candidate(
            val record: RestingHeartRateRecord,
            val updateTime: Long?
        )

        val byDate = sortedMapOf<LocalDate, Candidate>()
        for ((rec, value) in deduped) {
            val measuredSec = value.optionalLong("date_time")
                ?: rec.optionalLong("time")
                ?: continue
            val statRefSec = rec.optionalLong("time") ?: measuredSec
            val bpm = value.optionalInt("bpm")?.takeIf { it > 0 } ?: continue
            val statDate = Instant.ofEpochSecond(statRefSec).atZone(SHANGHAI_ZONE).toLocalDate()
            val updateTime = rec.optionalLong("update_time") ?: value.optionalLong("update_time")
            val candidate = Candidate(
                record = RestingHeartRateRecord(
                    statDate = statDate,
                    measuredAt = Instant.ofEpochSecond(measuredSec),
                    bpm = bpm,
                    zoneOffsetSeconds = rec.optionalInt("zone_offset")
                ),
                updateTime = updateTime
            )

            val existing = byDate[statDate]
            if (existing == null || isNewerRestingCandidate(candidate.updateTime, candidate.record.measuredAt, existing.updateTime, existing.record.measuredAt)) {
                byDate[statDate] = candidate
            }
        }
        return byDate.values.map { it.record }
    }

    private fun isNewerRestingCandidate(
        newUpdateTime: Long?,
        newMeasuredAt: Instant,
        oldUpdateTime: Long?,
        oldMeasuredAt: Instant
    ): Boolean {
        if (newUpdateTime != null && oldUpdateTime != null && newUpdateTime != oldUpdateTime) {
            return newUpdateTime > oldUpdateTime
        }
        if (newUpdateTime != null && oldUpdateTime == null) return true
        if (newUpdateTime == null && oldUpdateTime != null) return false
        return newMeasuredAt.isAfter(oldMeasuredAt)
    }

    /**
     * 解析体重与体脂记录：`weight`（kg）与 `body_fat_rate`（百分数）可独立存在。
     */
    fun normalizeBodyMeasurements(
        records: List<JsonObject>,
        accountNamespace: String = "default"
    ): List<BodyMeasurementRecord> {
        val deduped = deduplicateRawRecords(
            records = records,
            accountNamespace = accountNamespace,
            defaultRawKey = "weight"
        ) { rec, value ->
            "body:${rec.optionalLong("time")}:${value.optionalDouble("weight")}:${value.optionalDouble("body_fat_rate")}"
        }

        return deduped.mapNotNull { (rec, value) ->
            val timeSec = rec.optionalLong("time") ?: return@mapNotNull null
            val weightKg = value.optionalDouble("weight")?.takeIf { it > 0.0 }
            val bodyFatPercent = value.optionalDouble("body_fat_rate")?.takeIf { it in 0.0..100.0 }
            if (weightKg == null && bodyFatPercent == null) return@mapNotNull null
            BodyMeasurementRecord(
                time = Instant.ofEpochSecond(timeSec),
                weightKg = weightKg,
                bodyFatPercent = bodyFatPercent,
                zoneOffsetSeconds = rec.optionalInt("zone_offset")
            )
        }.sortedBy { it.time }
    }

    /**
     * 解析血氧记录：取 `spo2` 或 `value`（百分数）。
     */
    fun normalizeSpO2Records(
        records: List<JsonObject>,
        accountNamespace: String = "default"
    ): List<SpO2Sample> {
        val deduped = deduplicateRawRecords(
            records = records,
            accountNamespace = accountNamespace,
            defaultRawKey = "spo2"
        ) { rec, value ->
            val pct = value.optionalDouble("spo2") ?: value.optionalDouble("value")
            "spo2:${rec.optionalLong("time")}:$pct"
        }

        return deduped.mapNotNull { (rec, value) ->
            val timeSec = rec.optionalLong("time") ?: return@mapNotNull null
            val pct = (value.optionalDouble("spo2") ?: value.optionalDouble("value"))
                ?.takeIf { it in 0.0..100.0 }
                ?: return@mapNotNull null
            SpO2Sample(
                time = Instant.ofEpochSecond(timeSec),
                percentage = pct,
                zoneOffsetSeconds = rec.optionalInt("zone_offset")
            )
        }.sortedBy { it.time }
    }

    /**
     * 解析运动记录：类别优先外层 `category`、`key`，其次 `sport_type`。
     */
    fun normalizeSportRecords(
        records: List<JsonObject>,
        accountNamespace: String = "default"
    ): List<SportRecord> {
        val deduped = deduplicateRawRecords(
            records = records,
            accountNamespace = accountNamespace,
            defaultRawKey = "sport",
            allowFlatRecord = true,
            intervalIdentityExtractor = { rec, value ->
                val start = rec.optionalLong("start_time") ?: value.optionalLong("start_time")
                val end = rec.optionalLong("end_time") ?: value.optionalLong("end_time")
                if (start != null && end != null) "$start-$end" else null
            }
        ) { rec, value ->
            val start = rec.optionalLong("start_time") ?: value.optionalLong("start_time")
            val end = rec.optionalLong("end_time") ?: value.optionalLong("end_time")
            val duration = value.optionalLong("duration") ?: rec.optionalLong("duration")
            val calories = value.optionalDouble("calories")
                ?: value.optionalDouble("total_cal")
                ?: rec.optionalDouble("calories")
                ?: rec.optionalDouble("total_cal")
            val category = rec.optionalString("category") ?: rec.optionalString("key")
            "sport:$start:$end:$duration:$calories:$category"
        }

        return deduped.mapNotNull { (rec, value) ->
            val startSec = rec.optionalLong("start_time")
                ?: value.optionalLong("start_time")
                ?: return@mapNotNull null
            val rawDuration = value.optionalLong("duration") ?: rec.optionalLong("duration")
            val endSec = rec.optionalLong("end_time")
                ?: value.optionalLong("end_time")
                ?: rawDuration?.let { startSec + it }
                ?: return@mapNotNull null
            if (endSec <= startSec) return@mapNotNull null

            val durationSec = rawDuration?.takeIf { it > 0L } ?: (endSec - startSec)
            val distance = value.optionalDouble("distance") ?: rec.optionalDouble("distance")
            val calories = value.optionalDouble("calories")
                ?: value.optionalDouble("total_cal")
                ?: rec.optionalDouble("calories")
                ?: rec.optionalDouble("total_cal")
            val avgHrm = value.optionalInt("avg_hrm") ?: rec.optionalInt("avg_hrm")
            val maxHrm = value.optionalInt("max_hrm") ?: rec.optionalInt("max_hrm")
            val sportType = value.optionalInt("sport_type") ?: rec.optionalInt("sport_type")
            val category = rec.optionalString("category")
                ?: rec.optionalString("key")
                ?: sportType?.toString()

            SportRecord(
                startTime = Instant.ofEpochSecond(startSec),
                endTime = Instant.ofEpochSecond(endSec),
                durationSeconds = durationSec,
                distanceMeters = distance?.takeIf { it >= 0.0 },
                caloriesKcal = calories?.takeIf { it >= 0.0 },
                avgHeartRate = avgHrm?.takeIf { it > 0 },
                maxHeartRate = maxHrm?.takeIf { it > 0 },
                category = category,
                sportType = sportType,
                zoneOffsetSeconds = rec.optionalInt("zone_offset") ?: value.optionalInt("zone_offset")
            )
        }.sortedBy { it.startTime }
    }

    /**
     * 对分页原始记录执行去重：
     * 1. 优先使用已验证的源记录 ID（绝不单独使用 `sid` 作为唯一键）；
     * 2. 否则构造 `accountNamespace + rawKey + sid + time + interval` 复合身份键；
     * 3. 存在可比较的 `update_time` 时选择更新版本；否则仅折叠语义相同的规范化记录。
     */
    private fun deduplicateRawRecords(
        records: List<JsonObject>,
        accountNamespace: String,
        defaultRawKey: String,
        allowFlatRecord: Boolean = false,
        intervalIdentityExtractor: ((JsonObject, JsonObject) -> String?)? = null,
        semanticFingerprint: (JsonObject, JsonObject) -> String
    ): List<Pair<JsonObject, JsonObject>> {
        data class Entry(
            val record: JsonObject,
            val value: JsonObject,
            val updateTime: Long?
        )

        val selected = LinkedHashMap<String, Entry>()

        for (rec in records) {
            val value = parseValueObject(rec.get("value"))
                ?: if (allowFlatRecord) rec else continue

            val rawKey = rec.optionalString("key") ?: defaultRawKey
            val verifiedId = extractVerifiedSourceId(rec, value)
            val updateTime = rec.optionalLong("update_time") ?: value.optionalLong("update_time")
            val fingerprint = semanticFingerprint(rec, value)

            val dedupKey = if (verifiedId != null) {
                "id:$accountNamespace:$rawKey:$verifiedId"
            } else {
                val did = (rec.optionalString("did") ?: value.optionalString("did")).orEmpty()
                val sid = rec.optionalString("sid").orEmpty()
                val time = rec.optionalLong("time")
                    ?: rec.optionalLong("start_time")
                    ?: value.optionalLong("start_time")
                val interval = intervalIdentityExtractor?.invoke(rec, value)
                if (time != null || interval != null) {
                    val baseIdentity = "comp:$accountNamespace:$rawKey:$did:$sid:${time ?: ""}:${interval ?: ""}"
                    if (updateTime != null) baseIdentity else "$baseIdentity|$fingerprint"
                } else {
                    "sem:$accountNamespace:$rawKey:$fingerprint"
                }
            }

            val existing = selected[dedupKey]
            if (existing == null) {
                selected[dedupKey] = Entry(rec, value, updateTime)
            } else if (updateTime != null && (existing.updateTime == null || updateTime > existing.updateTime)) {
                selected[dedupKey] = Entry(rec, value, updateTime)
            }
        }

        return selected.values.map { it.record to it.value }
    }

    private fun extractVerifiedSourceId(rec: JsonObject, value: JsonObject): String? {
        for (k in VERIFIED_ID_KEYS) {
            rec.optionalString(k)?.let { return it }
            value.optionalString(k)?.let { return it }
        }
        return null
    }

    private fun extractSleepStart(value: JsonObject): Long? =
        value.optionalLong("bedtime")
            ?: value.optionalLong("device_bedtime")
            ?: value.optionalLong("bed_timestamp")

    private fun extractSleepEnd(rec: JsonObject, value: JsonObject): Long? =
        value.optionalLong("wake_up_time")
            ?: value.optionalLong("device_wake_up_time")
            ?: value.optionalLong("out_bed_timestamp")
            ?: rec.optionalLong("time")

    /**
     * 校验睡眠分期：拒绝未知编码、起止倒置、越界（超出 [sessionStartSec, sessionEndSec]）及重叠分期。
     * 缺失真实分期数据时返回空列表，绝不伪造时间轴。
     */
    private fun parseValidatedSleepStages(
        itemsElement: JsonElement?,
        sessionStartSec: Long,
        sessionEndSec: Long
    ): List<SleepStage> {
        if (itemsElement == null || !itemsElement.isJsonArray) return emptyList()

        val candidates = mutableListOf<SleepStage>()
        for (elem in itemsElement.asJsonArray) {
            if (!elem.isJsonObject) continue
            val item = elem.asJsonObject
            val stateCode = item.optionalInt("state") ?: continue
            val stageType = SleepStageType.fromCode(stateCode) ?: continue
            val startSec = item.optionalLong("start_time") ?: continue
            val endSec = item.optionalLong("end_time") ?: continue
            if (endSec <= startSec) continue
            if (startSec < sessionStartSec || endSec > sessionEndSec) continue

            candidates.add(
                SleepStage(
                    startTime = Instant.ofEpochSecond(startSec),
                    endTime = Instant.ofEpochSecond(endSec),
                    stage = stageType
                )
            )
        }

        if (candidates.isEmpty()) return emptyList()

        val sorted = candidates.sortedWith(compareBy<SleepStage> { it.startTime }.thenBy { it.endTime })
        val nonOverlapping = mutableListOf<SleepStage>()
        for (stage in sorted) {
            val prev = nonOverlapping.lastOrNull()
            if (prev != null && stage.startTime.isBefore(prev.endTime)) {
                // 拒绝重叠分期
                continue
            }
            nonOverlapping.add(stage)
        }
        return nonOverlapping
    }

    private fun JsonObject.optionalString(key: String): String? {
        val elem = get(key) ?: return null
        if (elem.isJsonNull || !elem.isJsonPrimitive) return null
        return elem.asString.takeIf { it.isNotBlank() }
    }

    private fun JsonObject.optionalLong(key: String): Long? {
        val elem = get(key) ?: return null
        if (elem.isJsonNull || !elem.isJsonPrimitive) return null
        return try {
            elem.asLong
        } catch (_: Exception) {
            null
        }
    }

    private fun JsonObject.optionalInt(key: String): Int? {
        val elem = get(key) ?: return null
        if (elem.isJsonNull || !elem.isJsonPrimitive) return null
        return try {
            elem.asInt
        } catch (_: Exception) {
            null
        }
    }

    private fun JsonObject.optionalDouble(key: String): Double? {
        val elem = get(key) ?: return null
        if (elem.isJsonNull || !elem.isJsonPrimitive) return null
        return try {
            elem.asDouble.takeIf { it.isFinite() }
        } catch (_: Exception) {
            null
        }
    }
}

package io.github.casht1314.mimibridge.health

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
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
import kotlin.reflect.KClass

enum class HealthMetric(
    val metricKey: String,
    val displayName: String,
    val recordClass: KClass<out Record>
) {
    STEPS("steps", "步数", StepsRecord::class),
    DISTANCE("distance", "距离", DistanceRecord::class),
    ACTIVE_CALORIES("active_calories", "活动热量", ActiveCaloriesBurnedRecord::class),
    HEART_RATE("heart_rate", "心率", HeartRateRecord::class),
    RESTING_HEART_RATE("resting_heart_rate", "静息心率", RestingHeartRateRecord::class),
    SLEEP("sleep", "睡眠", SleepSessionRecord::class),
    OXYGEN_SATURATION("spo2", "血氧", OxygenSaturationRecord::class),
    WEIGHT("weight", "体重", WeightRecord::class),
    BODY_FAT("body_fat", "体脂", BodyFatRecord::class),
    EXERCISE("exercise", "运动", ExerciseSessionRecord::class);

    val writePermission: String
        get() = HealthPermission.getWritePermission(recordClass)
}

enum class HealthConnectAvailability(val label: String) {
    AVAILABLE("可用"),
    PROVIDER_UPDATE_REQUIRED("需要安装或更新 Health Connect"),
    NOT_SUPPORTED("当前设备不支持 Health Connect")
}

object HealthPermissions {

    val ALL_WRITE_PERMISSIONS: Set<String> =
        HealthMetric.entries.map { it.writePermission }.toSet()

    fun getSdkStatus(context: Context): HealthConnectAvailability {
        return when (HealthConnectClient.getSdkStatus(context)) {
            HealthConnectClient.SDK_AVAILABLE -> HealthConnectAvailability.AVAILABLE
            HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED ->
                HealthConnectAvailability.PROVIDER_UPDATE_REQUIRED
            else -> HealthConnectAvailability.NOT_SUPPORTED
        }
    }

    suspend fun getGrantedPermissions(client: HealthConnectClient): Set<String> {
        return client.permissionController.getGrantedPermissions()
    }

    /**
     * 根据当前已授权的 Health Connect 权限集合，过滤出允许写入的指标集合。
     */
    fun grantedMetrics(grantedPermissions: Set<String>): Set<HealthMetric> {
        return HealthMetric.entries
            .filter { it.writePermission in grantedPermissions }
            .toSet()
    }
}

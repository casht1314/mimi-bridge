package io.github.casht1314.mimibridge.storage

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import com.google.gson.Gson
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * 指标同步水位表：记录各指标上次同步成功的上海自然日与 Unix 秒。
 */
@Entity(tableName = "metric_watermarks")
data class MetricWatermarkEntity(
    @PrimaryKey val metricKey: String,
    val lastSyncedDate: String,
    val lastSyncedEpochSec: Long,
    val updatedAtMillis: Long
)

/**
 * 幂等写入账本表：以稳定 clientRecordId 为主键，记录内容指纹及待写/已提交版本。
 */
@Entity(tableName = "record_ledger")
data class RecordLedgerEntity(
    @PrimaryKey val clientRecordId: String,
    val contentHash: String,
    val committedVersion: Long,
    val pendingVersion: Long,
    val pendingContentHash: String?,
    val updatedAtMillis: Long
)

@Dao
interface SyncStateDao {
    @Query("SELECT * FROM metric_watermarks WHERE metricKey = :metricKey LIMIT 1")
    suspend fun getWatermark(metricKey: String): MetricWatermarkEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertWatermark(entity: MetricWatermarkEntity)

    @Query("DELETE FROM metric_watermarks")
    suspend fun clearWatermarks()

    @Query("SELECT * FROM record_ledger WHERE clientRecordId = :clientRecordId LIMIT 1")
    suspend fun getLedger(clientRecordId: String): RecordLedgerEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertLedger(entity: RecordLedgerEntity)

    @Query("DELETE FROM record_ledger")
    suspend fun clearLedger()
}

@Database(
    entities = [MetricWatermarkEntity::class, RecordLedgerEntity::class],
    version = 1,
    exportSchema = false
)
abstract class SyncStateDatabase : RoomDatabase() {
    abstract fun syncStateDao(): SyncStateDao

    companion object {
        @Volatile
        private var instance: SyncStateDatabase? = null

        fun getInstance(context: Context): SyncStateDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    SyncStateDatabase::class.java,
                    "mimi_bridge_sync_state.db"
                ).build().also { instance = it }
            }
        }
    }
}

/**
 * 账本存储抽象（Room 实现用于端侧持久化，内存实现用于纯 JVM 单测）。
 */
interface SyncStateStore {
    suspend fun getWatermark(metricKey: String): MetricWatermarkEntity?
    suspend fun upsertWatermark(entity: MetricWatermarkEntity)
    suspend fun getLedger(clientRecordId: String): RecordLedgerEntity?
    suspend fun upsertLedger(entity: RecordLedgerEntity)
    suspend fun clearAll()
}

class RoomSyncStateStore(private val dao: SyncStateDao) : SyncStateStore {
    override suspend fun getWatermark(metricKey: String): MetricWatermarkEntity? =
        dao.getWatermark(metricKey)

    override suspend fun upsertWatermark(entity: MetricWatermarkEntity) =
        dao.upsertWatermark(entity)

    override suspend fun getLedger(clientRecordId: String): RecordLedgerEntity? =
        dao.getLedger(clientRecordId)

    override suspend fun upsertLedger(entity: RecordLedgerEntity) =
        dao.upsertLedger(entity)

    override suspend fun clearAll() {
        dao.clearWatermarks()
        dao.clearLedger()
    }
}

sealed class LedgerDecision {
    object Skip : LedgerDecision()
    data class Write(val clientRecordId: String, val version: Long) : LedgerDecision()
}

/**
 * 幂等写入账本协调器：
 * - 写入前先保存内容指纹与待写版本；
 * - 内容未变则跳过写入；
 * - 写入失败重试时沿用同一个待写版本；
 * - 写入成功后才提交 committedVersion。
 */
class IdempotentLedger(
    private val store: SyncStateStore,
    private val clockMillis: () -> Long = { System.currentTimeMillis() }
) {
    suspend fun prepare(clientRecordId: String, contentHash: String): LedgerDecision {
        val now = clockMillis()
        val existing = store.getLedger(clientRecordId)
        if (existing == null) {
            store.upsertLedger(
                RecordLedgerEntity(
                    clientRecordId = clientRecordId,
                    contentHash = "",
                    committedVersion = 0L,
                    pendingVersion = 1L,
                    pendingContentHash = contentHash,
                    updatedAtMillis = now
                )
            )
            return LedgerDecision.Write(clientRecordId, 1L)
        }

        // 内容未变且已提交，直接跳过
        if (existing.committedVersion > 0L &&
            existing.contentHash == contentHash &&
            existing.pendingVersion <= existing.committedVersion
        ) {
            return LedgerDecision.Skip
        }

        // 上次待写未提交且内容一致，沿用同一待写版本重试
        if (existing.pendingVersion > existing.committedVersion &&
            existing.pendingContentHash == contentHash
        ) {
            return LedgerDecision.Write(clientRecordId, existing.pendingVersion)
        }

        val nextVersion = maxOf(existing.committedVersion, existing.pendingVersion) + 1L
        store.upsertLedger(
            existing.copy(
                pendingVersion = nextVersion,
                pendingContentHash = contentHash,
                updatedAtMillis = now
            )
        )
        return LedgerDecision.Write(clientRecordId, nextVersion)
    }

    suspend fun commit(clientRecordId: String, contentHash: String, version: Long) {
        store.upsertLedger(
            RecordLedgerEntity(
                clientRecordId = clientRecordId,
                contentHash = contentHash,
                committedVersion = version,
                pendingVersion = version,
                pendingContentHash = null,
                updatedAtMillis = clockMillis()
            )
        )
    }

    companion object {
        /**
         * 生成稳定幂等 ID：SHA256(accountNamespace + metric + stableSourceId)。
         */
        fun clientRecordId(
            accountNamespace: String,
            metric: String,
            stableSourceId: String
        ): String = sha256Hex("$accountNamespace|$metric|$stableSourceId")

        fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(StandardCharsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                sb.append(String.format("%02x", b.toInt() and 0xFF))
            }
            return sb.toString()
        }
    }
}

/**
 * 后台同步周期选项（默认 1 小时）。
 */
enum class SyncInterval(val intervalMinutes: Long, val label: String) {
    MINUTES_30(30L, "30 分钟"),
    HOURS_1(60L, "1 小时"),
    HOURS_3(180L, "3 小时"),
    MANUAL_ONLY(0L, "仅手动");

    companion object {
        fun fromNameOrDefault(name: String?): SyncInterval =
            entries.firstOrNull { it.name == name } ?: HOURS_1
    }
}

/**
 * 脱敏的最近同步摘要（不包含任何凭证或原始健康数据）。
 */
data class MetricSyncCount(
    val metricLabel: String,
    val fetched: Int,
    val written: Int,
    val skipped: Int,
    val failed: Int
)

enum class SyncStatus {
    IDLE,
    SUCCESS,
    PARTIAL_FAILURE,
    VERIFICATION_REQUIRED,
    AUTH_FAILED,
    TRANSIENT_ERROR,
    NO_CREDENTIALS,
    NO_PERMISSIONS
}

data class SyncSummary(
    val timestampMillis: Long = 0L,
    val status: SyncStatus = SyncStatus.IDLE,
    val stage: String = "未同步",
    val message: String = "尚未执行同步",
    val metricCounts: List<MetricSyncCount> = emptyList()
)

class SyncPreferences(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )
    private val gson = Gson()

    fun getSyncInterval(): SyncInterval =
        SyncInterval.fromNameOrDefault(prefs.getString(KEY_SYNC_INTERVAL, null))

    fun setSyncInterval(interval: SyncInterval) {
        prefs.edit().putString(KEY_SYNC_INTERVAL, interval.name).apply()
    }

    fun getLastSummary(): SyncSummary {
        val raw = prefs.getString(KEY_LAST_SUMMARY, null) ?: return SyncSummary()
        return try {
            gson.fromJson(raw, SyncSummary::class.java) ?: SyncSummary()
        } catch (_: Exception) {
            SyncSummary()
        }
    }

    fun saveLastSummary(summary: SyncSummary) {
        prefs.edit().putString(KEY_LAST_SUMMARY, gson.toJson(summary)).apply()
    }

    companion object {
        private const val PREFS_NAME = "mimi_bridge_prefs"
        private const val KEY_SYNC_INTERVAL = "sync_interval"
        private const val KEY_LAST_SUMMARY = "last_sync_summary"
    }
}

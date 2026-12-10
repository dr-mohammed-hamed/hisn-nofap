package com.drmohammed.antiporn.analytics.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface DeviceDailyMetricsDao {

    @Query("SELECT * FROM device_daily_metrics WHERE date_key = :dateKey LIMIT 1")
    fun observeForDate(dateKey: String): Flow<DeviceDailyMetricsEntity?>

    @Query("SELECT * FROM device_daily_metrics WHERE date_key = :dateKey LIMIT 1")
    fun getForDateBlocking(dateKey: String): DeviceDailyMetricsEntity?

    @Query("SELECT * FROM device_daily_metrics WHERE date_key BETWEEN :startDateKey AND :endDateKey ORDER BY date_key ASC")
    suspend fun getInRange(startDateKey: String, endDateKey: String): List<DeviceDailyMetricsEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertBlocking(entity: DeviceDailyMetricsEntity)

    @Transaction
    fun incrementUnlockBlocking(dateKey: String, updatedEpochMs: Long): DeviceDailyMetricsEntity {
        val existing = getForDateBlocking(dateKey)
        val updated = if (existing == null) {
            DeviceDailyMetricsEntity(
                dateKey = dateKey,
                unlockCount = 1,
                totalScreenMillis = 0L,
                lastUpdatedEpochMs = updatedEpochMs
            )
        } else {
            existing.copy(
                unlockCount = existing.unlockCount + 1,
                lastUpdatedEpochMs = updatedEpochMs
            )
        }
        upsertBlocking(updated)
        return updated
    }
}

package com.drmohammed.antiporn.apptimer.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/**
 * Room DAO for local per-day application foreground consumption and milestone alert flags.
 */
@Dao
interface AppDailyUsageDao {

    @Query("SELECT * FROM app_daily_usage WHERE date_key = :dateKey")
    fun observeUsageForDate(dateKey: String): Flow<List<AppDailyUsageEntity>>

    @Query("SELECT * FROM app_daily_usage WHERE date_key = :dateKey")
    fun getUsageForDateBlocking(dateKey: String): List<AppDailyUsageEntity>

    @Query("SELECT * FROM app_daily_usage WHERE date_key BETWEEN :startDateKey AND :endDateKey ORDER BY date_key ASC")
    suspend fun getUsageInRange(startDateKey: String, endDateKey: String): List<AppDailyUsageEntity>

    @Query("SELECT * FROM app_daily_usage WHERE date_key = :dateKey AND package_name = :packageName LIMIT 1")
    fun getUsageForPackageBlocking(dateKey: String, packageName: String): AppDailyUsageEntity?

    @Transaction
    fun incrementLaunchAndSessionBlocking(
        dateKey: String,
        packageName: String,
        sessionMillis: Long,
        incrementLaunch: Boolean,
        updatedEpochMs: Long
    ) {
        val safeSession = maxOf(0L, sessionMillis)
        val existing = getUsageForPackageBlocking(dateKey, packageName)
        val updated = if (existing == null) {
            AppDailyUsageEntity(
                dateKey = dateKey,
                packageName = packageName,
                usedMillis = 0L,
                lastUpdatedEpochMs = updatedEpochMs,
                launchCount = if (incrementLaunch) 1 else 0,
                longestSessionMs = safeSession
            )
        } else {
            existing.copy(
                lastUpdatedEpochMs = updatedEpochMs,
                launchCount = if (incrementLaunch) existing.launchCount + 1 else existing.launchCount,
                longestSessionMs = maxOf(existing.longestSessionMs, safeSession)
            )
        }
        upsertUsageBlocking(updated)
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsertUsageBlocking(entity: AppDailyUsageEntity)

    /**
     * Synchronously adds [deltaMillis] to the stored usage in a Room transaction.
     *
     * This is a blocking API by contract: callers must invoke it from the AppTimer
     * single-thread dispatcher, never from the Android main thread.
     */
    @Transaction
    fun addUsedMillisAtomic(
        dateKey: String,
        packageName: String,
        deltaMillis: Long,
        updatedEpochMs: Long
    ): AppDailyUsageEntity {
        val safeDelta = maxOf(0L, deltaMillis)
        val existing = getUsageForPackageBlocking(dateKey, packageName)
        val updated = if (existing == null) {
            AppDailyUsageEntity(
                dateKey = dateKey,
                packageName = packageName,
                usedMillis = safeDelta,
                lastUpdatedEpochMs = updatedEpochMs
            )
        } else {
            existing.copy(
                usedMillis = existing.usedMillis + safeDelta,
                lastUpdatedEpochMs = updatedEpochMs
            )
        }
        upsertUsageBlocking(updated)
        return updated
    }

    /**
     * Synchronously updates milestone notification flags in a Room transaction.
     *
     * This is a blocking API by contract: callers must invoke it from the AppTimer
     * single-thread dispatcher, never from the Android main thread.
     */
    @Transaction
    fun updateAlertFlagsBlocking(
        dateKey: String,
        packageName: String,
        warned5m: Boolean? = null,
        warned1m: Boolean? = null,
        limitFrozenNotified: Boolean? = null,
        updatedEpochMs: Long
    ) {
        val existing = getUsageForPackageBlocking(dateKey, packageName)
            ?: AppDailyUsageEntity(
                dateKey = dateKey,
                packageName = packageName,
                usedMillis = 0L,
                lastUpdatedEpochMs = updatedEpochMs
            )
        upsertUsageBlocking(
            existing.copy(
                lastUpdatedEpochMs = updatedEpochMs,
                warned5m = warned5m ?: existing.warned5m,
                warned1m = warned1m ?: existing.warned1m,
                limitFrozenNotified = limitFrozenNotified ?: existing.limitFrozenNotified
            )
        )
    }

    /**
     * Synchronously resets milestone/freeze alert flags when a daily limit is raised.
     */
    @Transaction
    fun resetAlertFlagsBlocking(
        dateKey: String,
        packageName: String,
        clearWarn5m: Boolean,
        clearWarn1m: Boolean,
        clearFrozen: Boolean,
        updatedEpochMs: Long
    ) {
        val existing = getUsageForPackageBlocking(dateKey, packageName) ?: return
        val newWarn5m = if (clearWarn5m) false else existing.warned5m
        val newWarn1m = if (clearWarn1m) false else existing.warned1m
        val newFrozen = if (clearFrozen) false else existing.limitFrozenNotified
        if (newWarn5m != existing.warned5m || newWarn1m != existing.warned1m || newFrozen != existing.limitFrozenNotified) {
            upsertUsageBlocking(
                existing.copy(
                    lastUpdatedEpochMs = updatedEpochMs,
                    warned5m = newWarn5m,
                    warned1m = newWarn1m,
                    limitFrozenNotified = newFrozen
                )
            )
        }
    }

    @Query("DELETE FROM app_daily_usage WHERE date_key < :cutoffDateKey")
    fun deleteOlderThanBlocking(cutoffDateKey: String): Int

    @Query("DELETE FROM app_daily_usage")
    fun clearAllBlocking()
}

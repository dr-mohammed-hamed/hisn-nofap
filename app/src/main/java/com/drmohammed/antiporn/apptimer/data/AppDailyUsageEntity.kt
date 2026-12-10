package com.drmohammed.antiporn.apptimer.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index

/**
 * Persisted local daily usage record per (date_key, package_name).
 * Strictly separated from [com.drmohammed.antiporn.core.model.DevicePolicyBundle] rules
 * to prevent cloud sync churn on everyday usage counters.
 */
@Entity(
    tableName = "app_daily_usage",
    primaryKeys = ["date_key", "package_name"],
    indices = [
        Index(value = ["date_key"], name = "idx_app_daily_usage_date_key")
    ]
)
data class AppDailyUsageEntity(
    @ColumnInfo(name = "date_key") val dateKey: String,
    @ColumnInfo(name = "package_name") val packageName: String,
    @ColumnInfo(name = "used_millis") val usedMillis: Long,
    @ColumnInfo(name = "last_updated_epoch_ms") val lastUpdatedEpochMs: Long,
    @ColumnInfo(name = "warned_5m", defaultValue = "0") val warned5m: Boolean = false,
    @ColumnInfo(name = "warned_1m", defaultValue = "0") val warned1m: Boolean = false,
    @ColumnInfo(name = "limit_frozen_notified", defaultValue = "0") val limitFrozenNotified: Boolean = false,
    @ColumnInfo(name = "launch_count", defaultValue = "0") val launchCount: Int = 0,
    @ColumnInfo(name = "longest_session_ms", defaultValue = "0") val longestSessionMs: Long = 0L
)

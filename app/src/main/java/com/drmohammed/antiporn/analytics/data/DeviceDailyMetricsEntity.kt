package com.drmohammed.antiporn.analytics.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "device_daily_metrics")
data class DeviceDailyMetricsEntity(
    @PrimaryKey @ColumnInfo(name = "date_key") val dateKey: String,
    @ColumnInfo(name = "unlock_count", defaultValue = "0") val unlockCount: Int = 0,
    @ColumnInfo(name = "total_screen_millis", defaultValue = "0") val totalScreenMillis: Long = 0L,
    @ColumnInfo(name = "last_updated_epoch_ms") val lastUpdatedEpochMs: Long = 0L
)

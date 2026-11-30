package com.drmohammed.antiporn.data.local.db

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Extracted Room schema migrations keeping [HisnRoomDatabase] concise (<= 400 lines).
 */
object HisnRoomMigrations {

    /**
     * Migration from Room version 7 to Room version 8.
     * Creates the `app_daily_usage` table and its `idx_app_daily_usage_date_key` index.
     */
    val MIGRATION_7_8 = object : Migration(7, 8) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `app_daily_usage` (`date_key` TEXT NOT NULL, `package_name` TEXT NOT NULL, `used_millis` INTEGER NOT NULL, `last_updated_epoch_ms` INTEGER NOT NULL, `warned_5m` INTEGER NOT NULL DEFAULT 0, `warned_1m` INTEGER NOT NULL DEFAULT 0, `limit_frozen_notified` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`date_key`, `package_name`))"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `idx_app_daily_usage_date_key` ON `app_daily_usage` (`date_key`)"
            )
        }
    }
}

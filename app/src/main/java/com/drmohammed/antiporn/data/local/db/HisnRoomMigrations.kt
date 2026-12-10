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

    /**
     * Migration from Room version 8 to Room version 9.
     * Creates the 3 AI Assistant tables: `assistant_sessions`, `assistant_messages`,
     * and `assistant_memory_notes`.
     */
    val MIGRATION_8_9 = object : Migration(8, 9) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `assistant_sessions` (`id` TEXT NOT NULL, `title` TEXT NOT NULL, `rolling_summary` TEXT NOT NULL DEFAULT '', `is_incognito` INTEGER NOT NULL DEFAULT 0, `created_at_ms` INTEGER NOT NULL, `updated_at_ms` INTEGER NOT NULL, PRIMARY KEY(`id`))"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `assistant_messages` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `session_id` TEXT NOT NULL, `role` TEXT NOT NULL, `content` TEXT NOT NULL, `action_tags_json` TEXT NOT NULL DEFAULT '[]', `is_compacted` INTEGER NOT NULL DEFAULT 0, `created_at_ms` INTEGER NOT NULL)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `idx_assistant_messages_session_id` ON `assistant_messages` (`session_id`)"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `assistant_memory_notes` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `category` TEXT NOT NULL, `content` TEXT NOT NULL, `is_user_editable` INTEGER NOT NULL DEFAULT 1, `created_at_ms` INTEGER NOT NULL, `updated_at_ms` INTEGER NOT NULL)"
            )
        }
    }

    /**
     * Migration from Room version 9 to Room version 10.
     * Adds active-budget and extension persistence columns to `waqfa_sessions`.
     */
    val MIGRATION_9_10 = object : Migration(9, 10) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `waqfa_sessions` ADD COLUMN `remaining_active_ms` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `waqfa_sessions` ADD COLUMN `paused_at_trusted_ms` INTEGER DEFAULT NULL")
            db.execSQL("ALTER TABLE `waqfa_sessions` ADD COLUMN `is_extended` INTEGER NOT NULL DEFAULT 0")
        }
    }

    /**
     * Migration from Room version 10 to Room version 11.
     * Adds `launch_count` and `longest_session_ms` to `app_daily_usage` and creates `device_daily_metrics`.
     */
    val MIGRATION_10_11 = object : Migration(10, 11) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `app_daily_usage` ADD COLUMN `launch_count` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `app_daily_usage` ADD COLUMN `longest_session_ms` INTEGER NOT NULL DEFAULT 0")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `device_daily_metrics` (`date_key` TEXT NOT NULL, `unlock_count` INTEGER NOT NULL DEFAULT 0, `total_screen_millis` INTEGER NOT NULL DEFAULT 0, `last_updated_epoch_ms` INTEGER NOT NULL, PRIMARY KEY(`date_key`))"
            )
        }
    }
}

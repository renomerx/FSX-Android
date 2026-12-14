/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.database

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

object FsxDatabaseMigrations {

    val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS `download_jobs` (
                    `id` TEXT NOT NULL,
                    `title` TEXT NOT NULL,
                    `artist` TEXT NOT NULL,
                    `album` TEXT,
                    `artwork_url` TEXT,
                    `source_url` TEXT,
                    `output_path` TEXT,
                    `temp_path` TEXT,
                    `status` TEXT NOT NULL,
                    `progress` REAL NOT NULL,
                    `bytes_done` INTEGER NOT NULL,
                    `bytes_total` INTEGER NOT NULL,
                    `error_message` TEXT,
                    `created_at` INTEGER NOT NULL,
                    `completed_at` INTEGER,
                    `provider` TEXT NOT NULL,
                    PRIMARY KEY(`id`)
                )
                """.trimIndent()
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_download_jobs_status` ON `download_jobs` (`status`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_download_jobs_created_at` ON `download_jobs` (`created_at`)")
        }
    }

    val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Songs: durable identity, availability, and source attribution
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `volume_name` TEXT")
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `relative_path` TEXT")
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `is_available` INTEGER NOT NULL DEFAULT 1")
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `last_seen_at` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `source_provider` TEXT")
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `source_track_id` TEXT")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_content_uri` ON `songs` (`content_uri`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_file_path` ON `songs` (`file_path`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_is_available` ON `songs` (`is_available`)")

            // Download jobs: rich state, verification, MediaStore URI, speed/ETA, error code
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `source_track_id` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `mime_type` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `file_format` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `media_store_uri` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `transfer_speed_bps` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `eta_seconds` INTEGER")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `error_code` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `attempt_count` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `etag` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `attribution` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `updated_at` INTEGER NOT NULL DEFAULT 0")

            // Normalize legacy status strings to Phase 0 state machine
            db.execSQL("UPDATE `download_jobs` SET `status` = 'COMPLETED' WHERE `status` = 'DONE'")
            db.execSQL("UPDATE `download_jobs` SET `status` = 'VERIFYING' WHERE `status` = 'PROCESSING'")
        }
    }

    val MIGRATION_3_4 = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Songs: ISRC, content SHA-256 duplicate fingerprint, recording version
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `isrc` TEXT")
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `content_sha256` TEXT")
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `recording_version` TEXT")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_isrc` ON `songs` (`isrc`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_content_sha256` ON `songs` (`content_sha256`)")

            // Download jobs: canonical metadata, provenance, resume/pause, checkpoints
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `album_artist` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `track_number` INTEGER")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `disc_number` INTEGER")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `release_year` INTEGER")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `release_date` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `genre` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `duration_ms` INTEGER")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `isrc` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `recording_version` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `content_sha256` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `metadata_incomplete` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `metadata_provenance` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `can_resume` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `retry_after_ms` INTEGER")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `correlation_id` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `publication_checkpoint` TEXT")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_download_jobs_content_sha256` ON `download_jobs` (`content_sha256`)")
        }
    }

    val MIGRATION_4_5 = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `processing_mode` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `target_mp3_bitrate_kbps` INTEGER")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `processing_summary` TEXT")
        }
    }

    val MIGRATION_5_6 = object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `execution_backend` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `selected_format_id` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `preferred_container` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `source_platform` TEXT")
        }
    }

    val ALL_MIGRATIONS: Array<Migration> = arrayOf(
        MIGRATION_1_2,
        MIGRATION_2_3,
        MIGRATION_3_4,
        MIGRATION_4_5,
        MIGRATION_5_6,
    )
}

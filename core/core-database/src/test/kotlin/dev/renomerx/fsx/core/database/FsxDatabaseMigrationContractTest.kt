/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.database

import androidx.sqlite.db.SupportSQLiteDatabase
import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import io.mockk.verify
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.io.File

class FsxDatabaseMigrationContractTest {

    @Test
    fun `FsxDatabase is on version 6 with exportSchema enabled`() {
        val schemaDir = listOf(
            File("schemas/dev.renomerx.fsx.core.database.FsxDatabase"),
            File("core/core-database/schemas/dev.renomerx.fsx.core.database.FsxDatabase"),
        ).first { it.exists() }
        val v6File = File(schemaDir, "6.json")
        assertThat(v6File.exists()).isTrue()

        val root = Json.parseToJsonElement(v6File.readText()).jsonObject
        val dbVersion = root["database"]!!.jsonObject["version"]!!.jsonPrimitive.int
        assertThat(dbVersion).isEqualTo(6)

        val dbSource = File("src/main/kotlin/dev/renomerx/fsx/core/database/FsxDatabase.kt")
            .takeIf { it.exists() }
            ?: File("core/core-database/src/main/kotlin/dev/renomerx/fsx/core/database/FsxDatabase.kt")
        val sourceText = dbSource.readText()
        assertThat(sourceText).contains("version = 6")
        assertThat(sourceText).contains("exportSchema = true")
    }

    @Test
    fun `FsxDatabaseMigrations covers contiguous v1 to v6 path`() {
        val migrations = FsxDatabaseMigrations.ALL_MIGRATIONS
        assertThat(migrations.map { it.startVersion to it.endVersion })
            .containsExactly(1 to 2, 2 to 3, 3 to 4, 4 to 5, 5 to 6)
            .inOrder()
    }

    @Test
    fun `FsxDatabase source never uses fallbackToDestructiveMigration`() {
        val dbSource = File("src/main/kotlin/dev/renomerx/fsx/core/database/FsxDatabase.kt")
            .takeIf { it.exists() }
            ?: File("core/core-database/src/main/kotlin/dev/renomerx/fsx/core/database/FsxDatabase.kt")
        assertThat(dbSource.exists()).isTrue()
        val text = dbSource.readText()
        assertThat(text).doesNotContain("fallbackToDestructiveMigration")
        assertThat(text).contains("ALL_MIGRATIONS")
    }

    @Test
    fun `MIGRATION_1_2 creates download_jobs table and indices without destructive drops`() {
        val db = mockk<SupportSQLiteDatabase>(relaxed = true)
        FsxDatabaseMigrations.MIGRATION_1_2.migrate(db)

        verify {
            db.execSQL(match<String> { it.contains("CREATE TABLE IF NOT EXISTS `download_jobs`") })
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_download_jobs_status` ON `download_jobs` (`status`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_download_jobs_created_at` ON `download_jobs` (`created_at`)")
        }
        verify(exactly = 0) {
            db.execSQL(match<String> { it.contains("DROP TABLE", ignoreCase = true) })
        }
    }

    @Test
    fun `MIGRATION_2_3 alters songs and download_jobs non-destructively and normalizes legacy statuses`() {
        val db = mockk<SupportSQLiteDatabase>(relaxed = true)
        FsxDatabaseMigrations.MIGRATION_2_3.migrate(db)

        verify {
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `volume_name` TEXT")
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `is_available` INTEGER NOT NULL DEFAULT 1")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `media_store_uri` TEXT")
            db.execSQL("UPDATE `download_jobs` SET `status` = 'COMPLETED' WHERE `status` = 'DONE'")
            db.execSQL("UPDATE `download_jobs` SET `status` = 'VERIFYING' WHERE `status` = 'PROCESSING'")
        }
        verify(exactly = 0) {
            db.execSQL(match<String> { it.contains("DROP TABLE", ignoreCase = true) })
        }
    }

    @Test
    fun `MIGRATION_3_4 adds Phase 1A metadata and checkpoint columns non-destructively`() {
        val db = mockk<SupportSQLiteDatabase>(relaxed = true)
        FsxDatabaseMigrations.MIGRATION_3_4.migrate(db)

        verify {
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `isrc` TEXT")
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `content_sha256` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `publication_checkpoint` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `metadata_incomplete` INTEGER NOT NULL DEFAULT 0")
        }
        verify(exactly = 0) {
            db.execSQL(match<String> { it.contains("DROP TABLE", ignoreCase = true) })
        }
    }

    @Test
    fun `MIGRATION_4_5 adds audio processing columns non-destructively`() {
        val db = mockk<SupportSQLiteDatabase>(relaxed = true)
        FsxDatabaseMigrations.MIGRATION_4_5.migrate(db)

        verify {
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `processing_mode` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `target_mp3_bitrate_kbps` INTEGER")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `processing_summary` TEXT")
        }
        verify(exactly = 0) {
            db.execSQL(match<String> { it.contains("DROP TABLE", ignoreCase = true) })
        }
    }

    @Test
    fun `MIGRATION_5_6 adds extraction backend and container columns non-destructively`() {
        val db = mockk<SupportSQLiteDatabase>(relaxed = true)
        FsxDatabaseMigrations.MIGRATION_5_6.migrate(db)

        verify {
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `execution_backend` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `selected_format_id` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `preferred_container` TEXT")
            db.execSQL("ALTER TABLE `download_jobs` ADD COLUMN `source_platform` TEXT")
        }
        verify(exactly = 0) {
            db.execSQL(match<String> { it.contains("DROP TABLE", ignoreCase = true) })
        }
    }

    @Test
    fun `exported Room schemas exist for versions 1 through 6`() {
        val schemaDir = listOf(
            File("schemas/dev.renomerx.fsx.core.database.FsxDatabase"),
            File("core/core-database/schemas/dev.renomerx.fsx.core.database.FsxDatabase"),
        ).first { it.exists() }

        assertThat(File(schemaDir, "1.json").exists()).isTrue()
        assertThat(File(schemaDir, "2.json").exists()).isTrue()
        assertThat(File(schemaDir, "3.json").exists()).isTrue()
        assertThat(File(schemaDir, "4.json").exists()).isTrue()
        assertThat(File(schemaDir, "5.json").exists()).isTrue()
        assertThat(File(schemaDir, "6.json").exists()).isTrue()
    }
}

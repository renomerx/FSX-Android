/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import dev.renomerx.fsx.core.database.dao.AlbumDao
import dev.renomerx.fsx.core.database.dao.ArtistDao
import dev.renomerx.fsx.core.database.dao.DownloadJobDao
import dev.renomerx.fsx.core.database.dao.HistoryDao
import dev.renomerx.fsx.core.database.dao.LyricsCacheDao
import dev.renomerx.fsx.core.database.dao.PlaylistDao
import dev.renomerx.fsx.core.database.dao.QueueDao
import dev.renomerx.fsx.core.database.dao.SongDao
import dev.renomerx.fsx.core.database.entity.AlbumEntity
import dev.renomerx.fsx.core.database.entity.ArtistEntity
import dev.renomerx.fsx.core.database.entity.DownloadJobEntity
import dev.renomerx.fsx.core.database.entity.LyricsCacheEntity
import dev.renomerx.fsx.core.database.entity.PlayHistoryEntity
import dev.renomerx.fsx.core.database.entity.PlaylistEntity
import dev.renomerx.fsx.core.database.entity.PlaylistSongEntity
import dev.renomerx.fsx.core.database.entity.QueueItemEntity
import dev.renomerx.fsx.core.database.entity.QueueStateEntity
import dev.renomerx.fsx.core.database.entity.SongEntity

@Database(
    entities = [
        SongEntity::class,
        AlbumEntity::class,
        ArtistEntity::class,
        PlaylistEntity::class,
        PlaylistSongEntity::class,
        QueueItemEntity::class,
        QueueStateEntity::class,
        PlayHistoryEntity::class,
        DownloadJobEntity::class,
        LyricsCacheEntity::class,
    ],
    version = 5,
    exportSchema = true,
)
abstract class FsxDatabase : RoomDatabase() {

    abstract fun songDao(): SongDao
    abstract fun albumDao(): AlbumDao
    abstract fun artistDao(): ArtistDao
    abstract fun playlistDao(): PlaylistDao
    abstract fun queueDao(): QueueDao
    abstract fun historyDao(): HistoryDao
    abstract fun lyricsCacheDao(): LyricsCacheDao
    abstract fun downloadJobDao(): DownloadJobDao

    companion object {
        @Volatile
        private var INSTANCE: FsxDatabase? = null

        fun getDatabase(context: Context): FsxDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    FsxDatabase::class.java,
                    "fsx_database",
                )
                    .addMigrations(*FsxDatabaseMigrations.ALL_MIGRATIONS)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}

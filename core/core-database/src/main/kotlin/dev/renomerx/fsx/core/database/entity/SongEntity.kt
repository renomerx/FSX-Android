/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package dev.renomerx.fsx.core.database.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "songs",
    indices = [
        Index("title"),
        Index("album_id"),
        Index("artist_name"),
        Index("folder_path"),
        Index("date_added"),
        Index("date_modified"),
        Index("play_count"),
        Index("last_played"),
        Index("is_favorite"),
        Index("genre"),
        Index("search_normalized"),
        Index("content_uri"),
        Index("file_path"),
        Index("is_available"),
        Index("isrc"),
        Index("content_sha256"),
    ]
)
data class SongEntity(
    @PrimaryKey
    val id: Long,

    val title: String,

    @ColumnInfo(name = "sort_title")
    val sortTitle: String,

    @ColumnInfo(name = "album_id")
    val albumId: Long,

    val album: String,

    @ColumnInfo(name = "album_artist")
    val albumArtist: String?,

    @ColumnInfo(name = "artist_name")
    val artistName: String,

    val artists: String?,  // JSON array

    val composer: String?,

    val genre: String?,

    val genres: String?,  // JSON array

    val year: Int?,

    @ColumnInfo(name = "release_date")
    val releaseDate: String?,

    @ColumnInfo(name = "track_number")
    val trackNumber: Int?,

    @ColumnInfo(name = "disc_number")
    val discNumber: Int?,

    val duration: Long,

    val bitrate: Int?,

    @ColumnInfo(name = "sample_rate")
    val sampleRate: Int?,

    @ColumnInfo(name = "channel_count")
    val channelCount: Int?,

    val codec: String?,

    @ColumnInfo(name = "file_size")
    val fileSize: Long,

    @ColumnInfo(name = "file_path")
    val filePath: String,

    @ColumnInfo(name = "folder_path")
    val folderPath: String,

    @ColumnInfo(name = "file_name")
    val fileName: String,

    @ColumnInfo(name = "content_uri")
    val contentUri: String,

    @ColumnInfo(name = "artwork_uri")
    val artworkUri: String?,

    @ColumnInfo(name = "has_embedded_art")
    val hasEmbeddedArt: Boolean,

    @ColumnInfo(name = "has_external_art")
    val hasExternalArt: Boolean,

    @ColumnInfo(name = "lyrics_status")
    val lyricsStatus: Int,

    @ColumnInfo(name = "has_embedded_lyrics")
    val hasEmbeddedLyrics: Boolean,

    @ColumnInfo(name = "replay_gain_track")
    val replayGainTrack: Float?,

    @ColumnInfo(name = "replay_gain_album")
    val replayGainAlbum: Float?,

    @ColumnInfo(name = "replay_gain_peak")
    val replayGainPeak: Float?,

    val bpm: Int?,

    val comment: String?,

    val grouping: String?,

    @ColumnInfo(name = "date_added")
    val dateAdded: Long,

    @ColumnInfo(name = "date_modified")
    val dateModified: Long,

    @ColumnInfo(name = "play_count")
    val playCount: Int = 0,

    @ColumnInfo(name = "last_played")
    val lastPlayed: Long? = null,

    @ColumnInfo(name = "is_favorite")
    val isFavorite: Boolean = false,

    @ColumnInfo(name = "favorite_date")
    val favoriteDate: Long? = null,

    @ColumnInfo(name = "is_hidden")
    val isHidden: Boolean = false,

    @ColumnInfo(name = "search_normalized")
    val searchNormalized: String,

    @ColumnInfo(name = "volume_name")
    val volumeName: String? = null,

    @ColumnInfo(name = "relative_path")
    val relativePath: String? = null,

    @ColumnInfo(name = "is_available", defaultValue = "1")
    val isAvailable: Boolean = true,

    @ColumnInfo(name = "last_seen_at", defaultValue = "0")
    val lastSeenAt: Long = 0L,

    @ColumnInfo(name = "source_provider")
    val sourceProvider: String? = null,

    @ColumnInfo(name = "source_track_id")
    val sourceTrackId: String? = null,

    val isrc: String? = null,

    @ColumnInfo(name = "content_sha256")
    val contentSha256: String? = null,

    @ColumnInfo(name = "recording_version")
    val recordingVersion: String? = null,
)
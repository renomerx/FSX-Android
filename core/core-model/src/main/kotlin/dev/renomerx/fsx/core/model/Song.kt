/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * FSX Music Player — https://github.com/renomerx/fsx
 */

package dev.renomerx.fsx.core.model

import kotlinx.serialization.Serializable

/**
 * Domain model representing a music track.
 * This is the primary entity that flows through the entire application.
 *
 * Mapped from: FSX's song objects served by Flask API
 * Enhanced with: Full metadata, statistics, and audit fields
 */
@Serializable
data class Song(
    val id: Long,
    val title: String,
    val sortTitle: String,
    val album: String,
    val albumId: Long,
    val albumArtist: String?,
    val artist: String,
    val artists: List<String>,
    val composer: String?,
    val genre: String?,
    val genres: List<String>,
    val year: Int?,
    val releaseDate: String?,
    val trackNumber: Int?,
    val discNumber: Int?,
    val duration: Long,
    val bitrate: Int?,
    val sampleRate: Int?,
    val channelCount: Int?,
    val codec: String?,
    val fileSize: Long,
    val filePath: String,
    val folderPath: String,
    val fileName: String,
    val contentUri: String,
    val artworkUri: String?,
    val hasEmbeddedArt: Boolean,
    val hasExternalArt: Boolean,
    val lyricsStatus: LyricsStatus,
    val hasEmbeddedLyrics: Boolean,
    val replayGain: ReplayGainData?,
    val bpm: Int?,
    val comment: String?,
    val grouping: String?,
    val dateAdded: Long,
    val dateModified: Long,
    val playCount: Int,
    val lastPlayed: Long?,
    val isFavorite: Boolean,
    val favoriteDate: Long?,
    val isHidden: Boolean,
    val volumeName: String? = null,
    val relativePath: String? = null,
    val isAvailable: Boolean = true,
    val lastSeenAt: Long = 0L,
    val sourceProvider: String? = null,
    val sourceTrackId: String? = null,
    val isrc: String? = null,
    val contentSha256: String? = null,
    val recordingVersion: String? = null,
    val isRemoteStream: Boolean = false,
    val streamExtractorUrl: String? = null,
    val preferredFormatId: String? = null,
    val remoteMimeType: String? = null,
    val remoteCacheKey: String? = null,
    val sourcePlatform: String? = null,
) {
    val displayArtist: String
        get() = if (artists.size > 1) artists.joinToString(", ") else artist

    val hasArtwork: Boolean
        get() = artworkUri != null || hasEmbeddedArt || hasExternalArt
}

@Serializable
data class ReplayGainData(
    val trackGain: Float?,
    val albumGain: Float?,
    val peakAmplitude: Float?,
)

@Serializable
enum class LyricsStatus {
    UNKNOWN,
    NONE,
    PLAIN,
    SYNCED,
}
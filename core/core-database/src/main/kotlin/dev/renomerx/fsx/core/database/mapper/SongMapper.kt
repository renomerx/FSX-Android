/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.database.mapper

import dev.renomerx.fsx.core.database.entity.SongEntity
import dev.renomerx.fsx.core.model.LyricsStatus
import dev.renomerx.fsx.core.model.ReplayGainData
import dev.renomerx.fsx.core.model.Song
import kotlinx.serialization.json.Json

private val json = Json { ignoreUnknownKeys = true }

fun SongEntity.toDomain(): Song {
    val artistsList = artists?.let {
        runCatching { json.decodeFromString<List<String>>(it) }
            .getOrDefault(listOf(artistName))
    } ?: listOf(artistName)

    val genresList = genres?.let {
        runCatching { json.decodeFromString<List<String>>(it) }
            .getOrDefault(genre?.let { g -> listOf(g) } ?: emptyList())
    } ?: genre?.let { listOf(it) } ?: emptyList()

    return Song(
        id               = id,
        title            = title,
        sortTitle        = sortTitle,
        album            = album,
        albumId          = albumId,
        albumArtist      = albumArtist,
        artist           = artistName,
        artists          = artistsList,
        composer         = composer,
        genre            = genre,
        genres           = genresList,
        year             = year,
        releaseDate      = releaseDate,
        trackNumber      = trackNumber,
        discNumber       = discNumber,
        duration         = duration,
        bitrate          = bitrate,
        sampleRate       = sampleRate,
        channelCount     = channelCount,
        codec            = codec,
        fileSize         = fileSize,
        filePath         = filePath,
        folderPath       = folderPath,
        fileName         = fileName,
        contentUri       = contentUri,
        artworkUri       = artworkUri,
        hasEmbeddedArt   = hasEmbeddedArt,
        hasExternalArt   = hasExternalArt,
        lyricsStatus     = when (lyricsStatus) {
            1    -> LyricsStatus.NONE
            2    -> LyricsStatus.PLAIN
            3    -> LyricsStatus.SYNCED
            else -> LyricsStatus.UNKNOWN
        },
        hasEmbeddedLyrics = hasEmbeddedLyrics,
        replayGain       = if (replayGainTrack != null || replayGainAlbum != null)
            ReplayGainData(replayGainTrack, replayGainAlbum, replayGainPeak)
        else null,
        bpm              = bpm,
        comment          = comment,
        grouping         = grouping,
        dateAdded        = dateAdded,
        dateModified     = dateModified,
        playCount        = playCount,
        lastPlayed       = lastPlayed,
        isFavorite       = isFavorite,
        favoriteDate     = favoriteDate,
        isHidden         = isHidden,
        volumeName       = volumeName,
        relativePath     = relativePath,
        isAvailable      = isAvailable,
        lastSeenAt       = lastSeenAt,
        sourceProvider   = sourceProvider,
        sourceTrackId    = sourceTrackId,
        isrc             = isrc,
        contentSha256    = contentSha256,
        recordingVersion = recordingVersion,
    )
}
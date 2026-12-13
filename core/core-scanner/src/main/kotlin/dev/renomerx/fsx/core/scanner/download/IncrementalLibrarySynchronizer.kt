/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.scanner.download

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import dev.renomerx.fsx.core.common.extensions.normalizeForSearch
import dev.renomerx.fsx.core.common.extensions.toSortTitle
import dev.renomerx.fsx.core.database.FsxDatabase
import dev.renomerx.fsx.core.database.entity.AlbumEntity
import dev.renomerx.fsx.core.database.entity.ArtistEntity
import dev.renomerx.fsx.core.database.entity.SongEntity
import dev.renomerx.fsx.core.database.mapper.toDomain
import dev.renomerx.fsx.core.model.Song
import dev.renomerx.fsx.core.scanner.LibraryReconciler
import dev.renomerx.fsx.core.scanner.metadata.AudioTagData
import dev.renomerx.fsx.core.scanner.metadata.InspectedAudioFile
import dev.renomerx.fsx.core.scanner.storage.PublicationResult
import timber.log.Timber
import java.io.File

/**
 * Targeted incremental MediaStore + Room library synchronizer for newly published
 * downloads and user-owned SAF imports. Avoids destructive full-library rebuilds
 * while preventing duplicate database entries under concurrent rescans.
 */
object IncrementalLibrarySynchronizer {

    fun upsertPublishedTrack(
        context: Context,
        db: FsxDatabase,
        publication: PublicationResult,
        inspected: InspectedAudioFile,
        tags: AudioTagData,
        providerName: String,
        sourceTrackId: String?,
        contentSha256: String?,
        offlineArtworkPath: String?,
    ): Song {
        val nowMs = System.currentTimeMillis()
        val nowSec = nowMs / 1000L

        val mediaRow = publication.mediaStoreUri?.let { uriStr ->
            queryMediaStoreSingle(context, uriStr)
        }

        val songDao = db.songDao()
        val albumDao = db.albumDao()
        val artistDao = db.artistDao()

        val title = tags.title?.takeIf { it.isNotBlank() }
            ?: mediaRow?.title
            ?: File(publication.fileName).nameWithoutExtension
        val artist = tags.artist?.takeIf { it.isNotBlank() }
            ?: mediaRow?.artist
            ?: "Unknown Artist"
        val album = tags.album?.takeIf { it.isNotBlank() }
            ?: mediaRow?.album
            ?: "FSX Downloads"
        val albumArtist = tags.albumArtist?.takeIf { it.isNotBlank() } ?: artist
        val genre = tags.genre?.takeIf { it.isNotBlank() } ?: mediaRow?.genre
        val duration = inspected.technical.durationMs?.takeIf { it > 0L }
            ?: mediaRow?.duration
            ?: 0L

        val contentUri = mediaRow?.contentUri ?: publication.mediaStoreUri ?: publication.displayPath
        val resolvedId = mediaRow?.id
            ?: publication.mediaStoreId
            ?: LibraryReconciler.stableArtistId("song:$contentUri")

        val albumId = mediaRow?.albumId?.takeIf { it > 0L }
            ?: LibraryReconciler.stableArtistId("album:${album.lowercase()}|${albumArtist.lowercase()}")

        val artworkUri = when {
            !offlineArtworkPath.isNullOrBlank() && File(offlineArtworkPath).exists() ->
                Uri.fromFile(File(offlineArtworkPath)).toString()
            mediaRow?.albumId != null && mediaRow.albumId > 0L ->
                ContentUris.withAppendedId(
                    Uri.parse("content://media/external/audio/albumart"),
                    mediaRow.albumId,
                ).toString()
            else -> null
        }

        val folderPath = mediaRow?.folderPath?.takeIf { it.isNotBlank() }
            ?: publication.relativePath.trimEnd('/')

        lateinit var savedEntity: SongEntity
        db.runInTransaction {
            val existing = songDao.findByContentUriSync(contentUri)
                ?: contentSha256?.let { songDao.findByContentSha256Sync(it) }
                ?: songDao.getAllSongsIncludingUnavailableSync().firstOrNull { it.id == resolvedId }

            val finalId = existing?.id ?: resolvedId
            savedEntity = SongEntity(
                id = finalId,
                title = title,
                sortTitle = title.toSortTitle(),
                albumId = albumId,
                album = album,
                albumArtist = albumArtist,
                artistName = artist,
                artists = existing?.artists,
                composer = existing?.composer,
                genre = genre,
                genres = existing?.genres,
                year = tags.year ?: existing?.year,
                releaseDate = tags.releaseDate ?: existing?.releaseDate,
                trackNumber = tags.trackNumber ?: existing?.trackNumber,
                discNumber = tags.discNumber ?: existing?.discNumber,
                duration = duration,
                bitrate = inspected.technical.bitrateKbps ?: existing?.bitrate,
                sampleRate = inspected.technical.sampleRateHz ?: existing?.sampleRate,
                channelCount = inspected.technical.channelCount ?: existing?.channelCount,
                codec = inspected.technical.codec,
                fileSize = publication.byteSize,
                filePath = mediaRow?.filePath ?: publication.displayPath,
                folderPath = folderPath,
                fileName = publication.fileName,
                contentUri = contentUri,
                artworkUri = artworkUri ?: existing?.artworkUri,
                hasEmbeddedArt = tags.artwork != null || (existing?.hasEmbeddedArt ?: false),
                hasExternalArt = offlineArtworkPath != null || (existing?.hasExternalArt ?: false),
                lyricsStatus = existing?.lyricsStatus ?: 0,
                hasEmbeddedLyrics = existing?.hasEmbeddedLyrics ?: false,
                replayGainTrack = existing?.replayGainTrack,
                replayGainAlbum = existing?.replayGainAlbum,
                replayGainPeak = existing?.replayGainPeak,
                bpm = existing?.bpm,
                comment = existing?.comment,
                grouping = existing?.grouping,
                dateAdded = existing?.dateAdded ?: nowSec,
                dateModified = nowSec,
                playCount = existing?.playCount ?: 0,
                lastPlayed = existing?.lastPlayed,
                isFavorite = existing?.isFavorite ?: false,
                favoriteDate = existing?.favoriteDate,
                isHidden = existing?.isHidden ?: false,
                searchNormalized = "$title $artist $album ${genre.orEmpty()}".normalizeForSearch(),
                volumeName = mediaRow?.volumeName ?: existing?.volumeName,
                relativePath = mediaRow?.relativePath ?: publication.relativePath,
                isAvailable = true,
                lastSeenAt = nowMs,
                sourceProvider = providerName,
                sourceTrackId = sourceTrackId ?: existing?.sourceTrackId,
                isrc = tags.isrc ?: existing?.isrc,
                contentSha256 = contentSha256 ?: existing?.contentSha256,
                recordingVersion = tags.recordingVersion ?: existing?.recordingVersion,
            )

            songDao.upsertSingleSync(savedEntity)

            // Incremental Album upsert
            val allVisible = songDao.getAllSongsIncludingUnavailableSync()
                .filter { !it.isHidden && it.isAvailable }
            val albumSongs = allVisible.filter { it.albumId == albumId }
            val existingAlbum = albumDao.getAllAlbumsSync().firstOrNull { it.id == albumId }
            albumDao.insertAllSync(
                listOf(
                    AlbumEntity(
                        id = albumId,
                        name = album,
                        sortName = album.toSortTitle(),
                        artist = albumArtist,
                        year = savedEntity.year ?: existingAlbum?.year,
                        songCount = albumSongs.size.coerceAtLeast(1),
                        totalDuration = albumSongs.sumOf { it.duration }.coerceAtLeast(duration),
                        artworkUri = existingAlbum?.artworkUri ?: savedEntity.artworkUri,
                        dateAdded = albumSongs.minOfOrNull { it.dateAdded } ?: nowSec,
                        isFavorite = existingAlbum?.isFavorite ?: false,
                    )
                )
            )

            // Incremental Artist upsert
            val artistSongs = allVisible.filter { it.artistName == artist }
            val existingArtist = artistDao.getAllArtistsSync().firstOrNull { it.name == artist }
            val artistId = existingArtist?.id ?: LibraryReconciler.stableArtistId(artist)
            artistDao.insertAllSync(
                listOf(
                    ArtistEntity(
                        id = artistId,
                        name = artist,
                        sortName = artist.toSortTitle(),
                        songCount = artistSongs.size.coerceAtLeast(1),
                        albumCount = artistSongs.map { it.albumId }.distinct().size.coerceAtLeast(1),
                        artworkUri = existingArtist?.artworkUri ?: savedEntity.artworkUri,
                        isFavorite = existingArtist?.isFavorite ?: false,
                    )
                )
            )
        }

        Timber.d("Incremental library sync upserted song id=${savedEntity.id} (${savedEntity.title})")
        return savedEntity.toDomain()
    }

    private data class MediaStoreRow(
        val id: Long,
        val title: String?,
        val artist: String?,
        val album: String?,
        val albumId: Long,
        val genre: String?,
        val duration: Long,
        val filePath: String,
        val folderPath: String,
        val contentUri: String,
        val volumeName: String?,
        val relativePath: String?,
    )

    private fun queryMediaStoreSingle(context: Context, uriString: String): MediaStoreRow? {
        val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return null
        if (uri.scheme != "content") return null
        return runCatching {
            val projection = buildList {
                add(MediaStore.Audio.Media._ID)
                add(MediaStore.Audio.Media.TITLE)
                add(MediaStore.Audio.Media.ARTIST)
                add(MediaStore.Audio.Media.ALBUM)
                add(MediaStore.Audio.Media.ALBUM_ID)
                add(MediaStore.Audio.Media.GENRE)
                add(MediaStore.Audio.Media.DURATION)
                add(MediaStore.Audio.Media.DATA)
                add(MediaStore.Audio.Media.DISPLAY_NAME)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    add(MediaStore.Audio.Media.VOLUME_NAME)
                    add(MediaStore.Audio.Media.RELATIVE_PATH)
                }
            }.toTypedArray()

            context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return null
                val id = c.getLong(c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID))
                val title = c.getColumnIndex(MediaStore.Audio.Media.TITLE).takeIf { it >= 0 }?.let { c.getString(it) }
                val artist = c.getColumnIndex(MediaStore.Audio.Media.ARTIST).takeIf { it >= 0 }?.let { c.getString(it) }
                val album = c.getColumnIndex(MediaStore.Audio.Media.ALBUM).takeIf { it >= 0 }?.let { c.getString(it) }
                val albumId = c.getColumnIndex(MediaStore.Audio.Media.ALBUM_ID).takeIf { it >= 0 }?.let { c.getLong(it) } ?: 0L
                val genre = c.getColumnIndex(MediaStore.Audio.Media.GENRE).takeIf { it >= 0 }?.let { c.getString(it) }
                val duration = c.getColumnIndex(MediaStore.Audio.Media.DURATION).takeIf { it >= 0 }?.let { c.getLong(it) } ?: 0L
                val data = c.getColumnIndex(MediaStore.Audio.Media.DATA).takeIf { it >= 0 }?.let { c.getString(it) }
                val name = c.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME).takeIf { it >= 0 }?.let { c.getString(it) }
                val vol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    c.getColumnIndex(MediaStore.Audio.Media.VOLUME_NAME).takeIf { it >= 0 }?.let { c.getString(it) }
                } else null
                val rel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    c.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH).takeIf { it >= 0 }?.let { c.getString(it) }
                } else null
                val path = data ?: listOfNotNull(rel?.trimEnd('/'), name).joinToString("/")
                val folder = data?.let { File(it).parent } ?: rel?.trimEnd('/') ?: ""
                MediaStoreRow(
                    id = id,
                    title = title?.takeIf { it.isNotBlank() },
                    artist = artist?.takeIf { it.isNotBlank() && !it.equals("<unknown>", true) },
                    album = album?.takeIf { it.isNotBlank() },
                    albumId = albumId,
                    genre = genre?.takeIf { it.isNotBlank() },
                    duration = duration,
                    filePath = path,
                    folderPath = folder,
                    contentUri = uriString,
                    volumeName = vol,
                    relativePath = rel,
                )
            }
        }.getOrNull()
    }
}

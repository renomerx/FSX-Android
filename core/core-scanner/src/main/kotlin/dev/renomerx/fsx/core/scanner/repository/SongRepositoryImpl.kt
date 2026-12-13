/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.scanner.repository

import dev.renomerx.fsx.core.database.dao.AlbumDao
import dev.renomerx.fsx.core.database.dao.ArtistDao
import dev.renomerx.fsx.core.database.dao.SongDao
import dev.renomerx.fsx.core.database.mapper.toDomain
import dev.renomerx.fsx.core.model.Album
import dev.renomerx.fsx.core.model.Artist
import dev.renomerx.fsx.core.model.Folder
import dev.renomerx.fsx.core.model.Genre
import dev.renomerx.fsx.core.model.Song
import dev.renomerx.fsx.core.model.SortDirection
import dev.renomerx.fsx.core.model.SortOption
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SongRepositoryImpl @Inject constructor(
    private val songDao: SongDao,
    private val albumDao: AlbumDao,
    private val artistDao: ArtistDao,
) : SongRepository {

    override fun getAllSongs(): Flow<List<Song>> =
        songDao.getAllSongs().map { list -> list.map { it.toDomain() } }

    override fun getAllAlbums(): Flow<List<Album>> =
        albumDao.getAllAlbums().map { list -> list.map { it.toDomain() } }

    override fun getAllArtists(): Flow<List<Artist>> =
        artistDao.getAllArtists().map { list -> list.map { it.toDomain() } }

    override fun getAllGenres(): Flow<List<Genre>> =
        songDao.getAllSongs().map { songs ->
            songs.mapNotNull { it.genre?.trim()?.takeIf { g -> g.isNotBlank() } }
                .groupBy { it }
                .entries
                .map { (name, list) ->
                    Genre(
                        id = dev.renomerx.fsx.core.scanner.LibraryReconciler.stableArtistId("genre:$name"),
                        name = name,
                        songCount = list.size,
                    )
                }
                .sortedBy { it.name }
        }

    override fun getAllFolders(): Flow<List<Folder>> =
        songDao.getFolderSummaries().map { summaries ->
            summaries.map { summary ->
                Folder(
                    id = dev.renomerx.fsx.core.scanner.LibraryReconciler.stableArtistId("folder:${summary.folderPath}"),
                    path = summary.folderPath,
                    name = File(summary.folderPath).name.ifBlank { summary.folderPath },
                    songCount = summary.songCount,
                    isExcluded = false,
                    isPinned = false,
                )
            }
        }

    override fun getFavoriteSongs(): Flow<List<Song>> =
        songDao.getFavoriteSongs().map { list -> list.map { it.toDomain() } }

    override fun getRecentlyAdded(limit: Int): Flow<List<Song>> =
        songDao.getRecentlyAdded(limit).map { list -> list.map { it.toDomain() } }

    override fun getRecentlyPlayed(limit: Int): Flow<List<Song>> =
        songDao.getRecentlyPlayed(limit).map { list -> list.map { it.toDomain() } }

    override fun getMostPlayed(limit: Int): Flow<List<Song>> =
        songDao.getMostPlayed(limit).map { list -> list.map { it.toDomain() } }

    override fun getSongsByAlbum(albumId: Long): Flow<List<Song>> =
        songDao.getSongsByAlbumId(albumId).map { list -> list.map { it.toDomain() } }

    override fun getSongsByArtist(artistName: String): Flow<List<Song>> =
        songDao.getSongsByArtistName(artistName).map { list -> list.map { it.toDomain() } }

    override fun getSongsByGenre(genre: String): Flow<List<Song>> =
        songDao.getSongsByGenre(genre).map { list -> list.map { it.toDomain() } }

    override fun getSongsByFolder(folderPath: String): Flow<List<Song>> =
        songDao.getSongsByFolder(folderPath).map { list -> list.map { it.toDomain() } }

    override fun getSongCount(): Flow<Int> = songDao.getSongCount()
    override fun getAlbumCount(): Flow<Int> = albumDao.getAlbumCount()
    override fun getArtistCount(): Flow<Int> = artistDao.getArtistCount()

    override suspend fun getSongById(id: Long): Song? =
        songDao.getSongById(id)?.toDomain()

    override suspend fun findMatchingLocalSong(
        title: String,
        artist: String,
        isrc: String?,
        sourceProvider: String?,
        sourceTrackId: String?,
    ): Song? {
        if (!isrc.isNullOrBlank()) {
            songDao.findByIsrc(isrc.trim())?.let { return it.toDomain() }
        }
        if (!sourceProvider.isNullOrBlank() && !sourceTrackId.isNullOrBlank()) {
            songDao.findBySourceTrack(sourceProvider, sourceTrackId)?.let { return it.toDomain() }
        }
        if (title.isNotBlank() && artist.isNotBlank()) {
            songDao.findByTitleAndArtist(title.trim(), artist.trim())?.let { return it.toDomain() }
        }
        return null
    }

    override suspend fun searchSongs(query: String): List<Song> =
        songDao.searchSongs(query.lowercase().trim()).map { it.toDomain() }

    override suspend fun setFavorite(id: Long, isFavorite: Boolean) {
        songDao.setFavorite(id, isFavorite, if (isFavorite) System.currentTimeMillis() else null)
    }

    override suspend fun incrementPlayCount(id: Long) {
        songDao.incrementPlayCount(id, System.currentTimeMillis())
    }
}
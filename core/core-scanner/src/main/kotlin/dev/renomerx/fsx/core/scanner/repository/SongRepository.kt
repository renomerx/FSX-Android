/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.scanner.repository

import dev.renomerx.fsx.core.model.Album
import dev.renomerx.fsx.core.model.Artist
import dev.renomerx.fsx.core.model.Folder
import dev.renomerx.fsx.core.model.Genre
import dev.renomerx.fsx.core.model.Song
import dev.renomerx.fsx.core.model.SortDirection
import dev.renomerx.fsx.core.model.SortOption
import kotlinx.coroutines.flow.Flow

interface SongRepository {
    fun getAllSongs(): Flow<List<Song>>
    fun getAllAlbums(): Flow<List<Album>>
    fun getAllArtists(): Flow<List<Artist>>
    fun getAllGenres(): Flow<List<Genre>>
    fun getAllFolders(): Flow<List<Folder>>
    fun getFavoriteSongs(): Flow<List<Song>>
    fun getRecentlyAdded(limit: Int = 50): Flow<List<Song>>
    fun getRecentlyPlayed(limit: Int = 50): Flow<List<Song>>
    fun getMostPlayed(limit: Int = 50): Flow<List<Song>>
    fun getSongsByAlbum(albumId: Long): Flow<List<Song>>
    fun getSongsByArtist(artistName: String): Flow<List<Song>>
    fun getSongsByGenre(genre: String): Flow<List<Song>>
    fun getSongsByFolder(folderPath: String): Flow<List<Song>>
    fun getSongCount(): Flow<Int>
    fun getAlbumCount(): Flow<Int>
    fun getArtistCount(): Flow<Int>
    suspend fun getSongById(id: Long): Song?
    suspend fun findMatchingLocalSong(
        title: String,
        artist: String,
        isrc: String? = null,
        sourceProvider: String? = null,
        sourceTrackId: String? = null,
    ): Song?
    suspend fun searchSongs(query: String): List<Song>
    suspend fun setFavorite(id: Long, isFavorite: Boolean)
    suspend fun incrementPlayCount(id: Long)
}
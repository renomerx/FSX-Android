/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.database.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import dev.renomerx.fsx.core.database.entity.SongEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface SongDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(songs: List<SongEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertAllSync(songs: List<SongEntity>)

    @Upsert
    fun upsertAllSync(songs: List<SongEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(song: SongEntity)

    @Query("SELECT * FROM songs WHERE is_hidden = 0 AND is_available = 1 ORDER BY sort_title ASC")
    fun getAllSongs(): Flow<List<SongEntity>>

    @Query("SELECT * FROM songs WHERE is_hidden = 0 AND is_available = 1 ORDER BY sort_title ASC")
    suspend fun getAllSongsSync(): List<SongEntity>

    @Query("SELECT * FROM songs")
    fun getAllSongsIncludingUnavailableSync(): List<SongEntity>

    @Query("SELECT * FROM songs WHERE id = :id")
    suspend fun getSongById(id: Long): SongEntity?

    @Query("SELECT * FROM songs WHERE content_uri = :contentUri LIMIT 1")
    fun findByContentUriSync(contentUri: String): SongEntity?

    @Query("SELECT * FROM songs WHERE content_sha256 = :sha256 AND is_available = 1 LIMIT 1")
    fun findByContentSha256Sync(sha256: String): SongEntity?

    @Query("SELECT * FROM songs WHERE isrc = :isrc AND is_available = 1 LIMIT 1")
    suspend fun findByIsrc(isrc: String): SongEntity?

    @Query("SELECT * FROM songs WHERE LOWER(title) = LOWER(:title) AND LOWER(artist_name) = LOWER(:artist) AND is_available = 1 LIMIT 1")
    suspend fun findByTitleAndArtist(title: String, artist: String): SongEntity?

    @Query("SELECT * FROM songs WHERE source_provider = :provider AND source_track_id = :sourceTrackId AND is_available = 1 LIMIT 1")
    suspend fun findBySourceTrack(provider: String, sourceTrackId: String): SongEntity?

    @Upsert
    fun upsertSingleSync(song: SongEntity)

    @Query("SELECT * FROM songs WHERE id = :id")
    fun observeSongById(id: Long): Flow<SongEntity?>

    @Query("SELECT * FROM songs WHERE id IN (:ids)")
    suspend fun getSongsByIds(ids: List<Long>): List<SongEntity>

    @Query("SELECT COUNT(*) FROM songs WHERE is_hidden = 0 AND is_available = 1")
    fun getSongCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM songs WHERE is_hidden = 0 AND is_available = 1")
    suspend fun getSongCountSync(): Int

    @Query("SELECT * FROM songs WHERE album_id = :albumId AND is_hidden = 0 AND is_available = 1 ORDER BY disc_number ASC, track_number ASC")
    fun getSongsByAlbumId(albumId: Long): Flow<List<SongEntity>>

    @Query("SELECT * FROM songs WHERE artist_name = :artistName AND is_hidden = 0 AND is_available = 1 ORDER BY sort_title ASC")
    fun getSongsByArtistName(artistName: String): Flow<List<SongEntity>>

    @Query("SELECT * FROM songs WHERE genre = :genre AND is_hidden = 0 AND is_available = 1 ORDER BY sort_title ASC")
    fun getSongsByGenre(genre: String): Flow<List<SongEntity>>

    @Query("SELECT * FROM songs WHERE folder_path = :folderPath AND is_hidden = 0 AND is_available = 1 ORDER BY file_name ASC")
    fun getSongsByFolder(folderPath: String): Flow<List<SongEntity>>

    @Query("SELECT * FROM songs WHERE is_favorite = 1 AND is_hidden = 0 AND is_available = 1 ORDER BY favorite_date DESC")
    fun getFavoriteSongs(): Flow<List<SongEntity>>

    @Query("UPDATE songs SET is_favorite = :isFav, favorite_date = :date WHERE id = :id")
    suspend fun setFavorite(id: Long, isFav: Boolean, date: Long?)

    @Query("SELECT * FROM songs WHERE is_hidden = 0 AND is_available = 1 ORDER BY date_added DESC LIMIT :limit")
    fun getRecentlyAdded(limit: Int = 50): Flow<List<SongEntity>>

    @Query("SELECT * FROM songs WHERE last_played IS NOT NULL AND is_hidden = 0 AND is_available = 1 ORDER BY last_played DESC LIMIT :limit")
    fun getRecentlyPlayed(limit: Int = 50): Flow<List<SongEntity>>

    @Query("SELECT * FROM songs WHERE play_count > 0 AND is_hidden = 0 AND is_available = 1 ORDER BY play_count DESC LIMIT :limit")
    fun getMostPlayed(limit: Int = 50): Flow<List<SongEntity>>

    @Query("UPDATE songs SET play_count = play_count + 1, last_played = :ts WHERE id = :id")
    suspend fun incrementPlayCount(id: Long, ts: Long)

    @Query("SELECT * FROM songs WHERE is_hidden = 0 AND is_available = 1 AND (search_normalized LIKE '%' || :q || '%' OR title LIKE '%' || :q || '%' OR artist_name LIKE '%' || :q || '%') ORDER BY sort_title ASC LIMIT :limit")
    suspend fun searchSongs(q: String, limit: Int = 100): List<SongEntity>

    @Update
    suspend fun update(song: SongEntity)

    @Delete
    suspend fun delete(song: SongEntity)

    @Query("DELETE FROM songs WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    @Query("DELETE FROM songs WHERE id IN (:ids)")
    fun deleteByIdsSync(ids: List<Long>)

    @Query("UPDATE songs SET is_available = 0 WHERE id IN (:ids)")
    fun markUnavailableSync(ids: List<Long>)

    @Query("UPDATE playlist_songs SET song_id = :newId WHERE song_id = :oldId")
    fun remapSongIdInPlaylistsSync(oldId: Long, newId: Long)

    @Query("UPDATE play_history SET song_id = :newId WHERE song_id = :oldId")
    fun remapSongIdInHistorySync(oldId: Long, newId: Long)

    @Query("UPDATE lyrics_cache SET song_id = :newId WHERE song_id = :oldId")
    fun remapSongIdInLyricsSync(oldId: Long, newId: Long)

    @Query("UPDATE queue_items SET song_id = :newId WHERE song_id = :oldId")
    fun remapSongIdInQueueSync(oldId: Long, newId: Long)

    @Query("UPDATE queue_state SET current_song_id = :newId WHERE current_song_id = :oldId")
    fun remapSongIdInQueueStateSync(oldId: Long, newId: Long)

    @Query("DELETE FROM songs")
    suspend fun deleteAll()

    @Query("DELETE FROM songs")
    fun deleteAllSync()

    @Query("SELECT id FROM songs")
    suspend fun getAllSongIds(): List<Long>

    @Query("SELECT DISTINCT folder_path FROM songs WHERE is_hidden = 0 AND is_available = 1 ORDER BY folder_path ASC")
    fun getAllFolders(): Flow<List<String>>

    @Query("SELECT folder_path AS folderPath, COUNT(*) AS songCount FROM songs WHERE is_hidden = 0 AND is_available = 1 GROUP BY folder_path ORDER BY folder_path ASC")
    fun getFolderSummaries(): Flow<List<FolderSummary>>

    @Query("SELECT SUM(file_size) FROM songs WHERE is_hidden = 0 AND is_available = 1")
    fun getTotalSize(): Flow<Long?>

    @Query("SELECT SUM(duration) FROM songs WHERE is_hidden = 0 AND is_available = 1")
    fun getTotalDuration(): Flow<Long?>
}

data class FolderSummary(
    val folderPath: String,
    val songCount: Int,
)

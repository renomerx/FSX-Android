/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.scanner.repository

import com.google.common.truth.Truth.assertThat
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.database.DbTransactionRunner
import dev.renomerx.fsx.core.database.dao.FolderSummary
import dev.renomerx.fsx.core.database.dao.PlaylistDao
import dev.renomerx.fsx.core.database.dao.SongDao
import dev.renomerx.fsx.core.database.entity.PlaylistEntity
import dev.renomerx.fsx.core.database.entity.PlaylistSongEntity
import dev.renomerx.fsx.core.database.entity.SongEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class PlaylistRepositoryTest {

    private lateinit var playlistDao: FakePlaylistDao
    private lateinit var songDao: FakeSongDao
    private lateinit var repo: PlaylistRepositoryImpl

    private fun songEntity(id: Long, duration: Long = 180_000L, available: Boolean = true) = SongEntity(
        id = id,
        title = "Song $id",
        sortTitle = "song $id",
        albumId = 1L,
        album = "Album",
        albumArtist = "Artist",
        artistName = "Artist",
        artists = null,
        composer = null,
        genre = null,
        genres = null,
        year = 2024,
        releaseDate = null,
        trackNumber = id.toInt(),
        discNumber = 1,
        duration = duration,
        bitrate = null,
        sampleRate = null,
        channelCount = null,
        codec = "mp3",
        fileSize = 4_000_000L,
        filePath = "/music/$id.mp3",
        folderPath = "/music",
        fileName = "$id.mp3",
        contentUri = "content://media/external/audio/media/$id",
        artworkUri = null,
        hasEmbeddedArt = false,
        hasExternalArt = false,
        lyricsStatus = 0,
        hasEmbeddedLyrics = false,
        replayGainTrack = null,
        replayGainAlbum = null,
        replayGainPeak = null,
        bpm = null,
        comment = null,
        grouping = null,
        dateAdded = 100L,
        dateModified = 100L,
        searchNormalized = "song $id artist album",
        isAvailable = available,
    )

    @BeforeEach
    fun setup() {
        songDao = FakeSongDao(
            listOf(
                songEntity(1L, 120_000L),
                songEntity(2L, 180_000L),
                songEntity(3L, 240_000L),
            )
        )
        playlistDao = FakePlaylistDao(songDao)
        repo = PlaylistRepositoryImpl(
            playlistDao = playlistDao,
            songDao = songDao,
            txRunner = object : DbTransactionRunner {
                override suspend fun <T> runInTransaction(block: suspend () -> T): T = block()
            },
        )
    }

    @Test
    fun `createPlaylist rejects blank names`() = runTest {
        val result = repo.createPlaylist("   ")
        assertThat(result).isInstanceOf(FsxResult.Error::class.java)
    }

    @Test
    fun `createPlaylist, renamePlaylist, and deletePlaylist work deterministically`() = runTest {
        val created = repo.createPlaylist("Workout") as FsxResult.Success
        val id = created.data

        assertThat(repo.observePlaylists().first().map { it.name }).containsExactly("Workout")

        val renamed = repo.renamePlaylist(id, "Morning Run")
        assertThat(renamed).isInstanceOf(FsxResult.Success::class.java)
        assertThat(repo.observePlaylists().first().single().name).isEqualTo("Morning Run")

        val deleted = repo.deletePlaylist(id)
        assertThat(deleted).isInstanceOf(FsxResult.Success::class.java)
        assertThat(repo.observePlaylists().first()).isEmpty()
    }

    @Test
    fun `addSongToPlaylist completes without hanging and enforces duplicate policy`() = runTest {
        val id = (repo.createPlaylist("Favorites Mix") as FsxResult.Success).data

        val firstAdd = repo.addSongToPlaylist(id, 1L, DuplicatePolicy.SKIP) as FsxResult.Success
        assertThat(firstAdd.data).isTrue()

        val dupSkip = repo.addSongToPlaylist(id, 1L, DuplicatePolicy.SKIP) as FsxResult.Success
        assertThat(dupSkip.data).isFalse()

        val dupAllow = repo.addSongToPlaylist(id, 1L, DuplicatePolicy.ALLOW) as FsxResult.Success
        assertThat(dupAllow.data).isTrue()

        val entries = playlistDao.getPlaylistSongEntriesSync(id)
        assertThat(entries.map { it.songId to it.orderIndex }).containsExactly(1L to 0, 1L to 1).inOrder()
    }

    @Test
    fun `batch add, remove, and reorder maintain contiguous orderIndex and accurate stats`() = runTest {
        val id = (repo.createPlaylist("Roadtrip") as FsxResult.Success).data
        val addedCount = (repo.addSongsToPlaylist(id, listOf(1L, 2L, 3L, 2L)) as FsxResult.Success).data
        assertThat(addedCount).isEqualTo(3)

        var playlist = repo.observePlaylist(id).first()!!
        assertThat(playlist.songCount).isEqualTo(3)
        assertThat(playlist.totalDuration).isEqualTo(540_000L)

        // Move index 0 (song 1) to index 2 -> [2, 3, 1]
        assertThat(repo.reorderPlaylistSongs(id, 0, 2)).isInstanceOf(FsxResult.Success::class.java)
        assertThat(playlistDao.getPlaylistSongIdsSync(id)).containsExactly(2L, 3L, 1L).inOrder()

        // Remove song 3 -> [2, 1] with contiguous order indices 0, 1
        assertThat(repo.removeSongFromPlaylist(id, 3L)).isInstanceOf(FsxResult.Success::class.java)
        val remaining = playlistDao.getPlaylistSongEntriesSync(id)
        assertThat(remaining.map { it.songId to it.orderIndex }).containsExactly(2L to 0, 1L to 1).inOrder()

        playlist = repo.observePlaylist(id).first()!!
        assertThat(playlist.songCount).isEqualTo(2)
        assertThat(playlist.totalDuration).isEqualTo(300_000L)
    }

    @Test
    fun `playlist associations survive temporary unavailability during rescan and return on restore`() = runTest {
        val id = (repo.createPlaylist("Saved") as FsxResult.Success).data
        repo.addSongsToPlaylist(id, listOf(1L, 2L))

        // Simulate SD card unmounted: song 2 marked unavailable
        songDao.markUnavailableSync(listOf(2L))
        assertThat(repo.observePlaylistSongs(id).first().map { it.id }).containsExactly(1L)

        // Song 2 returns on next scan: playlist entry is preserved and visible again
        songDao.restoreAvailability(listOf(2L))
        assertThat(repo.observePlaylistSongs(id).first().map { it.id }).containsExactly(1L, 2L).inOrder()
    }

    private class FakeSongDao(initial: List<SongEntity>) : SongDao {
        private val state = MutableStateFlow(initial)
        override suspend fun insertAll(songs: List<SongEntity>) { insertAllSync(songs) }
        override fun insertAllSync(songs: List<SongEntity>) {
            val byId = state.value.associateBy { it.id }.toMutableMap()
            songs.forEach { byId[it.id] = it }
            state.value = byId.values.toList()
        }
        override fun upsertAllSync(songs: List<SongEntity>) = insertAllSync(songs)
        override suspend fun insert(song: SongEntity) = insertAllSync(listOf(song))
        override fun getAllSongs(): Flow<List<SongEntity>> = state.map { it.filter { s -> !s.isHidden && s.isAvailable } }
        override suspend fun getAllSongsSync(): List<SongEntity> = state.value.filter { !it.isHidden && it.isAvailable }
        override fun getAllSongsIncludingUnavailableSync(): List<SongEntity> = state.value
        override suspend fun getSongById(id: Long): SongEntity? = state.value.firstOrNull { it.id == id }
        override fun findByContentUriSync(contentUri: String): SongEntity? = state.value.firstOrNull { it.contentUri == contentUri }
        override fun findByContentSha256Sync(sha256: String): SongEntity? = state.value.firstOrNull { it.contentSha256 == sha256 && it.isAvailable }
        override suspend fun findByIsrc(isrc: String): SongEntity? = state.value.firstOrNull { it.isrc == isrc && it.isAvailable }
        override suspend fun findByTitleAndArtist(title: String, artist: String): SongEntity? =
            state.value.firstOrNull { it.title.equals(title, true) && it.artistName.equals(artist, true) && it.isAvailable }
        override suspend fun findBySourceTrack(provider: String, sourceTrackId: String): SongEntity? =
            state.value.firstOrNull { it.sourceProvider == provider && it.sourceTrackId == sourceTrackId && it.isAvailable }
        override fun upsertSingleSync(song: SongEntity) = insertAllSync(listOf(song))
        override fun observeSongById(id: Long): Flow<SongEntity?> = state.map { it.firstOrNull { s -> s.id == id } }
        override suspend fun getSongsByIds(ids: List<Long>): List<SongEntity> = state.value.filter { it.id in ids }
        override fun getSongCount(): Flow<Int> = getAllSongs().map { it.size }
        override suspend fun getSongCountSync(): Int = getAllSongsSync().size
        override fun getSongsByAlbumId(albumId: Long): Flow<List<SongEntity>> = getAllSongs()
        override fun getSongsByArtistName(artistName: String): Flow<List<SongEntity>> = getAllSongs()
        override fun getSongsByGenre(genre: String): Flow<List<SongEntity>> = getAllSongs()
        override fun getSongsByFolder(folderPath: String): Flow<List<SongEntity>> = getAllSongs()
        override fun getFavoriteSongs(): Flow<List<SongEntity>> = getAllSongs()
        override suspend fun setFavorite(id: Long, isFav: Boolean, date: Long?) {}
        override fun getRecentlyAdded(limit: Int): Flow<List<SongEntity>> = getAllSongs()
        override fun getRecentlyPlayed(limit: Int): Flow<List<SongEntity>> = getAllSongs()
        override fun getMostPlayed(limit: Int): Flow<List<SongEntity>> = getAllSongs()
        override suspend fun incrementPlayCount(id: Long, ts: Long) {}
        override suspend fun searchSongs(q: String, limit: Int): List<SongEntity> = emptyList()
        override suspend fun update(song: SongEntity) = insert(song)
        override suspend fun delete(song: SongEntity) { state.value = state.value.filterNot { it.id == song.id } }
        override suspend fun deleteByIds(ids: List<Long>) = deleteByIdsSync(ids)
        override fun deleteByIdsSync(ids: List<Long>) { state.value = state.value.filterNot { it.id in ids } }
        override fun markUnavailableSync(ids: List<Long>) {
            state.value = state.value.map { if (it.id in ids) it.copy(isAvailable = false) else it }
        }
        fun restoreAvailability(ids: List<Long>) {
            state.value = state.value.map { if (it.id in ids) it.copy(isAvailable = true) else it }
        }
        override fun remapSongIdInPlaylistsSync(oldId: Long, newId: Long) {}
        override fun remapSongIdInHistorySync(oldId: Long, newId: Long) {}
        override fun remapSongIdInLyricsSync(oldId: Long, newId: Long) {}
        override fun remapSongIdInQueueSync(oldId: Long, newId: Long) {}
        override fun remapSongIdInQueueStateSync(oldId: Long, newId: Long) {}
        override suspend fun deleteAll() { state.value = emptyList() }
        override fun deleteAllSync() { state.value = emptyList() }
        override suspend fun getAllSongIds(): List<Long> = state.value.map { it.id }
        override fun getAllFolders(): Flow<List<String>> = MutableStateFlow(emptyList())
        override fun getFolderSummaries(): Flow<List<FolderSummary>> = MutableStateFlow(emptyList())
        override fun getTotalSize(): Flow<Long?> = MutableStateFlow(0L)
        override fun getTotalDuration(): Flow<Long?> = MutableStateFlow(0L)
    }

    private class FakePlaylistDao(private val songDao: FakeSongDao) : PlaylistDao {
        private var nextId = 1L
        private val playlists = MutableStateFlow<List<PlaylistEntity>>(emptyList())
        private val entries = MutableStateFlow<List<PlaylistSongEntity>>(emptyList())

        override suspend fun insertPlaylist(playlist: PlaylistEntity): Long {
            val id = if (playlist.id == 0L) nextId++ else playlist.id
            val entity = playlist.copy(id = id)
            playlists.value = playlists.value.filterNot { it.id == id } + entity
            return id
        }
        override suspend fun updatePlaylist(playlist: PlaylistEntity) {
            playlists.value = playlists.value.map { if (it.id == playlist.id) playlist else it }
        }
        override suspend fun deletePlaylist(playlist: PlaylistEntity) = deletePlaylistById(playlist.id)
        override suspend fun deletePlaylistById(id: Long) {
            playlists.value = playlists.value.filterNot { it.id == id }
            entries.value = entries.value.filterNot { it.playlistId == id }
        }
        override fun getAllPlaylists(): Flow<List<PlaylistEntity>> = playlists
        override fun getAllPlaylistIdsSync(): List<Long> = playlists.value.map { it.id }
        override suspend fun getPlaylistById(id: Long): PlaylistEntity? = playlists.value.firstOrNull { it.id == id }
        override fun observePlaylistById(id: Long): Flow<PlaylistEntity?> = playlists.map { it.firstOrNull { p -> p.id == id } }
        override suspend fun insertPlaylistSongs(songs: List<PlaylistSongEntity>) {
            entries.value = entries.value + songs
        }
        override fun getPlaylistSongIds(playlistId: Long): Flow<List<Long>> =
            entries.map { list -> list.filter { it.playlistId == playlistId }.sortedBy { it.orderIndex }.map { it.songId } }
        override suspend fun getPlaylistSongIdsSync(playlistId: Long): List<Long> =
            entries.value.filter { it.playlistId == playlistId }.sortedBy { it.orderIndex }.map { it.songId }
        override suspend fun getPlaylistSongEntriesSync(playlistId: Long): List<PlaylistSongEntity> =
            entries.value.filter { it.playlistId == playlistId }.sortedBy { it.orderIndex }
        override suspend fun removeFromPlaylist(playlistId: Long, songId: Long) {
            entries.value = entries.value.filterNot { it.playlistId == playlistId && it.songId == songId }
        }
        override suspend fun clearPlaylist(playlistId: Long) {
            entries.value = entries.value.filterNot { it.playlistId == playlistId }
        }
        override fun getPlaylistCount(): Flow<Int> = playlists.map { it.size }
        override suspend fun getAvailableSongCountSync(playlistId: Long): Int = getAvailableSongCountRawSync(playlistId)
        override suspend fun getAvailableTotalDurationSync(playlistId: Long): Long = getAvailableTotalDurationRawSync(playlistId)
        override fun getAvailableSongCountRawSync(playlistId: Long): Int {
            val available = songDao.getAllSongsIncludingUnavailableSync().filter { !it.isHidden && it.isAvailable }.map { it.id }.toSet()
            return entries.value.count { it.playlistId == playlistId && it.songId in available }
        }
        override fun getAvailableTotalDurationRawSync(playlistId: Long): Long {
            val songsById = songDao.getAllSongsIncludingUnavailableSync().filter { !it.isHidden && it.isAvailable }.associateBy { it.id }
            return entries.value.filter { it.playlistId == playlistId }.sumOf { songsById[it.songId]?.duration ?: 0L }
        }
        override suspend fun updatePlaylistStats(playlistId: Long, songCount: Int, totalDuration: Long, modifiedAt: Long) =
            updatePlaylistStatsSync(playlistId, songCount, totalDuration, modifiedAt)
        override fun updatePlaylistStatsSync(playlistId: Long, songCount: Int, totalDuration: Long, modifiedAt: Long) {
            playlists.value = playlists.value.map {
                if (it.id == playlistId) it.copy(songCount = songCount, totalDuration = totalDuration, modifiedAt = modifiedAt) else it
            }
        }
    }
}

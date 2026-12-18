/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.media.service

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dagger.hilt.android.AndroidEntryPoint
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.database.dao.SongDao
import dev.renomerx.fsx.core.database.mapper.toDomain
import dev.renomerx.fsx.core.datastore.FsxPreferences
import dev.renomerx.fsx.core.datastore.OnlinePlaybackQuality
import dev.renomerx.fsx.core.media.cache.PlaybackCacheManager
import dev.renomerx.fsx.core.media.queue.QueueManager
import dev.renomerx.fsx.core.media.state.PersistedPlaybackState
import dev.renomerx.fsx.core.media.state.PlaybackStateStore
import dev.renomerx.fsx.core.model.LyricsStatus
import dev.renomerx.fsx.core.model.RepeatMode
import dev.renomerx.fsx.core.model.ShuffleMode
import dev.renomerx.fsx.core.model.Song
import dev.renomerx.fsx.core.provider.PermittedExtractionAdapter
import dev.renomerx.fsx.core.provider.ProviderPlaybackDiagnosticsSink
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.provider.TypeTubeSourceUrlPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

data class OnlinePlaybackStatus(
    val isResolving: Boolean = false,
    val activeTitle: String? = null,
    val sourcePlatform: String? = null,
    val errorMessage: String? = null,
)

/**
 * Single authoritative Media3 [MediaSessionService] for FSX playback.
 * Owns the [ExoPlayer], [MediaSession], [PlaybackCacheManager] SimpleCache source,
 * lazy remote stream resolution, queue synchronization with [QueueManager], error recovery,
 * and debounced [PlaybackStateStore] persistence.
 */
@OptIn(UnstableApi::class)
@AndroidEntryPoint
class FsxPlaybackService : MediaSessionService() {

    @Inject lateinit var queueManager: QueueManager
    @Inject lateinit var playbackStateStore: PlaybackStateStore
    @Inject lateinit var songDao: SongDao
    @Inject lateinit var playbackCacheManager: PlaybackCacheManager
    @Inject lateinit var extractionAdapter: PermittedExtractionAdapter
    @Inject lateinit var providerPlaybackDiagnosticsSink: ProviderPlaybackDiagnosticsSink
    @Inject lateinit var preferences: FsxPreferences

    private lateinit var player: ExoPlayer
    private lateinit var mediaSession: MediaSession
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var persistJob: Job? = null
    private var remoteResolveJob: Job? = null
    private var remotePlaybackVerifyJob: Job? = null
    private val resolveGeneration = AtomicLong(0L)
    private val retriedExpiredKeys = Collections.synchronizedSet(mutableSetOf<String>())
    private val verifiedRemotePlaybackKeys = Collections.synchronizedSet(mutableSetOf<String>())
    private var lastRecordedPlaySongId: Long = -1L

    companion object {
        const val CMD_SET_QUEUE = "fsx_set_queue"
        const val CMD_PLAY_SONG_AT_INDEX = "fsx_play_at_index"
        const val CMD_ADD_TO_QUEUE = "fsx_add_to_queue"
        const val CMD_ADD_NEXT = "fsx_add_next"
        const val CMD_REMOVE_FROM_QUEUE = "fsx_remove_from_queue"
        const val CMD_MOVE_QUEUE_ITEM = "fsx_move_queue_item"
        const val CMD_TOGGLE_SHUFFLE = "fsx_toggle_shuffle"
        const val CMD_SET_REPEAT_MODE = "fsx_set_repeat_mode"
        const val CMD_SAVE_STATE = "fsx_save_state"
        const val CMD_GET_AUDIO_SESSION = "fsx_get_audio_session"

        const val CMD_PLAY_REMOTE_MEDIA = "fsx_play_remote_media"
        const val CMD_ADD_REMOTE_NEXT = "fsx_add_remote_next"
        const val CMD_ADD_REMOTE_TO_QUEUE = "fsx_add_remote_to_queue"

        const val ARG_SONG_IDS = "song_ids"
        const val ARG_INDEX = "index"
        const val ARG_FROM_INDEX = "from_index"
        const val ARG_TO_INDEX = "to_index"
        const val ARG_REPEAT_MODE = "repeat_mode"
        const val ARG_AUDIO_SESSION_ID = "audio_session_id"

        const val ARG_REMOTE_CANONICAL_ID = "remote_canonical_id"
        const val ARG_REMOTE_TITLE = "remote_title"
        const val ARG_REMOTE_ARTIST = "remote_artist"
        const val ARG_REMOTE_ALBUM = "remote_album"
        const val ARG_REMOTE_ARTWORK = "remote_artwork"
        const val ARG_REMOTE_DURATION_MS = "remote_duration_ms"
        const val ARG_REMOTE_STREAM_URL = "remote_stream_url"
        const val ARG_REMOTE_EXTRACTOR_URL = "remote_extractor_url"
        const val ARG_REMOTE_FORMAT_ID = "remote_format_id"
        const val ARG_REMOTE_MIME = "remote_mime"
        const val ARG_REMOTE_PLATFORM = "remote_platform"
        const val ARG_REMOTE_PROVIDER = "remote_provider"
        const val ARG_REMOTE_TRACK_ID = "remote_track_id"
        const val ARG_REMOTE_ISRC = "remote_isrc"

        private const val PERSIST_DEBOUNCE_MS = 1_500L

        private val _playbackError = MutableStateFlow<String?>(null)
        val playbackError: StateFlow<String?> = _playbackError.asStateFlow()

        private val _onlineStatus = MutableStateFlow(OnlinePlaybackStatus())
        val onlineStatus: StateFlow<OnlinePlaybackStatus> = _onlineStatus.asStateFlow()

        fun clearPlaybackError() {
            _playbackError.value = null
            _onlineStatus.value = _onlineStatus.value.copy(errorMessage = null)
        }
    }

    override fun onCreate() {
        super.onCreate()
        buildPlayer()
        buildMediaSession()
        restorePlaybackState()
        Timber.d("FsxPlaybackService created, audioSessionId=${player.audioSessionId}")
    }

    private fun buildPlayer() {
        val cachedMediaSourceFactory = DefaultMediaSourceFactory(this)
            .setDataSourceFactory(playbackCacheManager.cacheDataSourceFactory)

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(cachedMediaSourceFactory)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                remotePlaybackVerifyJob?.cancel()
                val index = player.currentMediaItemIndex
                if (index >= 0) {
                    queueManager.setCurrentIndex(index)
                }
                _playbackError.value = null
                val activeSong = queueManager.state.value.currentSong
                if (activeSong != null && activeSong.isRemoteStream && activeSong.contentUri.isBlank() && !activeSong.streamExtractorUrl.isNullOrBlank()) {
                    // Queue advanced to an unresolved remote queue entry -> resolve lazily now
                    resolveAndPlayRemoteSong(activeSong, replaceIndex = index, autoPlay = true)
                }
                recordPlayIfStarted(mediaItem)
                playbackCacheManager.refreshCacheUsage()
                persistDebounced()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    _playbackError.value = null
                    if (player.isPlaying) {
                        scheduleRemotePlaybackVerification()
                    }
                }
                persistDebounced()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) {
                    recordPlayIfStarted(player.currentMediaItem)
                    if (player.playbackState == Player.STATE_READY) {
                        scheduleRemotePlaybackVerification()
                    }
                } else {
                    remotePlaybackVerifyJob?.cancel()
                }
                persistDebounced()
            }

            override fun onRepeatModeChanged(repeatMode: Int) {
                val mapped = when (repeatMode) {
                    Player.REPEAT_MODE_ONE -> RepeatMode.ONE
                    Player.REPEAT_MODE_ALL -> RepeatMode.ALL
                    else -> RepeatMode.OFF
                }
                queueManager.setRepeatMode(mapped)
                persistDebounced()
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                // Keep QueueManager authoritative for shuffled order while reflecting UI toggle
                val target = if (shuffleModeEnabled) ShuffleMode.ON else ShuffleMode.OFF
                if (queueManager.state.value.shuffleMode != target) {
                    applyShuffleToQueueAndPlayer(target)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val currentSong = queueManager.state.value.currentSong
                val cacheKey = currentSong?.remoteCacheKey
                val isHttpBadStatus = error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                if (isHttpBadStatus &&
                    currentSong != null &&
                    currentSong.isRemoteStream &&
                    !currentSong.streamExtractorUrl.isNullOrBlank() &&
                    cacheKey != null &&
                    retriedExpiredKeys.add(cacheKey)
                ) {
                    val resumePos = player.currentPosition.coerceAtLeast(0L)
                    val idx = player.currentMediaItemIndex.coerceAtLeast(0)
                    playbackCacheManager.evictKey(cacheKey)
                    Timber.i("Remote playback stream may have expired for ${currentSong.title}; re-resolving fresh URL at pos=$resumePos")
                    resolveAndPlayRemoteSong(
                        song = currentSong.copy(contentUri = ""),
                        replaceIndex = idx,
                        resumePositionMs = resumePos,
                        autoPlay = true,
                    )
                    return
                }

                val songTitle = player.currentMediaItem?.mediaMetadata?.title?.toString()
                val msg = buildString {
                    append("Unable to play")
                    if (!songTitle.isNullOrBlank()) append(" \"$songTitle\"")
                    append(": ${error.errorCodeName}")
                }
                val isTypeTubeSource = isTypeTubeProvider(currentSong?.sourceProvider)
                if (isTypeTubeSource) {
                    Timber.e("TypeTube Media3 playback failed at index ${player.currentMediaItemIndex}; error=${error.errorCodeName}")
                } else {
                    Timber.e(error, "Playback error at index ${player.currentMediaItemIndex}")
                }
                remotePlaybackVerifyJob?.cancel()
                if (currentSong?.isRemoteStream == true) {
                    if (isTypeTubeSource) {
                        providerPlaybackDiagnosticsSink.recordPlaybackOutcome(ProviderType.TYPE_TUBE, false, msg)
                    } else {
                        extractionAdapter.recordPlaybackOutcome(false, msg)
                    }
                }
                _playbackError.value = msg
                _onlineStatus.value = _onlineStatus.value.copy(isResolving = false, errorMessage = msg)

                // Safe error recovery: advance to next playable item if available, otherwise stop cleanly
                val currentIdx = player.currentMediaItemIndex
                val count = player.mediaItemCount
                if (count > 1 && currentIdx in 0 until (count - 1)) {
                    player.seekTo(currentIdx + 1, 0L)
                    player.prepare()
                } else {
                    player.stop()
                }
            }
        })
    }

    private fun buildMediaSession() {
        val intent = packageManager.getLaunchIntentForPackage(packageName)?.let { launchIntent ->
            PendingIntent.getActivity(
                this,
                0,
                launchIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
        mediaSession = MediaSession.Builder(this, player)
            .also { builder -> intent?.let { builder.setSessionActivity(it) } }
            .setCallback(Callback())
            .build()
    }

    private fun restorePlaybackState() {
        serviceScope.launch {
            try {
                val state = playbackStateStore.load()
                if (state.queueSongIds.isEmpty()) return@launch

                val allNeededIds = (state.queueSongIds + state.originalQueueSongIds).distinct()
                val songsById = withContext(Dispatchers.IO) {
                    songDao.getSongsByIds(allNeededIds)
                        .map { it.toDomain() }
                        .filter { it.isAvailable }
                        .associateBy { it.id }
                }

                val activeSongs = state.queueSongIds.mapNotNull { songsById[it] }
                if (activeSongs.isEmpty()) return@launch
                val origSongs = state.originalQueueSongIds.mapNotNull { songsById[it] }.ifEmpty { activeSongs }

                val resolvedIndex = if (state.currentSongId != -1L) {
                    activeSongs.indexOfFirst { it.id == state.currentSongId }
                        .takeIf { it >= 0 }
                        ?: state.currentIndex.coerceIn(0, activeSongs.lastIndex)
                } else {
                    state.currentIndex.coerceIn(0, activeSongs.lastIndex)
                }

                queueManager.restoreState(
                    songs = activeSongs,
                    currentIndex = resolvedIndex,
                    shuffleMode = state.shuffleMode,
                    repeatMode = state.repeatMode,
                    originalSongs = origSongs,
                )

                player.setMediaItems(
                    activeSongs.map { it.toMediaItem() },
                    resolvedIndex,
                    state.currentPosition.coerceAtLeast(0L),
                )
                player.repeatMode = toPlayerRepeatMode(state.repeatMode)
                player.setPlaybackSpeed(state.playbackSpeed)
                player.prepare()
                Timber.d("Restored ${activeSongs.size} songs at index $resolvedIndex pos=${state.currentPosition}")
            } catch (e: Exception) {
                Timber.e(e, "Playback restore failed")
            }
        }
    }

    private fun scheduleRemotePlaybackVerification() {
        val activeSong = queueManager.state.value.currentSong ?: return
        if (!activeSong.isRemoteStream) return
        val key = activeSong.remoteCacheKey ?: "${activeSong.title}:${activeSong.artist}"
        if (key in verifiedRemotePlaybackKeys) return

        remotePlaybackVerifyJob?.cancel()
        val expectedGen = resolveGeneration.get()
        val expectedIndex = player.currentMediaItemIndex
        remotePlaybackVerifyJob = serviceScope.launch {
            val startPos = player.currentPosition.coerceAtLeast(0L)
            repeat(20) {
                delay(200L)
                if (resolveGeneration.get() != expectedGen) return@launch
                if (player.currentMediaItemIndex != expectedIndex) return@launch
                val cur = queueManager.state.value.currentSong ?: return@launch
                if (!cur.isRemoteStream || (cur.remoteCacheKey ?: "${cur.title}:${cur.artist}") != key) return@launch
                if (!player.isPlaying || player.playbackState != Player.STATE_READY) return@repeat
                val nowPos = player.currentPosition
                if (nowPos >= startPos + 150L) {
                    if (verifiedRemotePlaybackKeys.add(key)) {
                        val detail = "Media3 decoded & advanced playback for \"${cur.title}\" (${cur.sourcePlatform ?: cur.sourceProvider}, pos=${nowPos}ms)"
                        if (isTypeTubeProvider(cur.sourceProvider)) {
                            providerPlaybackDiagnosticsSink.recordPlaybackOutcome(ProviderType.TYPE_TUBE, true, detail)
                        } else {
                            extractionAdapter.recordPlaybackOutcome(verified = true, detail = detail)
                        }
                    }
                    return@launch
                }
            }
        }
    }

    private fun recordPlayIfStarted(mediaItem: MediaItem?) {
        val songId = mediaItem?.mediaId?.toLongOrNull() ?: return
        if (songId <= 0L || !player.isPlaying || songId == lastRecordedPlaySongId) return
        lastRecordedPlaySongId = songId
        persistScope.launch {
            runCatching { songDao.incrementPlayCount(songId, System.currentTimeMillis()) }
                .onFailure { Timber.w(it, "Failed to increment play count for $songId") }
        }
    }

    private fun applyShuffleToQueueAndPlayer(targetMode: ShuffleMode) {
        val prevQueue = queueManager.state.value.activeQueue
        queueManager.setShuffleMode(targetMode)
        val newState = queueManager.state.value
        val newQueue = newState.activeQueue
        if (newQueue.isEmpty() || newQueue == prevQueue) return

        val playingIdx = player.currentMediaItemIndex
        val currentId = player.currentMediaItem?.mediaId
        val newCurrentIdx = newState.currentIndex

        if (playingIdx >= 0 && currentId != null && newCurrentIdx in newQueue.indices && newQueue[newCurrentIdx].id.toString() == currentId) {
            // Replace items around the currently playing item without interrupting audio
            val beforeItems = newQueue.subList(0, newCurrentIdx).map { it.toMediaItem() }
            val afterItems = newQueue.subList(newCurrentIdx + 1, newQueue.size).map { it.toMediaItem() }
            if (playingIdx < player.mediaItemCount) {
                player.replaceMediaItems(playingIdx + 1, player.mediaItemCount, afterItems)
                player.replaceMediaItems(0, playingIdx, beforeItems)
            }
        } else {
            val pos = player.currentPosition.coerceAtLeast(0L)
            val wasPlaying = player.isPlaying
            player.setMediaItems(newQueue.map { it.toMediaItem() }, newCurrentIdx.coerceAtLeast(0), pos)
            player.prepare()
            if (wasPlaying) player.play()
        }
        persistDebounced()
    }

    private fun persistDebounced() {
        persistJob?.cancel()
        persistJob = serviceScope.launch {
            delay(PERSIST_DEBOUNCE_MS)
            persistState(force = false)
        }
    }

    private suspend fun persistState(force: Boolean) {
        val snapshot = captureStateSnapshot() ?: return
        withContext(Dispatchers.IO) {
            try {
                playbackStateStore.save(snapshot, force = force)
            } catch (e: Exception) {
                Timber.e(e, "Persist failed")
            }
        }
    }

    private fun captureStateSnapshot(): PersistedPlaybackState? {
        if (!::player.isInitialized) return null
        val q = queueManager.state.value
        val localActive = q.activeQueue.filter { !it.isRemoteStream && it.id > 0L }
        val localOrig = q.originalQueue.filter { !it.isRemoteStream && it.id > 0L }
        val currentLocal = q.currentSong?.takeIf { !it.isRemoteStream && it.id > 0L }
        return PersistedPlaybackState(
            currentSongId = currentLocal?.id ?: -1L,
            currentPosition = if (currentLocal != null) player.currentPosition.coerceAtLeast(0L) else 0L,
            currentIndex = if (currentLocal != null) localActive.indexOfFirst { it.id == currentLocal.id }.coerceAtLeast(0) else 0,
            shuffleMode = q.shuffleMode,
            repeatMode = q.repeatMode,
            queueSongIds = localActive.map { it.id },
            originalQueueSongIds = localOrig.map { it.id },
            playbackSpeed = player.playbackParameters.speed,
        )
    }

    private fun Song.toMediaItem(): MediaItem = MediaItem.Builder()
        .setMediaId(id.toString())
        .apply {
            if (contentUri.isNotBlank()) setUri(contentUri) else setUri(Uri.EMPTY)
            if (!remoteCacheKey.isNullOrBlank()) setCustomCacheKey(remoteCacheKey)
            if (!remoteMimeType.isNullOrBlank()) setMimeType(remoteMimeType)
        }
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setArtist(displayArtist)
                .setAlbumTitle(album)
                .setArtworkUri(artworkUri?.let { Uri.parse(it) })
                .build()
        )
        .build()

    private fun toPlayerRepeatMode(mode: RepeatMode): Int = when (mode) {
        RepeatMode.ALL -> Player.REPEAT_MODE_ALL
        RepeatMode.ONE -> Player.REPEAT_MODE_ONE
        RepeatMode.OFF -> Player.REPEAT_MODE_OFF
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val snapshot = captureStateSnapshot()
        if (snapshot != null) {
            persistScope.launch(NonCancellable) {
                runCatching { playbackStateStore.save(snapshot, force = true) }
            }
        }
        if (!player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        persistJob?.cancel()
        remoteResolveJob?.cancel()
        remotePlaybackVerifyJob?.cancel()
        val snapshot = captureStateSnapshot()
        if (snapshot != null) {
            persistScope.launch(NonCancellable) {
                runCatching { playbackStateStore.save(snapshot, force = true) }
            }
        }
        mediaSession.release()
        player.release()
        serviceScope.cancel()
        super.onDestroy()
    }

    inner class Callback : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            val cmds = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                .add(SessionCommand(CMD_SET_QUEUE, Bundle.EMPTY))
                .add(SessionCommand(CMD_PLAY_SONG_AT_INDEX, Bundle.EMPTY))
                .add(SessionCommand(CMD_ADD_TO_QUEUE, Bundle.EMPTY))
                .add(SessionCommand(CMD_ADD_NEXT, Bundle.EMPTY))
                .add(SessionCommand(CMD_REMOVE_FROM_QUEUE, Bundle.EMPTY))
                .add(SessionCommand(CMD_MOVE_QUEUE_ITEM, Bundle.EMPTY))
                .add(SessionCommand(CMD_TOGGLE_SHUFFLE, Bundle.EMPTY))
                .add(SessionCommand(CMD_SET_REPEAT_MODE, Bundle.EMPTY))
                .add(SessionCommand(CMD_SAVE_STATE, Bundle.EMPTY))
                .add(SessionCommand(CMD_GET_AUDIO_SESSION, Bundle.EMPTY))
                .add(SessionCommand(CMD_PLAY_REMOTE_MEDIA, Bundle.EMPTY))
                .add(SessionCommand(CMD_ADD_REMOTE_NEXT, Bundle.EMPTY))
                .add(SessionCommand(CMD_ADD_REMOTE_TO_QUEUE, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.accept(
                cmds,
                MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS,
            )
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                CMD_SET_QUEUE -> {
                    remoteResolveJob?.cancel()
                    resolveGeneration.incrementAndGet()
                    _onlineStatus.value = OnlinePlaybackStatus()
                    val ids = args.getLongArray(ARG_SONG_IDS) ?: return ok()
                    val idx = args.getInt(ARG_INDEX, 0)
                    serviceScope.launch {
                        val songsById = withContext(Dispatchers.IO) {
                            songDao.getSongsByIds(ids.toList())
                                .map { it.toDomain() }
                                .filter { it.isAvailable }
                                .associateBy { it.id }
                        }
                        val orderedSongs = ids.toList().mapNotNull { songsById[it] }
                        if (orderedSongs.isEmpty()) return@launch
                        queueManager.setQueue(orderedSongs, idx)
                        val active = queueManager.state.value
                        player.setMediaItems(
                            active.activeQueue.map { it.toMediaItem() },
                            active.currentIndex.coerceAtLeast(0),
                            0L,
                        )
                        player.prepare()
                        player.play()
                        persistDebounced()
                    }
                }

                CMD_PLAY_SONG_AT_INDEX -> {
                    val i = args.getInt(ARG_INDEX, 0)
                    if (i in 0 until player.mediaItemCount) {
                        val target = queueManager.state.value.activeQueue.getOrNull(i)
                        if (target != null && target.isRemoteStream && target.contentUri.isBlank() && !target.streamExtractorUrl.isNullOrBlank()) {
                            resolveAndPlayRemoteSong(target, replaceIndex = i, autoPlay = true)
                        } else {
                            player.seekTo(i, 0L)
                            player.play()
                            queueManager.setCurrentIndex(i)
                            persistDebounced()
                        }
                    }
                }

                CMD_PLAY_REMOTE_MEDIA -> {
                    val remoteSong = bundleToRemoteSong(args) ?: return ok()
                    registerProviderStreamPolicy(remoteSong)
                    retriedExpiredKeys.remove(remoteSong.remoteCacheKey)
                    queueManager.setQueue(listOf(remoteSong), 0)
                    if (remoteSong.contentUri.startsWith("https://", true) && remoteSong.streamExtractorUrl.isNullOrBlank()) {
                        player.setMediaItems(listOf(remoteSong.toMediaItem()), 0, 0L)
                        player.prepare()
                        player.play()
                        _onlineStatus.value = OnlinePlaybackStatus(
                            isResolving = false,
                            activeTitle = remoteSong.title,
                            sourcePlatform = remoteSong.sourcePlatform,
                        )
                    } else {
                        player.setMediaItems(listOf(remoteSong.toMediaItem()), 0, 0L)
                        player.pause()
                        resolveAndPlayRemoteSong(remoteSong, replaceIndex = 0, autoPlay = true)
                    }
                }

                CMD_ADD_REMOTE_NEXT -> {
                    val remoteSong = bundleToRemoteSong(args) ?: return ok()
                    registerProviderStreamPolicy(remoteSong)
                    val insertAt = (player.currentMediaItemIndex + 1).coerceIn(0, player.mediaItemCount)
                    queueManager.addNext(remoteSong)
                    player.addMediaItem(insertAt, remoteSong.toMediaItem())
                }

                CMD_ADD_REMOTE_TO_QUEUE -> {
                    val remoteSong = bundleToRemoteSong(args) ?: return ok()
                    registerProviderStreamPolicy(remoteSong)
                    queueManager.addToQueue(remoteSong)
                    player.addMediaItem(remoteSong.toMediaItem())
                }

                CMD_ADD_TO_QUEUE -> {
                    val ids = args.getLongArray(ARG_SONG_IDS) ?: return ok()
                    serviceScope.launch {
                        val songsById = withContext(Dispatchers.IO) {
                            songDao.getSongsByIds(ids.toList()).map { it.toDomain() }.associateBy { it.id }
                        }
                        ids.toList().mapNotNull { songsById[it] }.forEach { song ->
                            queueManager.addToQueue(song)
                            player.addMediaItem(song.toMediaItem())
                        }
                        if (player.playbackState == Player.STATE_IDLE && player.mediaItemCount > 0) {
                            player.prepare()
                        }
                        persistDebounced()
                    }
                }

                CMD_ADD_NEXT -> {
                    val ids = args.getLongArray(ARG_SONG_IDS) ?: return ok()
                    serviceScope.launch {
                        val songsById = withContext(Dispatchers.IO) {
                            songDao.getSongsByIds(ids.toList()).map { it.toDomain() }.associateBy { it.id }
                        }
                        val song = ids.firstOrNull()?.let { songsById[it] } ?: return@launch
                        val insertAt = (player.currentMediaItemIndex + 1).coerceIn(0, player.mediaItemCount)
                        queueManager.addNext(song)
                        player.addMediaItem(insertAt, song.toMediaItem())
                        persistDebounced()
                    }
                }

                CMD_REMOVE_FROM_QUEUE -> {
                    val i = args.getInt(ARG_INDEX, -1)
                    if (i in 0 until player.mediaItemCount) {
                        queueManager.removeAt(i)
                        player.removeMediaItem(i)
                        persistDebounced()
                    }
                }

                CMD_MOVE_QUEUE_ITEM -> {
                    val from = args.getInt(ARG_FROM_INDEX, -1)
                    val to = args.getInt(ARG_TO_INDEX, -1)
                    if (from in 0 until player.mediaItemCount && to in 0 until player.mediaItemCount && from != to) {
                        queueManager.moveItem(from, to)
                        player.moveMediaItem(from, to)
                        persistDebounced()
                    }
                }

                CMD_TOGGLE_SHUFFLE -> {
                    val target = if (queueManager.state.value.shuffleMode == ShuffleMode.OFF) {
                        ShuffleMode.ON
                    } else {
                        ShuffleMode.OFF
                    }
                    applyShuffleToQueueAndPlayer(target)
                }

                CMD_SET_REPEAT_MODE -> {
                    val modeOrdinal = args.getInt(ARG_REPEAT_MODE, RepeatMode.OFF.ordinal)
                    val mode = RepeatMode.entries.getOrElse(modeOrdinal) { RepeatMode.OFF }
                    queueManager.setRepeatMode(mode)
                    player.repeatMode = toPlayerRepeatMode(mode)
                    persistDebounced()
                }

                CMD_SAVE_STATE -> {
                    serviceScope.launch { persistState(force = true) }
                }

                CMD_GET_AUDIO_SESSION -> {
                    val result = Bundle().apply {
                        putInt(ARG_AUDIO_SESSION_ID, player.audioSessionId)
                    }
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS, result))
                }
            }
            return ok()
        }

        private fun ok(): ListenableFuture<SessionResult> =
            Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    private fun isTypeTubeProvider(providerName: String?): Boolean =
        ProviderType.fromStoredName(providerName) == ProviderType.TYPE_TUBE

    private fun registerProviderStreamPolicy(song: Song) {
        if (isTypeTubeProvider(song.sourceProvider) && song.contentUri.isNotBlank()) {
            playbackCacheManager.registerStreamHeaders(
                streamUrl = song.contentUri,
                headers = emptyMap(),
                blockRedirects = true,
            )
        }
    }

    private fun bundleToRemoteSong(args: Bundle): Song? {
        val canonicalId = args.getString(ARG_REMOTE_CANONICAL_ID)?.takeIf { it.isNotBlank() } ?: return null
        val title = args.getString(ARG_REMOTE_TITLE)?.takeIf { it.isNotBlank() } ?: "Unknown Title"
        val artist = args.getString(ARG_REMOTE_ARTIST)?.takeIf { it.isNotBlank() } ?: "Unknown Artist"
        val album = args.getString(ARG_REMOTE_ALBUM)?.takeIf { it.isNotBlank() } ?: ""
        val artwork = args.getString(ARG_REMOTE_ARTWORK)?.takeIf { it.isNotBlank() }
        val duration = args.getLong(ARG_REMOTE_DURATION_MS, 0L).coerceAtLeast(0L)
        val providerInput = args.getString(ARG_REMOTE_PROVIDER)?.takeIf { it.isNotBlank() } ?: "EXTRACTOR"
        val isTypeTubeSource = isTypeTubeProvider(providerInput)
        val provider = if (isTypeTubeSource) ProviderType.TYPE_TUBE.name else providerInput
        val requestedDirectStreamUrl = args.getString(ARG_REMOTE_STREAM_URL)
            ?.takeIf { it.startsWith("https://", true) }
            .orEmpty()
        val extractorTargetUrl = if (isTypeTubeSource) {
            null // TypeTube playback uses only the validated direct audio URL; there is no extractor fallback.
        } else {
            args.getString(ARG_REMOTE_EXTRACTOR_URL)?.takeIf { it.startsWith("https://", true) }
        }
        val formatId = args.getString(ARG_REMOTE_FORMAT_ID)?.takeIf { it.isNotBlank() }
        val mime = args.getString(ARG_REMOTE_MIME)?.takeIf { it.isNotBlank() }
        val platform = args.getString(ARG_REMOTE_PLATFORM)?.takeIf { it.isNotBlank() }
        val directStreamUrl = if (isTypeTubeSource) {
            TypeTubeSourceUrlPolicy.validateHttpsPublic(requestedDirectStreamUrl).orEmpty()
        } else {
            requestedDirectStreamUrl
        }
        val sourceTrackId = args.getString(ARG_REMOTE_TRACK_ID)?.takeIf { it.isNotBlank() }
        val isrc = args.getString(ARG_REMOTE_ISRC)?.takeIf { it.isNotBlank() }
        if (isTypeTubeSource && directStreamUrl.isBlank()) return null
        if (directStreamUrl.isBlank() && extractorTargetUrl.isNullOrBlank()) return null

        val stableNegativeId = -(abs(canonicalId.hashCode().toLong()).coerceAtLeast(10_000L))
        val cacheKey = "fsx_${canonicalId}_${formatId ?: "auto"}"
        return Song(
            id = stableNegativeId,
            title = title,
            sortTitle = title.lowercase(),
            album = album,
            albumId = -abs(album.hashCode().toLong()).coerceAtLeast(1L),
            albumArtist = artist,
            artist = artist,
            artists = listOf(artist),
            composer = null,
            genre = null,
            genres = emptyList(),
            year = null,
            releaseDate = null,
            trackNumber = null,
            discNumber = null,
            duration = duration,
            bitrate = null,
            sampleRate = null,
            channelCount = null,
            codec = mime,
            fileSize = 0L,
            filePath = "",
            folderPath = "",
            fileName = "",
            contentUri = directStreamUrl,
            artworkUri = artwork,
            hasEmbeddedArt = false,
            hasExternalArt = false,
            lyricsStatus = LyricsStatus.UNKNOWN,
            hasEmbeddedLyrics = false,
            replayGain = null,
            bpm = null,
            comment = null,
            grouping = null,
            dateAdded = System.currentTimeMillis(),
            dateModified = System.currentTimeMillis(),
            playCount = 0,
            lastPlayed = null,
            isFavorite = false,
            favoriteDate = null,
            isHidden = false,
            isAvailable = true,
            sourceProvider = provider,
            sourceTrackId = sourceTrackId,
            isrc = isrc,
            isRemoteStream = true,
            streamExtractorUrl = extractorTargetUrl,
            preferredFormatId = formatId,
            remoteMimeType = mime,
            remoteCacheKey = cacheKey,
            sourcePlatform = platform,
        )
    }

    private fun resolveAndPlayRemoteSong(
        song: Song,
        replaceIndex: Int,
        resumePositionMs: Long = 0L,
        autoPlay: Boolean = true,
    ) {
        val targetUrl = song.streamExtractorUrl ?: return
        remoteResolveJob?.cancel()
        val myGen = resolveGeneration.incrementAndGet()
        _playbackError.value = null
        _onlineStatus.value = OnlinePlaybackStatus(
            isResolving = true,
            activeTitle = song.title,
            sourcePlatform = song.sourcePlatform,
            errorMessage = null,
        )

        remoteResolveJob = serviceScope.launch {
            try {
                val wifiOnly = runCatching { preferences.wifiOnlyStreaming.first() }.getOrDefault(false)
                if (wifiOnly && !isUnmeteredNetworkAvailable()) {
                    if (myGen != resolveGeneration.get()) return@launch
                    val errMsg = "Wi-Fi-only online playback is enabled in Settings."
                    _playbackError.value = errMsg
                    _onlineStatus.value = OnlinePlaybackStatus(
                        isResolving = false,
                        activeTitle = song.title,
                        sourcePlatform = song.sourcePlatform,
                        errorMessage = errMsg,
                    )
                    return@launch
                }

                val qualityPref = runCatching { preferences.onlinePlaybackQuality.first() }
                    .getOrDefault(OnlinePlaybackQuality.AUTO)
                val preferLow = qualityPref == OnlinePlaybackQuality.DATA_SAVER

                val resolvedRes = withContext(Dispatchers.IO) {
                    extractionAdapter.resolvePlayableStream(
                        targetUrl = targetUrl,
                        canonicalId = song.remoteCacheKey ?: song.id.toString(),
                        preferredFormatId = song.preferredFormatId,
                        preferLowBitrate = preferLow,
                    )
                }

                if (myGen != resolveGeneration.get()) return@launch

                when (resolvedRes) {
                    is FsxResult.Success -> {
                        val stream = resolvedRes.data
                        playbackCacheManager.registerStreamHeaders(stream.streamUrl, stream.httpHeaders)
                        val updatedSong = song.copy(
                            contentUri = stream.streamUrl,
                            remoteMimeType = stream.mimeType ?: song.remoteMimeType,
                            duration = stream.durationMs ?: song.duration,
                            artworkUri = song.artworkUri ?: stream.artworkUrl,
                            bitrate = stream.bitrateKbps ?: song.bitrate,
                            sourcePlatform = stream.sourcePlatform ?: song.sourcePlatform,
                        )
                        val curQueue = queueManager.state.value.activeQueue.toMutableList()
                        val idx = replaceIndex.coerceIn(0, (curQueue.size - 1).coerceAtLeast(0))
                        if (idx in curQueue.indices) {
                            curQueue[idx] = updatedSong
                            queueManager.restoreState(
                                songs = curQueue,
                                currentIndex = idx,
                                shuffleMode = queueManager.state.value.shuffleMode,
                                repeatMode = queueManager.state.value.repeatMode,
                                originalSongs = curQueue,
                            )
                        }
                        if (idx < player.mediaItemCount) {
                            player.replaceMediaItem(idx, updatedSong.toMediaItem())
                            player.seekTo(idx, resumePositionMs)
                        } else {
                            player.setMediaItems(listOf(updatedSong.toMediaItem()), 0, resumePositionMs)
                        }
                        player.prepare()
                        if (autoPlay) player.play()
                        _onlineStatus.value = OnlinePlaybackStatus(
                            isResolving = false,
                            activeTitle = updatedSong.title,
                            sourcePlatform = updatedSong.sourcePlatform,
                            errorMessage = null,
                        )
                    }
                    is FsxResult.Error -> {
                        val msg = resolvedRes.userMessage()
                        extractionAdapter.recordPlaybackOutcome(false, msg)
                        _playbackError.value = msg
                        _onlineStatus.value = OnlinePlaybackStatus(
                            isResolving = false,
                            activeTitle = song.title,
                            sourcePlatform = song.sourcePlatform,
                            errorMessage = msg,
                        )
                    }
                    is FsxResult.Loading -> Unit
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (myGen != resolveGeneration.get()) return@launch
                val msg = "Online stream resolution failed: ${e.message ?: "network error"}"
                extractionAdapter.recordPlaybackOutcome(false, msg)
                _playbackError.value = msg
                _onlineStatus.value = OnlinePlaybackStatus(
                    isResolving = false,
                    activeTitle = song.title,
                    sourcePlatform = song.sourcePlatform,
                    errorMessage = msg,
                )
            }
        }
    }

    private fun isUnmeteredNetworkAvailable(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        return try {
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        } catch (_: SecurityException) {
            true
        }
    }
}

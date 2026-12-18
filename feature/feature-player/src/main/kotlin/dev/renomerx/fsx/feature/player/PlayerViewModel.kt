package dev.renomerx.fsx.feature.player

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.media.queue.QueueManager
import dev.renomerx.fsx.core.media.service.FsxPlaybackService
import dev.renomerx.fsx.core.model.RemoteTrackPlaybackRequest
import dev.renomerx.fsx.core.model.RepeatMode
import dev.renomerx.fsx.core.model.ShuffleMode
import dev.renomerx.fsx.core.model.Song
import dev.renomerx.fsx.core.scanner.download.DownloadRepository
import dev.renomerx.fsx.core.scanner.download.DownloadRequest
import dev.renomerx.fsx.core.scanner.repository.SongRepository
import dev.renomerx.fsx.feature.player.visualizer.LiquidVisualizerState
import dev.renomerx.fsx.feature.player.visualizer.VisualizerEngine
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.Locale
import javax.inject.Inject

private fun audioFileExtensionFromMime(rawMimeType: String?): String? {
    val mime = rawMimeType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) ?: return null
    return when (mime) {
        "audio/mpeg", "audio/mp3" -> "mp3"
        "audio/flac", "audio/x-flac" -> "flac"
        "audio/mp4", "audio/m4a", "audio/x-m4a" -> "m4a"
        "audio/ogg" -> "ogg"
        "audio/opus" -> "opus"
        "audio/wav", "audio/x-wav", "audio/wave" -> "wav"
        "audio/aac", "audio/aacp" -> "aac"
        "audio/webm" -> "webm"
        else -> null
    }
}

data class PlayerUiState(
    val currentSong: Song? = null,
    val isPlaying: Boolean = false,
    val position: Long = 0L,
    val duration: Long = 0L,
    val bufferedPosition: Long = 0L,
    val shuffleMode: ShuffleMode = ShuffleMode.OFF,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val queue: List<Song> = emptyList(),
    val currentIndex: Int = -1,
    val playbackSpeed: Float = 1.0f,
    val isConnected: Boolean = false,
    val playbackError: String? = null,
    val isResolvingOnline: Boolean = false,
    val isBuffering: Boolean = false,
    val onlineSourcePlatform: String? = null,
    val onlineActionNotice: String? = null,
) {
    val progress: Float get() = if (duration > 0L) position.toFloat() / duration.toFloat() else 0f
}

@HiltViewModel
class PlayerViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val queueManager: QueueManager,
    private val songRepository: SongRepository,
    private val artworkColorExtractor: ArtworkColorExtractor,
    private val downloadRepository: DownloadRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(PlayerUiState())
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    private val _artworkColors = MutableStateFlow(ArtworkColors())
    val artworkColors: StateFlow<ArtworkColors> = _artworkColors.asStateFlow()

    val visualizerState = LiquidVisualizerState()
    private val visualizerEngine = VisualizerEngine(visualizerState)
    private var visualizerAttached = false
    private var visualizerVisible = false
    private var lowPowerVisualizer = false

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private var pollingJob: Job? = null
    private var artworkExtractJob: Job? = null
    private var lastArtworkUri: String? = null

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _uiState.update { it.copy(isPlaying = isPlaying) }
            visualizerState.isPlaying = isPlaying
            visualizerEngine.setPlaying(isPlaying)
            updatePollingState(isPlaying)
            updateVisualizerLifecycle()
            if (isPlaying && !visualizerAttached) {
                controller?.let(::requestAudioSessionAndAttachVisualizer)
            }
        }

        override fun onPlaybackStateChanged(state: Int) {
            val ctrl = controller ?: return
            _uiState.update {
                it.copy(
                    isPlaying = ctrl.isPlaying,
                    isBuffering = state == Player.STATE_BUFFERING,
                    duration = ctrl.duration.takeIf { d -> d > 0L } ?: it.duration,
                )
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            controller?.let(::syncCurrentMediaFromController)
        }

        override fun onRepeatModeChanged(mode: Int) {
            _uiState.update { it.copy(repeatMode = toRepeat(mode)) }
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            _uiState.update { it.copy(playbackSpeed = playbackParameters.speed) }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            _uiState.update {
                it.copy(position = newPosition.positionMs.coerceAtLeast(0L))
            }
        }
    }

    init {
        visualizerState.tintColor = 0xFF50A0FF.toInt()
        observeQueueManager()
        observeServiceErrors()
        connectToService()
    }

    private fun observeQueueManager() {
        viewModelScope.launch {
            queueManager.state.collect { q ->
                val activeSong = q.currentSong
                _uiState.update { st ->
                    st.copy(
                        queue = q.activeQueue,
                        currentIndex = q.currentIndex,
                        currentSong = activeSong ?: st.currentSong.takeIf { q.activeQueue.isNotEmpty() },
                        shuffleMode = q.shuffleMode,
                        repeatMode = q.repeatMode,
                        duration = activeSong?.duration?.takeIf { it > 0L } ?: st.duration,
                    )
                }
                if (activeSong != null) {
                    extractArtworkIfNeeded(activeSong.artworkUri)
                }
            }
        }
    }

    private fun observeServiceErrors() {
        viewModelScope.launch {
            FsxPlaybackService.playbackError.collect { err ->
                _uiState.update { it.copy(playbackError = err) }
            }
        }
        viewModelScope.launch {
            FsxPlaybackService.onlineStatus.collect { status ->
                _uiState.update {
                    it.copy(
                        isResolvingOnline = status.isResolving,
                        onlineSourcePlatform = status.sourcePlatform,
                        playbackError = status.errorMessage ?: it.playbackError,
                    )
                }
            }
        }
    }

    private fun connectToService() {
        try {
            val token = SessionToken(context, ComponentName(context, FsxPlaybackService::class.java))
            val future = MediaController.Builder(context, token).buildAsync()
            controllerFuture = future
            val mainExecutor = ContextCompat.getMainExecutor(context)
            future.addListener({
                try {
                    val ctrl = future.get()
                    controller = ctrl
                    ctrl.addListener(playerListener)
                    syncFromController(ctrl)
                    _uiState.update { it.copy(isConnected = true) }
                    updatePollingState(ctrl.isPlaying)
                    requestAudioSessionAndAttachVisualizer(ctrl)
                    Timber.d("MediaController connected")
                } catch (e: Exception) {
                    Timber.e(e, "MediaController connect failed")
                }
            }, mainExecutor)
        } catch (e: Exception) {
            Timber.e(e, "MediaController buildAsync failed")
        }
    }

    private fun requestAudioSessionAndAttachVisualizer(ctrl: MediaController) {
        if (visualizerAttached) return
        val mainExecutor = ContextCompat.getMainExecutor(context)
        val cmdFuture: ListenableFuture<SessionResult> = ctrl.sendCustomCommand(
            SessionCommand(FsxPlaybackService.CMD_GET_AUDIO_SESSION, Bundle.EMPTY),
            Bundle.EMPTY,
        )
        cmdFuture.addListener({
            try {
                val result = cmdFuture.get()
                val sessionId = result.extras.getInt(FsxPlaybackService.ARG_AUDIO_SESSION_ID, 0)
                if (sessionId != 0 && !visualizerAttached) {
                    Timber.d("Attaching visualizer to audioSessionId=$sessionId")
                    visualizerEngine.attach(sessionId)
                    visualizerAttached = true
                    updateVisualizerLifecycle()
                }
            } catch (e: Exception) {
                Timber.w(e, "Failed to obtain audio session ID")
            }
        }, mainExecutor)
    }

    private fun syncCurrentMediaFromController(ctrl: MediaController) {
        val mediaId = ctrl.currentMediaItem?.mediaId
        val idx = ctrl.currentMediaItemIndex
        val qState = queueManager.state.value
        val queueSong = qState.activeQueue.getOrNull(idx)
            ?: mediaId?.let { id -> qState.activeQueue.firstOrNull { it.id.toString() == id } }

        if (queueSong != null) {
            _uiState.update {
                it.copy(
                    currentSong = queueSong,
                    currentIndex = idx,
                    isPlaying = ctrl.isPlaying,
                    position = ctrl.currentPosition.coerceAtLeast(0L),
                    duration = ctrl.duration.takeIf { d -> d > 0L } ?: queueSong.duration,
                )
            }
            extractArtworkIfNeeded(queueSong.artworkUri)
            return
        }

        val longId = mediaId?.toLongOrNull() ?: return
        viewModelScope.launch {
            val resolved = songRepository.getSongById(longId) ?: return@launch
            _uiState.update {
                it.copy(
                    currentSong = resolved,
                    currentIndex = idx,
                    isPlaying = ctrl.isPlaying,
                    position = ctrl.currentPosition.coerceAtLeast(0L),
                    duration = ctrl.duration.takeIf { d -> d > 0L } ?: resolved.duration,
                )
            }
            extractArtworkIfNeeded(resolved.artworkUri)
        }
    }

    private fun syncFromController(ctrl: MediaController) {
        syncCurrentMediaFromController(ctrl)
        _uiState.update {
            it.copy(
                isPlaying = ctrl.isPlaying,
                position = ctrl.currentPosition.coerceAtLeast(0L),
                bufferedPosition = ctrl.bufferedPosition.coerceAtLeast(0L),
                duration = ctrl.duration.takeIf { d -> d > 0L } ?: it.duration,
                repeatMode = toRepeat(ctrl.repeatMode),
                playbackSpeed = ctrl.playbackParameters.speed,
            )
        }
    }

    private fun extractArtworkIfNeeded(artworkUri: String?) {
        val normalized = artworkUri ?: "default"
        if (normalized == lastArtworkUri) return
        lastArtworkUri = normalized
        artworkExtractJob?.cancel()
        artworkExtractJob = viewModelScope.launch {
            val colors = artworkColorExtractor.extractColors(artworkUri)
            _artworkColors.update { colors }
            val c = colors.vibrant
            visualizerState.tintColor = android.graphics.Color.argb(
                255,
                (c.red * 255).toInt().coerceIn(0, 255),
                (c.green * 255).toInt().coerceIn(0, 255),
                (c.blue * 255).toInt().coerceIn(0, 255),
            )
        }
    }

    private fun updatePollingState(isPlaying: Boolean) {
        if (!isPlaying) {
            pollingJob?.cancel()
            pollingJob = null
            controller?.let { ctrl ->
                _uiState.update {
                    it.copy(
                        position = ctrl.currentPosition.coerceAtLeast(0L),
                        bufferedPosition = ctrl.bufferedPosition.coerceAtLeast(0L),
                    )
                }
            }
            return
        }
        if (pollingJob?.isActive == true) return
        pollingJob = viewModelScope.launch {
            while (isActive) {
                val ctrl = controller
                if (ctrl != null && ctrl.isPlaying) {
                    _uiState.update { st ->
                        st.copy(
                            position = ctrl.currentPosition.coerceAtLeast(0L),
                            bufferedPosition = ctrl.bufferedPosition.coerceAtLeast(0L),
                            duration = ctrl.duration.let { if (it > 0L) it else st.duration },
                            isPlaying = true,
                        )
                    }
                } else {
                    break
                }
                delay(250L)
            }
        }
    }

    // ── Visualizer lifecycle control ──────────────────────────────────────

    fun setVisualizerActive(visible: Boolean, lowPower: Boolean = lowPowerVisualizer) {
        visualizerVisible = visible
        lowPowerVisualizer = lowPower
        updateVisualizerLifecycle()
    }

    private fun updateVisualizerLifecycle() {
        val shouldTick = visualizerVisible && !lowPowerVisualizer && _uiState.value.isPlaying
        if (shouldTick) {
            visualizerEngine.startIdle()
        } else {
            visualizerEngine.pauseLoop()
        }
    }

    // ── Playback Controls (delegated to FsxPlaybackService via MediaController) ──

    fun playQueue(songs: List<Song>, startIndex: Int = 0) {
        if (songs.isEmpty()) return
        val ctrl = controller ?: return
        FsxPlaybackService.clearPlaybackError()
        ctrl.sendCustomCommand(
            SessionCommand(FsxPlaybackService.CMD_SET_QUEUE, Bundle.EMPTY),
            Bundle().apply {
                putLongArray(FsxPlaybackService.ARG_SONG_IDS, songs.map { it.id }.toLongArray())
                putInt(FsxPlaybackService.ARG_INDEX, startIndex.coerceIn(0, songs.lastIndex))
            },
        )
    }

    fun playRemoteTrack(request: RemoteTrackPlaybackRequest) {
        val ctrl = controller ?: return
        FsxPlaybackService.clearPlaybackError()
        _uiState.update {
            it.copy(
                isResolvingOnline = !request.extractorTargetUrl.isNullOrBlank() && request.directStreamUrl.isNullOrBlank(),
                onlineSourcePlatform = request.sourcePlatform,
                onlineActionNotice = null,
            )
        }
        ctrl.sendCustomCommand(
            SessionCommand(FsxPlaybackService.CMD_PLAY_REMOTE_MEDIA, Bundle.EMPTY),
            request.toCommandBundle(),
        )
    }

    fun addRemoteNext(request: RemoteTrackPlaybackRequest) {
        val ctrl = controller ?: return
        ctrl.sendCustomCommand(
            SessionCommand(FsxPlaybackService.CMD_ADD_REMOTE_NEXT, Bundle.EMPTY),
            request.toCommandBundle(),
        )
        _uiState.update { it.copy(onlineActionNotice = "Playing '${request.title}' next") }
    }

    fun addRemoteToQueue(request: RemoteTrackPlaybackRequest) {
        val ctrl = controller ?: return
        ctrl.sendCustomCommand(
            SessionCommand(FsxPlaybackService.CMD_ADD_REMOTE_TO_QUEUE, Bundle.EMPTY),
            request.toCommandBundle(),
        )
        _uiState.update { it.copy(onlineActionNotice = "Added '${request.title}' to queue") }
    }

    fun saveCurrentRemoteTrackOffline() {
        val song = _uiState.value.currentSong ?: return
        if (!song.isRemoteStream) return
        val targetUrl = song.streamExtractorUrl ?: song.contentUri.takeIf { it.startsWith("https://", true) } ?: return
        val backend = if (!song.streamExtractorUrl.isNullOrBlank()) "YTDLP_EXTRACTOR" else "HTTP"
        viewModelScope.launch {
            when (
                val res = downloadRepository.queueDownload(
                    DownloadRequest(
                        title = song.title,
                        artist = song.displayArtist,
                        album = song.album.takeIf { it.isNotBlank() },
                        artworkUrl = song.artworkUri,
                        downloadUrl = targetUrl,
                        providerName = song.sourceProvider ?: "EXTRACTOR",
                        sourceTrackId = song.sourceTrackId,
                        fileFormatHint = audioFileExtensionFromMime(song.remoteMimeType),
                        durationMs = song.duration.takeIf { it > 0L },
                        isrc = song.isrc,
                        executionBackend = backend,
                        selectedFormatId = song.preferredFormatId,
                        sourcePlatform = song.sourcePlatform,
                    )
                )
            ) {
                is FsxResult.Success -> _uiState.update {
                    it.copy(onlineActionNotice = "Downloading '${song.title}' for offline playback")
                }
                is FsxResult.Error -> _uiState.update {
                    it.copy(playbackError = res.userMessage())
                }
                is FsxResult.Loading -> Unit
            }
        }
    }

    fun clearOnlineNotice() {
        _uiState.update { it.copy(onlineActionNotice = null) }
    }

    private fun RemoteTrackPlaybackRequest.toCommandBundle(): Bundle = Bundle().apply {
        putString(FsxPlaybackService.ARG_REMOTE_CANONICAL_ID, canonicalId)
        putString(FsxPlaybackService.ARG_REMOTE_TITLE, title)
        putString(FsxPlaybackService.ARG_REMOTE_ARTIST, artist)
        album?.let { putString(FsxPlaybackService.ARG_REMOTE_ALBUM, it) }
        artworkUrl?.let { putString(FsxPlaybackService.ARG_REMOTE_ARTWORK, it) }
        durationMs?.let { putLong(FsxPlaybackService.ARG_REMOTE_DURATION_MS, it) }
        directStreamUrl?.let { putString(FsxPlaybackService.ARG_REMOTE_STREAM_URL, it) }
        extractorTargetUrl?.let { putString(FsxPlaybackService.ARG_REMOTE_EXTRACTOR_URL, it) }
        preferredFormatId?.let { putString(FsxPlaybackService.ARG_REMOTE_FORMAT_ID, it) }
        mimeType?.let { putString(FsxPlaybackService.ARG_REMOTE_MIME, it) }
        sourcePlatform?.let { putString(FsxPlaybackService.ARG_REMOTE_PLATFORM, it) }
        putString(FsxPlaybackService.ARG_REMOTE_PROVIDER, providerName)
        sourceTrackId?.let { putString(FsxPlaybackService.ARG_REMOTE_TRACK_ID, it) }
        isrc?.let { putString(FsxPlaybackService.ARG_REMOTE_ISRC, it) }
    }

    fun togglePlayPause() {
        controller?.let { if (it.isPlaying) it.pause() else it.play() }
    }

    fun skipToNext() {
        controller?.seekToNextMediaItem()
    }

    fun skipToPrevious() {
        controller?.let {
            if (it.currentPosition > 3_000L) it.seekTo(0L) else it.seekToPreviousMediaItem()
        }
    }

    fun seekTo(pos: Long) {
        val clamped = pos.coerceAtLeast(0L)
        controller?.seekTo(clamped)
        _uiState.update { it.copy(position = clamped) }
    }

    fun seekToFraction(f: Float) {
        val d = _uiState.value.duration
        if (d > 0L) seekTo((d * f.coerceIn(0f, 1f)).toLong())
    }

    fun toggleShuffle() {
        controller?.sendCustomCommand(
            SessionCommand(FsxPlaybackService.CMD_TOGGLE_SHUFFLE, Bundle.EMPTY),
            Bundle.EMPTY,
        )
    }

    fun cycleRepeatMode() {
        val next = when (_uiState.value.repeatMode) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        controller?.sendCustomCommand(
            SessionCommand(FsxPlaybackService.CMD_SET_REPEAT_MODE, Bundle.EMPTY),
            Bundle().apply { putInt(FsxPlaybackService.ARG_REPEAT_MODE, next.ordinal) },
        )
    }

    fun playAtIndex(index: Int) {
        controller?.sendCustomCommand(
            SessionCommand(FsxPlaybackService.CMD_PLAY_SONG_AT_INDEX, Bundle.EMPTY),
            Bundle().apply { putInt(FsxPlaybackService.ARG_INDEX, index) },
        )
    }

    fun addToQueue(song: Song) {
        controller?.sendCustomCommand(
            SessionCommand(FsxPlaybackService.CMD_ADD_TO_QUEUE, Bundle.EMPTY),
            Bundle().apply { putLongArray(FsxPlaybackService.ARG_SONG_IDS, longArrayOf(song.id)) },
        )
    }

    fun addNext(song: Song) {
        controller?.sendCustomCommand(
            SessionCommand(FsxPlaybackService.CMD_ADD_NEXT, Bundle.EMPTY),
            Bundle().apply { putLongArray(FsxPlaybackService.ARG_SONG_IDS, longArrayOf(song.id)) },
        )
    }

    fun removeFromQueue(index: Int) {
        controller?.sendCustomCommand(
            SessionCommand(FsxPlaybackService.CMD_REMOVE_FROM_QUEUE, Bundle.EMPTY),
            Bundle().apply { putInt(FsxPlaybackService.ARG_INDEX, index) },
        )
    }

    fun moveQueueItem(fromIndex: Int, toIndex: Int) {
        controller?.sendCustomCommand(
            SessionCommand(FsxPlaybackService.CMD_MOVE_QUEUE_ITEM, Bundle.EMPTY),
            Bundle().apply {
                putInt(FsxPlaybackService.ARG_FROM_INDEX, fromIndex)
                putInt(FsxPlaybackService.ARG_TO_INDEX, toIndex)
            },
        )
    }

    fun toggleFavorite(song: Song?) {
        if (song == null || song.isRemoteStream || song.id <= 0L) {
            _uiState.update { it.copy(onlineActionNotice = "Save stream offline first to favorite this track.") }
            return
        }
        viewModelScope.launch {
            val newFav = !song.isFavorite
            songRepository.setFavorite(song.id, newFav)
            _uiState.update { st ->
                val updatedCurrent = if (st.currentSong?.id == song.id) {
                    st.currentSong.copy(isFavorite = newFav)
                } else st.currentSong
                val updatedQueue = st.queue.map { if (it.id == song.id) it.copy(isFavorite = newFav) else it }
                st.copy(currentSong = updatedCurrent, queue = updatedQueue)
            }
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.25f, 3.0f)
        controller?.setPlaybackSpeed(clamped)
        _uiState.update { it.copy(playbackSpeed = clamped) }
    }

    fun dismissError() {
        FsxPlaybackService.clearPlaybackError()
    }

    private fun toRepeat(mode: Int): RepeatMode = when (mode) {
        Player.REPEAT_MODE_ONE -> RepeatMode.ONE
        Player.REPEAT_MODE_ALL -> RepeatMode.ALL
        else -> RepeatMode.OFF
    }

    override fun onCleared() {
        pollingJob?.cancel()
        artworkExtractJob?.cancel()
        visualizerEngine.release()
        controller?.removeListener(playerListener)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controller = null
        super.onCleared()
    }
}

/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.feature.importfeature

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.datastore.FsxPreferences
import dev.renomerx.fsx.core.model.Playlist
import dev.renomerx.fsx.core.model.Song
import dev.renomerx.fsx.core.provider.AudioFormatOption
import dev.renomerx.fsx.core.provider.CompositeTrackResolver
import dev.renomerx.fsx.core.provider.ExternalTrackIdentifier
import dev.renomerx.fsx.core.provider.ProviderStatusEntry
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.provider.RemoteTrack
import dev.renomerx.fsx.core.provider.SpotifyLinkParser
import dev.renomerx.fsx.core.provider.TrackMatchResult
import dev.renomerx.fsx.core.scanner.download.DownloadRepository
import dev.renomerx.fsx.core.scanner.download.DownloadRequest
import dev.renomerx.fsx.core.scanner.repository.PlaylistRepository
import dev.renomerx.fsx.core.scanner.repository.SongRepository
import dev.renomerx.fsx.core.scanner.storage.FsxStorageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

data class TrackDetailsState(
    val track: RemoteTrack,
    val selectedFormat: AudioFormatOption? = track.availableFormats.firstOrNull(),
    val localExistingSong: Song? = null,
    val existingQueueJob: DownloadJob? = null,
    val alternativeCandidates: List<TrackMatchResult> = emptyList(),
    val isLoadingAlternatives: Boolean = false,
    val availabilityExplanation: String? = null,
)

data class DiscoveryUiState(
    val query           : String                        = "",
    val remoteResults   : List<RemoteTrack>             = emptyList(),
    val uncertainResults: List<TrackMatchResult>        = emptyList(),
    val isSearching     : Boolean                       = false,
    val activeProvider  : ProviderType?                 = null,
    val error           : String?                       = null,
    val statusNotice    : String?                       = null,
    val providerStatuses: List<ProviderStatusEntry>   = emptyList(),
    val storageInfo     : FsxStorageManager.StorageInfo? = null,
    val trackDetails    : TrackDetailsState?            = null,
    val hasSearched     : Boolean                       = false,
)

@HiltViewModel
class DiscoveryViewModel @Inject constructor(
    private val storageManager    : FsxStorageManager,
    private val downloadRepository: DownloadRepository,
    private val compositeResolver : CompositeTrackResolver,
    private val songRepository    : SongRepository,
    private val playlistRepository: PlaylistRepository,
    private val preferences       : FsxPreferences,
) : ViewModel() {

    private val _uiState = MutableStateFlow(DiscoveryUiState())
    val uiState: StateFlow<DiscoveryUiState> = _uiState.asStateFlow()

    val jobs: StateFlow<List<DownloadJob>> = downloadRepository
        .observeAllJobs()
        .map { entities -> entities.map { it.toUiDomainJob() } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val playlists: StateFlow<List<Playlist>> = playlistRepository
        .observePlaylists()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private var debounceJob: Job? = null
    private var activeSearchJob: Job? = null
    private var searchGeneration = 0L

    init {
        initializeStorageAndProviders()
    }

    fun initializeStorageAndProviders() {
        viewModelScope.launch(Dispatchers.IO) {
            storageManager.cleanupTempFiles()
            val info = storageManager.getStorageInfo()
            val statuses = runCatching { compositeResolver.providerStatuses() }.getOrDefault(emptyList())
            _uiState.update { it.copy(storageInfo = info, providerStatuses = statuses) }
        }
    }

    fun refreshStorageAndProviders() = initializeStorageAndProviders()

    private fun loadStorageInfo() {
        viewModelScope.launch(Dispatchers.IO) {
            val info = storageManager.getStorageInfo()
            _uiState.update { it.copy(storageInfo = info) }
        }
    }

    fun onQueryChange(query: String, autoDebounce: Boolean = true) {
        _uiState.update { it.copy(query = query, error = null) }
        debounceJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            activeSearchJob?.cancel()
            searchGeneration++
            _uiState.update {
                it.copy(
                    remoteResults = emptyList(),
                    uncertainResults = emptyList(),
                    isSearching = false,
                    hasSearched = false,
                    statusNotice = null,
                )
            }
            return
        }
        if (autoDebounce) {
            val isDirectLink = SpotifyLinkParser.parse(trimmed) != null
            if (isDirectLink || trimmed.length >= 2) {
                debounceJob = viewModelScope.launch {
                    delay(if (isDirectLink) 120L else 420L)
                    searchRemote(trimmed, _uiState.value.activeProvider)
                }
            }
        }
    }

    fun searchRemote(query: String, provider: ProviderType? = _uiState.value.activeProvider) {
        debounceJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.isBlank()) {
            _uiState.update {
                it.copy(
                    activeProvider = provider,
                    error = if (query.isNotEmpty()) "Enter a song title, artist, Spotify track link, or HTTPS audio URL." else null,
                )
            }
            return
        }

        activeSearchJob?.cancel()
        val myGen = ++searchGeneration

        activeSearchJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    query = query,
                    activeProvider = provider,
                    isSearching = true,
                    error = null,
                    statusNotice = null,
                    hasSearched = true,
                )
            }
            try {
                val filter = if (provider != null) listOf(provider) else emptyList()
                val results = withContext(Dispatchers.IO) {
                    compositeResolver.search(trimmed, filter)
                }
                if (myGen != searchGeneration) return@launch // Prevent stale responses overwriting newer queries

                val errBanner = results.queryError?.userMessage()
                val notice = when {
                    errBanner != null && results.tracks.isNotEmpty() -> errBanner
                    results.providerErrors.isNotEmpty() && results.tracks.isEmpty() ->
                        results.providerErrors.values.firstOrNull()?.userMessage()
                    results.providerErrors.isNotEmpty() ->
                        "Notice: " + results.providerErrors.entries.joinToString("; ") { (p, e) ->
                            "${p.name}: ${e.userMessage()}"
                        }
                    results.tracks.isEmpty() && results.uncertainTracks.isEmpty() ->
                        "No tracks found for \"$trimmed\". Try including artist name or another provider."
                    else -> null
                }

                val statuses = withContext(Dispatchers.IO) {
                    runCatching { compositeResolver.providerStatuses() }.getOrDefault(_uiState.value.providerStatuses)
                }

                _uiState.update {
                    it.copy(
                        remoteResults = results.tracks,
                        uncertainResults = results.uncertainTracks,
                        isSearching = false,
                        activeProvider = provider,
                        error = if (results.tracks.isEmpty()) errBanner else null,
                        statusNotice = if (results.tracks.isEmpty() && errBanner != null) null else notice,
                        providerStatuses = statuses,
                    )
                }
                Timber.d("Discovery[$myGen]: ${results.tracks.size} tracks + ${results.uncertainTracks.size} uncertain for '$trimmed'")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (myGen != searchGeneration) return@launch
                Timber.e(e, "Discovery search failed")
                _uiState.update {
                    it.copy(
                        isSearching = false,
                        error = "Search failed: ${e.message ?: "Network error"}",
                    )
                }
            }
        }
    }

    fun openTrackDetails(track: RemoteTrack) {
        viewModelScope.launch {
            val localSong = withContext(Dispatchers.IO) {
                songRepository.findMatchingLocalSong(
                    title = track.title,
                    artist = track.artist,
                    isrc = track.isrc,
                    sourceProvider = track.provider.name,
                    sourceTrackId = track.id,
                )
            }
            val existingJob = jobs.value.firstOrNull {
                (it.provider == track.provider.name && it.sourceTrackId == track.id) ||
                    (track.downloadUrl != null && it.title.equals(track.title, true) && it.artist.equals(track.artist, true) && it.status.isActive)
            }
            val explanation = when {
                track.canDownload -> null
                track.provider == ProviderType.SPOTIFY ->
                    "Spotify identifies metadata only. Configure an authorized SpotiDown gateway in Provider Settings or search an open-access source below."
                track.isPreviewOnly ->
                    "This catalog source provides metadata and a 30s preview only; search an open-access download source or import a direct HTTPS audio URL."
                else ->
                    "${track.provider.name} does not offer direct download for this track."
            }

            _uiState.update {
                it.copy(
                    trackDetails = TrackDetailsState(
                        track = track,
                        selectedFormat = track.availableFormats.firstOrNull(),
                        localExistingSong = localSong,
                        existingQueueJob = existingJob,
                        isLoadingAlternatives = !track.canDownload,
                        availabilityExplanation = explanation,
                    )
                )
            }

            if (!track.canDownload) {
                loadAlternativesForDetails(track)
            }
        }
    }

    fun selectFormatOption(option: AudioFormatOption) {
        _uiState.update { st ->
            st.copy(trackDetails = st.trackDetails?.copy(selectedFormat = option))
        }
    }

    fun findAlternativeProviders() {
        val current = _uiState.value.trackDetails?.track ?: return
        _uiState.update { st ->
            st.copy(trackDetails = st.trackDetails?.copy(isLoadingAlternatives = true))
        }
        loadAlternativesForDetails(current)
    }

    private fun loadAlternativesForDetails(track: RemoteTrack) {
        viewModelScope.launch {
            val alts = withContext(Dispatchers.IO) {
                runCatching { compositeResolver.findDownloadAlternatives(track) }.getOrDefault(emptyList())
            }
            _uiState.update { st ->
                val details = st.trackDetails ?: return@update st
                if (details.track.id != track.id || details.track.provider != track.provider) return@update st
                st.copy(
                    trackDetails = details.copy(
                        alternativeCandidates = alts,
                        isLoadingAlternatives = false,
                    )
                )
            }
        }
    }

    fun closeTrackDetails() {
        _uiState.update { it.copy(trackDetails = null) }
    }

    fun downloadTrack(track: RemoteTrack, selectedFormat: AudioFormatOption? = null) {
        if (!track.canDownload) {
            openTrackDetails(track)
            return
        }
        val url = selectedFormat?.downloadUrl ?: track.downloadUrl ?: run {
            _uiState.update { it.copy(error = "No authorized download URL for '${track.title}'.") }
            return
        }
        val formatHint = selectedFormat?.format ?: track.fileFormat

        viewModelScope.launch {
            val maxSizeMb = preferences.maxDownloadSizeMb.first()
            val result = withContext(Dispatchers.IO) {
                downloadRepository.queueDownload(
                    DownloadRequest(
                        title = track.title,
                        artist = track.artist,
                        album = track.album,
                        artworkUrl = track.artworkUrl,
                        downloadUrl = url,
                        providerName = track.provider.name,
                        sourceTrackId = track.id,
                        fileFormatHint = formatHint,
                        attribution = track.attribution,
                        albumArtist = track.albumArtist,
                        trackNumber = track.trackNumber,
                        discNumber = track.discNumber,
                        year = track.year,
                        releaseDate = track.releaseDate,
                        genre = track.genre,
                        durationMs = track.duration,
                        isrc = track.isrc,
                        recordingVersion = track.recordingVersion,
                        maxFileSizeMb = maxSizeMb,
                    )
                )
            }
            when (result) {
                is FsxResult.Success -> {
                    _uiState.update {
                        it.copy(
                            statusNotice = "Queued '${track.title}' for download.",
                            error = null,
                            trackDetails = null,
                        )
                    }
                }
                is FsxResult.Error -> {
                    _uiState.update { it.copy(error = result.userMessage()) }
                }
                is FsxResult.Loading -> Unit
            }
        }
    }

    fun importDirectUrl(rawUrl: String) {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            _uiState.update { it.copy(error = "Enter an HTTPS audio URL.") }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isSearching = true, error = null) }
            val results = withContext(Dispatchers.IO) {
                compositeResolver.search(trimmed, listOf(ProviderType.DIRECT_URL))
            }
            val track = results.tracks.firstOrNull()
            if (track != null && track.canDownload) {
                _uiState.update { it.copy(isSearching = false) }
                downloadTrack(track)
            } else {
                val msg = results.queryError?.userMessage()
                    ?: results.providerErrors.values.firstOrNull()?.userMessage()
                    ?: "Could not verify audio at that HTTPS URL."
                _uiState.update { it.copy(isSearching = false, error = msg) }
            }
        }
    }

    fun importLocalUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) { downloadRepository.importLocalAudioUris(uris) }
            when (res) {
                is FsxResult.Success -> {
                    loadStorageInfo()
                    _uiState.update { it.copy(statusNotice = "Imported ${res.data} file(s) into Music/FSX and library.") }
                }
                is FsxResult.Error -> _uiState.update { it.copy(error = res.userMessage()) }
                is FsxResult.Loading -> Unit
            }
        }
    }

    fun pauseJob(jobId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            when (val res = downloadRepository.pauseJob(jobId)) {
                is FsxResult.Error -> _uiState.update { it.copy(error = res.userMessage()) }
                else -> Unit
            }
        }
    }

    fun resumeJob(jobId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            when (val res = downloadRepository.resumeJob(jobId)) {
                is FsxResult.Error -> _uiState.update { it.copy(error = res.userMessage()) }
                else -> Unit
            }
        }
    }

    fun retryJob(jobId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            when (val res = downloadRepository.retryJob(jobId)) {
                is FsxResult.Error -> _uiState.update { it.copy(error = res.userMessage()) }
                else -> Unit
            }
        }
    }

    fun cancelJob(jobId: String) {
        viewModelScope.launch(Dispatchers.IO) { downloadRepository.cancelJob(jobId) }
    }

    fun deleteJob(jobId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            downloadRepository.deleteJob(jobId)
            loadStorageInfo()
        }
    }

    fun clearCompleted() {
        viewModelScope.launch(Dispatchers.IO) {
            downloadRepository.clearCompleted()
            loadStorageInfo()
        }
    }

    fun clearError() {
        _uiState.update { it.copy(error = null, statusNotice = null) }
    }
}

/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.feature.importfeature

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.renomerx.fsx.core.common.extensions.normalizeForSearch
import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.datastore.AcquisitionMode
import dev.renomerx.fsx.core.datastore.FsxPreferences
import dev.renomerx.fsx.core.model.Playlist
import dev.renomerx.fsx.core.model.RemoteTrackPlaybackRequest
import dev.renomerx.fsx.core.model.Song
import dev.renomerx.fsx.core.provider.AudioFormatOption
import dev.renomerx.fsx.core.provider.FsxEngineMode
import dev.renomerx.fsx.core.provider.FsxPrecisionMusicEngine
import dev.renomerx.fsx.core.provider.ProviderStatusEntry
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.provider.RemoteTrack
import dev.renomerx.fsx.core.provider.SpotifyLinkParser
import dev.renomerx.fsx.core.provider.TrackMatchResult
import dev.renomerx.fsx.core.provider.TrackMatcher
import dev.renomerx.fsx.core.provider.TrackResolutionState
import dev.renomerx.fsx.core.scanner.download.DownloadRepository
import dev.renomerx.fsx.core.scanner.download.DownloadRequest
import dev.renomerx.fsx.core.scanner.repository.PlaylistRepository
import dev.renomerx.fsx.core.scanner.repository.SongRepository
import dev.renomerx.fsx.core.scanner.storage.FsxStorageManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

private fun audioMimeTypeForExtension(rawExtension: String?): String? {
    val extension = rawExtension?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) ?: return null
    return when (extension) {
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "m4a", "mp4" -> "audio/mp4"
        "ogg" -> "audio/ogg"
        "opus" -> "audio/opus"
        "wav" -> "audio/wav"
        "aac" -> "audio/aac"
        "webm" -> "audio/webm"
        else -> null
    }
}

data class ProgrammaticTextEvent(
    val text: String,
    val token: Long,
)

enum class ExtractionStage(val label: String) {
    IDLE(""),
    IDENTIFYING_RECORDING("Identifying Recording…"),
    SEARCHING_SOURCES("Searching Supported Sources…"),
    VERIFYING_MATCH("Verifying Match…"),
    INSPECTING_MEDIA("Inspecting Media…"),
    RESOLVING_STREAM("Resolving Stream…"),
    RESOLVING_MEDIA("Resolving Media…"),
    READY_TO_PLAY("Ready to Play"),
    DOWNLOADING("Downloading…"),
    PROCESSING_AUDIO("Processing Audio…"),
    EMBEDDING_METADATA("Embedding Metadata…"),
    SAVING("Saving…"),
    COMPLETED("Completed"),
    FAILED("Extraction Failed"),
}

data class TrackDetailsState(
    val track: RemoteTrack,
    val selectedFormat: AudioFormatOption? = track.availableFormats.firstOrNull(),
    val localExistingSong: Song? = null,
    val existingQueueJob: DownloadJob? = null,
    val alternativeCandidates: List<TrackMatchResult> = emptyList(),
    val isLoadingAlternatives: Boolean = false,
    val isInspectingCandidate: Boolean = false,
    val inspectionError: String? = null,
    val availabilityExplanation: String? = null,
)

data class DiscoveryUiState(
    val displayedQuery  : String                        = "",
    val localMatches    : List<Song>                    = emptyList(),
    val remoteResults   : List<RemoteTrack>             = emptyList(),
    val uncertainResults: List<TrackMatchResult>        = emptyList(),
    val isSearching     : Boolean                       = false,
    val extractionStage : ExtractionStage               = ExtractionStage.IDLE,
    val activeProvider  : ProviderType?                 = null,
    val acquisitionMode : AcquisitionMode               = AcquisitionMode.FSX_SMART_DOWNLOAD,
    val error           : String?                       = null,
    val statusNotice    : String?                       = null,
    val providerStatuses: List<ProviderStatusEntry>   = emptyList(),
    val storageInfo     : FsxStorageManager.StorageInfo? = null,
    val trackDetails    : TrackDetailsState?            = null,
    val hasSearched     : Boolean                       = false,
    val resolvingTrackId: String?                       = null,
    val programTextEvent: ProgrammaticTextEvent?        = null,
)

@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
@HiltViewModel
class DiscoveryViewModel internal constructor(
    private val storageManager    : FsxStorageManager,
    private val downloadRepository: DownloadRepository,
    private val precisionEngine   : FsxPrecisionMusicEngine,
    private val songRepository    : SongRepository,
    private val playlistRepository: PlaylistRepository,
    private val preferences       : FsxPreferences,
    private val ioDispatcher      : CoroutineDispatcher,
    private val defaultDispatcher : CoroutineDispatcher,
) : ViewModel() {

    @Inject
    constructor(
        storageManager    : FsxStorageManager,
        downloadRepository: DownloadRepository,
        precisionEngine   : FsxPrecisionMusicEngine,
        songRepository    : SongRepository,
        playlistRepository: PlaylistRepository,
        preferences       : FsxPreferences,
    ) : this(
        storageManager = storageManager,
        downloadRepository = downloadRepository,
        precisionEngine = precisionEngine,
        songRepository = songRepository,
        playlistRepository = playlistRepository,
        preferences = preferences,
        ioDispatcher = Dispatchers.IO,
        defaultDispatcher = Dispatchers.Default,
    )

    private val _uiState = MutableStateFlow(DiscoveryUiState())
    val uiState: StateFlow<DiscoveryUiState> = _uiState.asStateFlow()

    /**
     * Authoritative raw editable query text. Never trimmed or overwritten by
     * async normalization or remote search responses.
     */
    private val _rawQuery = MutableStateFlow("")
    val rawQuery: StateFlow<String> = _rawQuery.asStateFlow()

    private val _selectedProvider = MutableStateFlow<ProviderType?>(null)
    private val _explicitTrigger = MutableStateFlow(0L)

    val jobs: StateFlow<List<DownloadJob>> = downloadRepository
        .observeAllJobs()
        .map { entities -> entities.map { it.toUiDomainJob() } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val playlists: StateFlow<List<Playlist>> = playlistRepository
        .observePlaylists()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    @Volatile private var cachedLocalSongs: List<Song> = emptyList()
    @Volatile private var inFlightSearchKey: String? = null
    @Volatile private var suppressDebouncedKey: String? = null
    private val searchGeneration = AtomicLong(0L)
    private val programTextCounter = AtomicLong(0L)
    private var explicitSearchJob: Job? = null
    private var detailResolutionJob: Job? = null
    private var playResolutionJob: Job? = null
    private var lastSubmittedSpec: RemoteSearchSpec? = null

    private data class RemoteSearchSpec(
        val raw: String,
        val normalizedKey: String,
        val provider: ProviderType?,
        val mode: AcquisitionMode,
        val debounceMs: Long,
        val explicitSeq: Long,
        val isDirectLink: Boolean,
    )

    init {
        initializeStorageAndProviders()
        observeLocalSongs()
        observeAcquisitionPreferences()
        observeLocalInstantSearch()
        observeDebouncedRemoteDiscovery()
    }

    fun initializeStorageAndProviders() {
        viewModelScope.launch(ioDispatcher) {
            storageManager.cleanupTempFiles()
            val info = storageManager.getStorageInfo()
            val statuses = runCatching { precisionEngine.registry.statusSnapshot() }.getOrDefault(emptyList())
            _uiState.update { it.copy(storageInfo = info, providerStatuses = statuses) }
        }
    }

    fun refreshStorageAndProviders() = initializeStorageAndProviders()

    private fun loadStorageInfo() {
        viewModelScope.launch(ioDispatcher) {
            val info = storageManager.getStorageInfo()
            _uiState.update { it.copy(storageInfo = info) }
        }
    }

    private fun observeLocalSongs() {
        viewModelScope.launch(ioDispatcher) {
            songRepository.getAllSongs().collect { songs ->
                cachedLocalSongs = songs
            }
        }
    }

    private fun observeAcquisitionPreferences() {
        viewModelScope.launch {
            preferences.acquisitionMode.collect { mode ->
                _uiState.update { it.copy(acquisitionMode = mode) }
            }
        }
    }

    private fun observeLocalInstantSearch() {
        viewModelScope.launch {
            _rawQuery
                .debounce(80L)
                .map { it.trim() }
                .distinctUntilChanged()
                .collectLatest { trimmed ->
                    if (trimmed.isEmpty() || SpotifyLinkParser.parse(trimmed) != null || trimmed.startsWith("https://", true)) {
                        _uiState.update { it.copy(localMatches = emptyList()) }
                    } else {
                        val matches = withContext(defaultDispatcher) {
                            val norm = TrackMatcher.foldForComparison(trimmed.normalizeForSearch())
                            val tokens = norm.split(' ').filter { it.isNotBlank() }
                            if (tokens.isEmpty()) emptyList()
                            else cachedLocalSongs.filter { s ->
                                val hay = TrackMatcher.foldForComparison("${s.title} ${s.artist} ${s.album}".normalizeForSearch())
                                tokens.all { hay.contains(it) }
                            }.take(5)
                        }
                        _uiState.update { it.copy(localMatches = matches) }
                    }
                }
        }
    }

    private fun observeDebouncedRemoteDiscovery() {
        viewModelScope.launch {
            combine(
                _rawQuery,
                _selectedProvider,
                preferences.acquisitionMode,
                preferences.searchDebounceMs,
                _explicitTrigger,
            ) { raw, provider, mode, debounceMs, seq ->
                val isLink = SpotifyLinkParser.parse(raw) != null || raw.trim().startsWith("https://", true)
                val normalized = if (isLink) {
                    raw.trim()
                } else {
                    TrackMatcher.foldForComparison(raw.normalizeForSearch())
                }
                RemoteSearchSpec(
                    raw = raw,
                    normalizedKey = normalized,
                    provider = provider,
                    mode = mode,
                    debounceMs = if (isLink) 150L else debounceMs,
                    explicitSeq = seq,
                    isDirectLink = isLink,
                )
            }
                .distinctUntilChanged { old, new ->
                    old.normalizedKey == new.normalizedKey &&
                        old.provider == new.provider &&
                        old.mode == new.mode &&
                        old.explicitSeq == new.explicitSeq
                }
                .flatMapLatest { spec ->
                    flow {
                        if (spec.normalizedKey.isEmpty()) {
                            searchGeneration.incrementAndGet()
                            inFlightSearchKey = null
                            _uiState.update {
                                it.copy(
                                    displayedQuery = "",
                                    remoteResults = emptyList(),
                                    uncertainResults = emptyList(),
                                    isSearching = false,
                                    hasSearched = false,
                                    error = null,
                                    statusNotice = null,
                                )
                            }
                            return@flow
                        }

                        val key = "${spec.normalizedKey}|${spec.provider}|${spec.mode}"
                        if (spec.explicitSeq == 0L && suppressDebouncedKey == key) {
                            return@flow
                        }

                        // Wait debounce unless triggered explicitly
                        if (spec.explicitSeq == 0L) {
                            delay(spec.debounceMs)
                        }

                        if (spec.explicitSeq == 0L && suppressDebouncedKey == key) {
                            return@flow
                        }

                        val nonWsChars = spec.normalizedKey.count { !it.isWhitespace() }
                        if (!spec.isDirectLink && nonWsChars < 2 && spec.explicitSeq == 0L) {
                            // Minimum query length applies strictly to remote execution, never blocking input
                            return@flow
                        }

                        emit(spec)
                    }
                }
                .collectLatest { spec ->
                    executeRemoteDiscovery(spec)
                }
        }
    }

    /**
     * Called synchronously from TextField onValueChange. Preserves every character,
     * leading/trailing/consecutive spaces, punctuation, and Unicode script verbatim.
     */
    fun onRawQueryChange(rawText: String) {
        suppressDebouncedKey = null
        _rawQuery.value = rawText
        if (_uiState.value.error != null) {
            _uiState.update { it.copy(error = null) }
        }
    }

    fun selectProviderFilter(provider: ProviderType?) {
        suppressDebouncedKey = null
        _selectedProvider.value = provider
        _uiState.update { it.copy(activeProvider = provider) }
        val current = _rawQuery.value
        if (current.trim().isNotEmpty()) {
            _explicitTrigger.value = searchGeneration.incrementAndGet()
        }
    }

    fun submitExplicitSearch(rawText: String = _rawQuery.value, provider: ProviderType? = _selectedProvider.value) {
        val trimmed = rawText.trim()
        val mode = _uiState.value.acquisitionMode
        val normalized = if (trimmed.isNotEmpty()) {
            if (SpotifyLinkParser.parse(trimmed) != null || trimmed.startsWith("https://", true)) {
                trimmed
            } else {
                TrackMatcher.foldForComparison(trimmed.normalizeForSearch())
            }
        } else ""
        if (trimmed.isNotEmpty()) {
            suppressDebouncedKey = "$normalized|$provider|$mode"
        }
        _rawQuery.value = rawText
        _selectedProvider.value = provider
        if (trimmed.isBlank()) {
            _uiState.update {
                it.copy(
                    activeProvider = provider,
                    error = "Enter a song title, artist, Spotify track link, or HTTPS audio URL.",
                )
            }
            return
        }
        explicitSearchJob?.cancel()
        val myGen = searchGeneration.incrementAndGet()
        explicitSearchJob = viewModelScope.launch {
            executeRemoteDiscovery(
                RemoteSearchSpec(
                    raw = rawText,
                    normalizedKey = normalized,
                    provider = provider,
                    mode = mode,
                    debounceMs = 0L,
                    explicitSeq = myGen,
                    isDirectLink = SpotifyLinkParser.parse(trimmed) != null || trimmed.startsWith("https://", true),
                ),
                forcedGeneration = myGen,
            )
        }
    }

    fun applyExternalQuery(text: String) {
        val clean = text.trim()
        _rawQuery.value = clean
        _uiState.update {
            it.copy(
                programTextEvent = ProgrammaticTextEvent(clean, programTextCounter.incrementAndGet()),
                error = null,
            )
        }
        if (clean.isNotEmpty()) {
            submitExplicitSearch(clean, null)
        }
    }

    fun clearSearchInput() {
        searchGeneration.incrementAndGet()
        explicitSearchJob?.cancel()
        inFlightSearchKey = null
        _rawQuery.value = ""
        _uiState.update {
            it.copy(
                displayedQuery = "",
                remoteResults = emptyList(),
                uncertainResults = emptyList(),
                localMatches = emptyList(),
                isSearching = false,
                hasSearched = false,
                error = null,
                statusNotice = null,
                programTextEvent = ProgrammaticTextEvent("", programTextCounter.incrementAndGet()),
            )
        }
    }

    private suspend fun executeRemoteDiscovery(
        spec: RemoteSearchSpec,
        forcedGeneration: Long? = null,
    ) {
        val lookupKey = "${spec.normalizedKey}|${spec.provider}|${spec.mode}"
        if (forcedGeneration == null && inFlightSearchKey == lookupKey) {
            return
        }
        lastSubmittedSpec = spec
        inFlightSearchKey = lookupKey
        val myGen = forcedGeneration ?: searchGeneration.incrementAndGet()
        val trimmedForQuery = spec.raw.trim()
        val initialStage = if (spec.isDirectLink) ExtractionStage.IDENTIFYING_RECORDING else ExtractionStage.SEARCHING_SOURCES

        _uiState.update {
            it.copy(
                displayedQuery = trimmedForQuery,
                activeProvider = spec.provider,
                isSearching = true,
                extractionStage = initialStage,
                error = null,
                statusNotice = null,
                hasSearched = true,
            )
        }

        try {
            val filter = spec.provider?.let { listOf(it) } ?: emptyList()
            val engineMode = when (spec.mode) {
                AcquisitionMode.FSX_SMART_DOWNLOAD -> FsxEngineMode.SMART_DEFAULT
                AcquisitionMode.MANUAL_SOURCE_SELECTION -> FsxEngineMode.MANUAL_SOURCE_SELECTION
                AcquisitionMode.ARCHIVE_ORG_ONLY -> FsxEngineMode.ARCHIVE_ORG_ONLY
                AcquisitionMode.DIRECT_URL_ONLY -> FsxEngineMode.DIRECT_URL_ONLY
            }
            val nonWsChars = spec.normalizedKey.count { !it.isWhitespace() }
            val shouldRunExtractor = spec.explicitSeq > 0L ||
                spec.isDirectLink ||
                spec.provider == ProviderType.EXTRACTOR ||
                nonWsChars >= 3

            if (!spec.isDirectLink && spec.explicitSeq == 0L && shouldRunExtractor) {
                delay(300L)
                if (myGen != searchGeneration.get()) return
            }

            var latestResults = dev.renomerx.fsx.core.provider.CompositeSearchResults()
            withContext(ioDispatcher) {
                precisionEngine.discoverIncremental(
                    rawQuery = trimmedForQuery,
                    mode = engineMode,
                    providerFilter = filter,
                    includeExtractor = shouldRunExtractor,
                ).collect { snapshot ->
                    if (myGen != searchGeneration.get()) return@collect
                    latestResults = snapshot
                    _uiState.update {
                        it.copy(
                            displayedQuery = trimmedForQuery,
                            remoteResults = snapshot.tracks,
                            uncertainResults = snapshot.uncertainTracks,
                            extractionStage = if (snapshot.tracks.isEmpty()) ExtractionStage.SEARCHING_SOURCES else ExtractionStage.VERIFYING_MATCH,
                        )
                    }
                }
            }
            if (myGen != searchGeneration.get()) return

            val errBanner = latestResults.queryError?.userMessage()
            val nonCatalogErrors = latestResults.providerErrors.filterKeys { it != ProviderType.ITUNES_CATALOG }
            val notice = when {
                latestResults.resolvedLink?.message != null -> latestResults.resolvedLink!!.message
                errBanner != null && latestResults.tracks.isNotEmpty() -> errBanner
                nonCatalogErrors.isNotEmpty() && latestResults.tracks.isEmpty() ->
                    nonCatalogErrors.values.firstOrNull()?.userMessage()
                nonCatalogErrors.isNotEmpty() ->
                    "Notice: " + nonCatalogErrors.entries.joinToString("; ") { (p, e) ->
                        "${p.name}: ${e.userMessage()}"
                    }
                latestResults.tracks.isEmpty() && latestResults.uncertainTracks.isEmpty() ->
                    "No matching tracks found for \"$trimmedForQuery\". Include artist name or check archive/direct URL options."
                else -> null
            }

            val statuses = withContext(ioDispatcher) {
                runCatching { precisionEngine.registry.statusSnapshot() }.getOrDefault(_uiState.value.providerStatuses)
            }

            val finalHasError = latestResults.tracks.isEmpty() && latestResults.resolvedLink == null && errBanner != null
            _uiState.update {
                it.copy(
                    displayedQuery = trimmedForQuery,
                    remoteResults = latestResults.tracks,
                    uncertainResults = latestResults.uncertainTracks,
                    isSearching = false,
                    extractionStage = if (finalHasError) ExtractionStage.FAILED else ExtractionStage.IDLE,
                    activeProvider = spec.provider,
                    error = if (finalHasError) errBanner else null,
                    statusNotice = if (finalHasError) null else notice,
                    providerStatuses = statuses,
                )
            }
            Timber.d("Discovery[$myGen]: ${latestResults.tracks.size} tracks + ${latestResults.uncertainTracks.size} uncertain for '$trimmedForQuery'")
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            if (myGen != searchGeneration.get()) return
            Timber.e(e, "Discovery search failed")
            _uiState.update {
                it.copy(
                    isSearching = false,
                    extractionStage = ExtractionStage.FAILED,
                    error = "Search failed: ${e.message ?: "Network error"}",
                )
            }
        } finally {
            if (inFlightSearchKey == lookupKey) {
                inFlightSearchKey = null
            }
        }
    }

    fun cancelActiveSearchOrResolution() {
        searchGeneration.incrementAndGet()
        explicitSearchJob?.cancel()
        detailResolutionJob?.cancel()
        playResolutionJob?.cancel()
        inFlightSearchKey = null
        _uiState.update {
            it.copy(
                isSearching = false,
                resolvingTrackId = null,
                extractionStage = ExtractionStage.IDLE,
                trackDetails = it.trackDetails?.copy(isLoadingAlternatives = false, isInspectingCandidate = false),
            )
        }
    }

    fun retryLastSearch() {
        val current = _rawQuery.value.trim()
        if (current.isNotEmpty()) {
            inFlightSearchKey = null
            submitExplicitSearch(current, _selectedProvider.value)
        } else {
            lastSubmittedSpec?.let { spec ->
                inFlightSearchKey = null
                submitExplicitSearch(spec.raw, spec.provider)
            }
        }
    }

    fun openTrackDetails(track: RemoteTrack) {
        // Dedicated canonical resolution lifecycle: never cancelled by Discovery typing or search updates.
        detailResolutionJob?.cancel()
        detailResolutionJob = viewModelScope.launch {
            val localSong = withContext(ioDispatcher) {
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
            val needsCandidateInspection = track.resolutionState == TrackResolutionState.UNINSPECTED_CANDIDATE ||
                (track.provider == ProviderType.EXTRACTOR && !track.canDownload && !track.extractorTargetUrl.isNullOrBlank())

            val explanation = when {
                needsCandidateInspection ->
                    "Inspecting source streams and verifying format availability…"
                track.canDownload -> null
                track.provider == ProviderType.SPOTIFY ->
                    "Spotify identifies recording metadata cleanly, but does not offer direct audio downloads. Search open-access sources below or attach an authorized HTTPS audio URL."
                track.provider == ProviderType.ITUNES_CATALOG ->
                    "Verified catalog recording (full-length metadata & artwork). Select an open-access download candidate below, paste an authorized HTTPS audio URL, or import a local file."
                else ->
                    "${track.provider.name} does not expose a direct downloadable full-length file for this item."
            }

            _uiState.update {
                it.copy(
                    extractionStage = if (needsCandidateInspection) ExtractionStage.INSPECTING_MEDIA else it.extractionStage,
                    trackDetails = TrackDetailsState(
                        track = track,
                        selectedFormat = track.availableFormats.firstOrNull(),
                        localExistingSong = localSong,
                        existingQueueJob = existingJob,
                        isLoadingAlternatives = !track.canDownload && !needsCandidateInspection,
                        isInspectingCandidate = needsCandidateInspection,
                        availabilityExplanation = explanation,
                    )
                )
            }

            if (needsCandidateInspection) {
                inspectCandidateForDetails(track)
            } else if (!track.canDownload) {
                loadAlternativesIntoDetails(track)
            }
        }
    }

    fun retryTrackInspection() {
        val track = _uiState.value.trackDetails?.track ?: return
        openTrackDetails(track)
    }

    private suspend fun inspectCandidateForDetails(track: RemoteTrack) {
        val inspectedRes = withContext(ioDispatcher) {
            precisionEngine.inspectExtractorCandidate(track)
        }
        _uiState.update { st ->
            val details = st.trackDetails ?: return@update st
            if (details.track.id != track.id || details.track.provider != track.provider) return@update st
            when (inspectedRes) {
                is FsxResult.Success -> {
                    val inspected = inspectedRes.data
                    val updatedList = st.remoteResults.map { item ->
                        if (item.provider == inspected.provider && item.id == inspected.id) inspected else item
                    }
                    st.copy(
                        remoteResults = updatedList,
                        extractionStage = ExtractionStage.IDLE,
                        trackDetails = details.copy(
                            track = inspected,
                            selectedFormat = inspected.availableFormats.firstOrNull(),
                            isInspectingCandidate = false,
                            inspectionError = null,
                            availabilityExplanation = if (inspected.canDownload) null else "Inspected source has no direct download URL or is unavailable.",
                        )
                    )
                }
                is FsxResult.Error -> st.copy(
                    extractionStage = ExtractionStage.FAILED,
                    trackDetails = details.copy(
                        isInspectingCandidate = false,
                        inspectionError = inspectedRes.userMessage(),
                        availabilityExplanation = inspectedRes.userMessage(),
                    )
                )
                is FsxResult.Loading -> st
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
        detailResolutionJob?.cancel()
        detailResolutionJob = viewModelScope.launch {
            _uiState.update { st ->
                st.copy(
                    extractionStage = ExtractionStage.SEARCHING_SOURCES,
                    trackDetails = st.trackDetails?.copy(isLoadingAlternatives = true, inspectionError = null),
                )
            }
            loadAlternativesIntoDetails(current)
        }
    }

    private suspend fun loadAlternativesIntoDetails(track: RemoteTrack) {
        val alts = withContext(ioDispatcher) {
            runCatching { precisionEngine.findDownloadAlternatives(track) }.getOrDefault(emptyList())
        }
        _uiState.update { st ->
            val details = st.trackDetails ?: return@update st
            if (details.track.id != track.id || details.track.provider != track.provider) return@update st
            st.copy(
                extractionStage = ExtractionStage.IDLE,
                trackDetails = details.copy(
                    alternativeCandidates = alts,
                    isLoadingAlternatives = false,
                )
            )
        }
    }

    fun closeTrackDetails() {
        _uiState.update {
            val nextStage = if (it.extractionStage == ExtractionStage.INSPECTING_MEDIA ||
                it.extractionStage == ExtractionStage.RESOLVING_MEDIA ||
                it.extractionStage == ExtractionStage.RESOLVING_STREAM ||
                it.extractionStage == ExtractionStage.SEARCHING_SOURCES
            ) ExtractionStage.IDLE else it.extractionStage
            it.copy(trackDetails = null, extractionStage = nextStage)
        }
    }

    fun downloadTrack(track: RemoteTrack, selectedFormat: AudioFormatOption? = null) {
        if (!track.canDownload) {
            openTrackDetails(track)
            return
        }
        val url = selectedFormat?.downloadUrl ?: track.downloadUrl ?: track.extractorTargetUrl ?: run {
            _uiState.update { it.copy(error = "No permitted download URL for '${track.title}'.") }
            return
        }
        val formatHint = selectedFormat?.format ?: track.fileFormat
        val backend = if (track.provider == ProviderType.EXTRACTOR || !track.extractorTargetUrl.isNullOrBlank()) {
            "YTDLP_EXTRACTOR"
        } else {
            "HTTP"
        }

        viewModelScope.launch {
            val maxSizeMb = preferences.maxDownloadSizeMb.first()
            val result = withContext(ioDispatcher) {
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
                        executionBackend = backend,
                        selectedFormatId = selectedFormat?.formatId ?: track.preferredFormatId,
                        sourcePlatform = track.sourcePlatform,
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
                is FsxResult.Error -> _uiState.update { it.copy(error = result.userMessage()) }
                is FsxResult.Loading -> Unit
            }
        }
    }

    fun attachAuthorizedUrlToRecording(recording: RemoteTrack, rawUrl: String) {
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("https://", ignoreCase = true)) {
            _uiState.update { it.copy(error = "Only valid public HTTPS audio URLs are allowed.") }
            return
        }
        viewModelScope.launch {
            val mergedTrack = recording.copy(
                downloadUrl = trimmed,
                streamUrl = trimmed,
                canDownload = true,
                canStream = true,
                provider = ProviderType.DIRECT_URL,
                fileFormat = trimmed.substringAfterLast('.', "").substringBefore('?').lowercase().ifBlank { "mp3" },
            )
            downloadTrack(mergedTrack)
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
            val results = withContext(ioDispatcher) {
                precisionEngine.discover(trimmed, mode = FsxEngineMode.DIRECT_URL_ONLY, providerFilter = listOf(ProviderType.DIRECT_URL))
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
            val res = withContext(ioDispatcher) { downloadRepository.importLocalAudioUris(uris) }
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
        viewModelScope.launch(ioDispatcher) {
            when (val res = downloadRepository.pauseJob(jobId)) {
                is FsxResult.Error -> _uiState.update { it.copy(error = res.userMessage()) }
                else -> Unit
            }
        }
    }

    fun resumeJob(jobId: String) {
        viewModelScope.launch(ioDispatcher) {
            when (val res = downloadRepository.resumeJob(jobId)) {
                is FsxResult.Error -> _uiState.update { it.copy(error = res.userMessage()) }
                else -> Unit
            }
        }
    }

    fun retryJob(jobId: String) {
        viewModelScope.launch(ioDispatcher) {
            when (val res = downloadRepository.retryJob(jobId)) {
                is FsxResult.Error -> _uiState.update { it.copy(error = res.userMessage()) }
                else -> Unit
            }
        }
    }

    fun cancelJob(jobId: String) {
        viewModelScope.launch(ioDispatcher) { downloadRepository.cancelJob(jobId) }
    }

    fun deleteJob(jobId: String) {
        viewModelScope.launch(ioDispatcher) {
            downloadRepository.deleteJob(jobId)
            loadStorageInfo()
        }
    }

    fun clearCompleted() {
        viewModelScope.launch(ioDispatcher) {
            downloadRepository.clearCompleted()
            loadStorageInfo()
        }
    }

    fun clearError() {
        _uiState.update { it.copy(error = null, statusNotice = null) }
    }

    fun buildPlaybackRequest(
        track: RemoteTrack,
        selectedFormat: AudioFormatOption? = null,
    ): RemoteTrackPlaybackRequest? {
        val streamUrl = selectedFormat?.downloadUrl
            ?: track.streamUrl?.takeIf { it.startsWith("https://", true) }
        val extractorUrl = track.extractorTargetUrl?.takeIf { it.startsWith("https://", true) }
            ?: track.downloadUrl?.takeIf { track.provider == ProviderType.EXTRACTOR && it.startsWith("https://", true) }
        if (streamUrl.isNullOrBlank() && extractorUrl.isNullOrBlank()) return null

        val canonicalId = precisionEngine.toCanonicalRecording(track).canonicalId
        return RemoteTrackPlaybackRequest(
            canonicalId = canonicalId,
            title = track.title,
            artist = track.artist.ifBlank { "Unknown Artist" },
            album = track.album,
            artworkUrl = track.artworkUrl,
            durationMs = track.duration,
            directStreamUrl = streamUrl,
            extractorTargetUrl = extractorUrl,
            preferredFormatId = selectedFormat?.formatId ?: track.preferredFormatId,
            mimeType = audioMimeTypeForExtension(selectedFormat?.format ?: track.fileFormat),
            sourcePlatform = track.sourcePlatform ?: track.provider.name,
            providerName = track.provider.name,
            sourceTrackId = track.id,
            isrc = track.isrc,
        )
    }

    fun findLocalMatchingSong(track: RemoteTrack): Song? {
        val normTitle = TrackMatcher.foldForComparison(track.title.normalizeForSearch())
        val normArtist = TrackMatcher.foldForComparison(track.artist.normalizeForSearch())
        return cachedLocalSongs.firstOrNull { local ->
            (!track.isrc.isNullOrBlank() && local.isrc.equals(track.isrc, ignoreCase = true)) ||
                (local.sourceProvider == track.provider.name && local.sourceTrackId == track.id) ||
                (normTitle.isNotBlank() &&
                    TrackMatcher.foldForComparison(local.title.normalizeForSearch()) == normTitle &&
                    (normArtist.isBlank() || TrackMatcher.foldForComparison(local.artist.normalizeForSearch()) == normArtist))
        }
    }

    fun playOrResolveOnline(
        track: RemoteTrack,
        selectedFormat: AudioFormatOption? = null,
        onPlayOffline: (Song) -> Unit,
        onPlayOnline: (RemoteTrackPlaybackRequest) -> Unit,
    ) {
        findLocalMatchingSong(track)?.let { existing ->
            onPlayOffline(existing)
            return
        }
        if (track.resolutionState != TrackResolutionState.UNINSPECTED_CANDIDATE) {
            buildPlaybackRequest(track, selectedFormat)?.let { req ->
                onPlayOnline(req)
                return
            }
        }
        // Dedicated play resolution job (independent of search lifecycle)
        playResolutionJob?.cancel()
        playResolutionJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    resolvingTrackId = track.id,
                    extractionStage = if (track.resolutionState == TrackResolutionState.UNINSPECTED_CANDIDATE) {
                        ExtractionStage.INSPECTING_MEDIA
                    } else {
                        ExtractionStage.RESOLVING_STREAM
                    },
                    error = null,
                )
            }
            if (track.resolutionState == TrackResolutionState.UNINSPECTED_CANDIDATE) {
                val inspectedRes = withContext(ioDispatcher) {
                    precisionEngine.inspectExtractorCandidate(track)
                }
                _uiState.update { it.copy(resolvingTrackId = null) }
                when (inspectedRes) {
                    is FsxResult.Success -> {
                        val req = buildPlaybackRequest(inspectedRes.data, selectedFormat)
                        _uiState.update {
                            it.copy(
                                extractionStage = if (req != null) ExtractionStage.READY_TO_PLAY else ExtractionStage.FAILED,
                            )
                        }
                        if (req != null) onPlayOnline(req) else openTrackDetails(inspectedRes.data)
                    }
                    is FsxResult.Error -> _uiState.update {
                        it.copy(extractionStage = ExtractionStage.FAILED, error = inspectedRes.userMessage())
                    }
                    is FsxResult.Loading -> Unit
                }
                return@launch
            }

            val res = withContext(ioDispatcher) {
                precisionEngine.resolveActionableSourceForTrack(track)
            }
            _uiState.update { it.copy(resolvingTrackId = null) }
            when (res) {
                is FsxResult.Success -> {
                    val best = res.data.firstOrNull()?.candidate
                    val enriched = best?.copy(
                        artworkUrl = best.artworkUrl ?: track.artworkUrl,
                        album = best.album ?: track.album,
                        isrc = best.isrc ?: track.isrc,
                    )
                    val req = enriched?.let { buildPlaybackRequest(it) }
                    _uiState.update {
                        it.copy(extractionStage = if (req != null) ExtractionStage.READY_TO_PLAY else ExtractionStage.IDLE)
                    }
                    if (req != null) {
                        onPlayOnline(req)
                    } else {
                        openTrackDetails(track)
                    }
                }
                is FsxResult.Error -> {
                    _uiState.update { it.copy(extractionStage = ExtractionStage.FAILED, error = res.userMessage()) }
                }
                is FsxResult.Loading -> Unit
            }
        }
    }
}

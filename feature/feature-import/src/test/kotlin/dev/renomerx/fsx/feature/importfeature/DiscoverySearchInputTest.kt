package dev.renomerx.fsx.feature.importfeature

import com.google.common.truth.Truth.assertThat
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.datastore.AcquisitionMode
import dev.renomerx.fsx.core.datastore.ArtworkQualityPreference
import dev.renomerx.fsx.core.datastore.DuplicatePolicy
import dev.renomerx.fsx.core.datastore.FsxPreferences
import dev.renomerx.fsx.core.datastore.OnlinePlaybackQuality
import dev.renomerx.fsx.core.datastore.PlayerThemePreference
import dev.renomerx.fsx.core.datastore.PreferredAudioContainer
import dev.renomerx.fsx.core.datastore.ReplayGainMode
import dev.renomerx.fsx.core.datastore.StorageOrganizationMode
import dev.renomerx.fsx.core.datastore.ViewMode
import dev.renomerx.fsx.core.model.Album
import dev.renomerx.fsx.core.model.Artist
import dev.renomerx.fsx.core.model.FsxThemeMode
import dev.renomerx.fsx.core.model.Playlist
import dev.renomerx.fsx.core.model.RepeatMode
import dev.renomerx.fsx.core.model.ShuffleMode
import dev.renomerx.fsx.core.model.Song
import dev.renomerx.fsx.core.model.SortDirection
import dev.renomerx.fsx.core.model.SortOption
import dev.renomerx.fsx.core.provider.AudioQuality
import dev.renomerx.fsx.core.provider.AudioSourceProvider
import dev.renomerx.fsx.core.provider.CatalogMetadataSource
import dev.renomerx.fsx.core.provider.FsxPrecisionMusicEngine
import dev.renomerx.fsx.core.provider.ProviderAvailability
import dev.renomerx.fsx.core.provider.ProviderCapabilities
import dev.renomerx.fsx.core.provider.ProviderCapability
import dev.renomerx.fsx.core.provider.ProviderRegistry
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.provider.RemoteSearchResults
import dev.renomerx.fsx.core.provider.RemoteTrack
import dev.renomerx.fsx.core.scanner.download.DownloadRepository
import dev.renomerx.fsx.core.scanner.repository.PlaylistRepository
import dev.renomerx.fsx.core.scanner.repository.SongRepository
import dev.renomerx.fsx.core.scanner.storage.FsxStorageManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DiscoverySearchInputTest {

    private val testDispatcher = StandardTestDispatcher()

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun fakePrefs(debounceMs: Long = 600L): FsxPreferences = object : FsxPreferences {
        override val themeMode = flowOf(FsxThemeMode.DARK)
        override suspend fun setThemeMode(mode: FsxThemeMode) {}
        override val playerTheme = flowOf(PlayerThemePreference.DEFAULT)
        override suspend fun setPlayerTheme(theme: PlayerThemePreference) {}
        override val songSortOption = flowOf(SortOption.TITLE)
        override val songSortDirection = flowOf(SortDirection.ASCENDING)
        override suspend fun setSongSort(option: SortOption, direction: SortDirection) {}
        override val albumSortOption = flowOf(SortOption.TITLE)
        override val albumSortDirection = flowOf(SortDirection.ASCENDING)
        override suspend fun setAlbumSort(option: SortOption, direction: SortDirection) {}
        override val artistSortOption = flowOf(SortOption.TITLE)
        override val artistSortDirection = flowOf(SortDirection.ASCENDING)
        override suspend fun setArtistSort(option: SortOption, direction: SortDirection) {}
        override val libraryViewMode = flowOf(ViewMode.LIST)
        override suspend fun setLibraryViewMode(mode: ViewMode) {}
        override val gridColumnCount = flowOf(3)
        override suspend fun setGridColumnCount(count: Int) {}
        override val lastShuffleMode = flowOf(ShuffleMode.OFF)
        override suspend fun setShuffleMode(mode: ShuffleMode) {}
        override val lastRepeatMode = flowOf(RepeatMode.OFF)
        override suspend fun setRepeatMode(mode: RepeatMode) {}
        override val gaplessPlayback = flowOf(true)
        override suspend fun setGaplessPlayback(enabled: Boolean) {}
        override val crossfadeDuration = flowOf(0)
        override suspend fun setCrossfadeDuration(seconds: Int) {}
        override val replayGainMode = flowOf(ReplayGainMode.OFF)
        override suspend fun setReplayGainMode(mode: ReplayGainMode) {}
        override val playbackSpeed = flowOf(1.0f)
        override suspend fun setPlaybackSpeed(speed: Float) {}
        override val autoFetchLyrics = flowOf(true)
        override suspend fun setAutoFetchLyrics(enabled: Boolean) {}
        override val preferSyncedLyrics = flowOf(true)
        override suspend fun setPreferSyncedLyrics(enabled: Boolean) {}
        override val lyricsFontSize = flowOf(18f)
        override suspend fun setLyricsFontSize(size: Float) {}
        override val scrobblingEnabled = flowOf(false)
        override suspend fun setScrobblingEnabled(enabled: Boolean) {}
        override val statisticsEnabled = flowOf(true)
        override suspend fun setStatisticsEnabled(enabled: Boolean) {}
        override val excludedFolders = flowOf(emptySet<String>())
        override suspend fun addExcludedFolder(path: String) {}
        override suspend fun removeExcludedFolder(path: String) {}
        override val lastSleepTimerMinutes = flowOf(30)
        override suspend fun setLastSleepTimerMinutes(minutes: Int) {}
        override val hasCompletedOnboarding = flowOf(true)
        override suspend fun setOnboardingCompleted() {}
        override val lowPowerRendering = flowOf(false)
        override suspend fun setLowPowerRendering(enabled: Boolean) {}
        override val reducedMotion = flowOf(false)
        override suspend fun setReducedMotion(enabled: Boolean) {}
        override val maxDownloadSizeMb = flowOf(150)
        override suspend fun setMaxDownloadSizeMb(limitMb: Int) {}
        override val acquisitionMode = flowOf(AcquisitionMode.FSX_SMART_DOWNLOAD)
        override suspend fun setAcquisitionMode(mode: AcquisitionMode) {}
        override val preferredProvider = flowOf("FSX_PRECISION")
        override suspend fun setPreferredProvider(providerName: String) {}
        override val disabledProviders = flowOf(emptySet<String>())
        override suspend fun setProviderEnabled(providerName: String, enabled: Boolean) {}
        override val jamendoClientId = flowOf("")
        override suspend fun setJamendoClientId(clientId: String) {}
        override val typeTubeEnabled = flowOf(false)
        override suspend fun setTypeTubeEnabled(enabled: Boolean) {}
        override val maxConcurrentDownloads = flowOf(2)
        override suspend fun setMaxConcurrentDownloads(count: Int) {}
        override val wifiOnlyDownloads = flowOf(false)
        override suspend fun setWifiOnlyDownloads(wifiOnly: Boolean) {}
        override val autoRetryFailedDownloads = flowOf(true)
        override suspend fun setAutoRetryFailedDownloads(enabled: Boolean) {}
        override val enableHttpRangeResume = flowOf(true)
        override suspend fun setEnableHttpRangeResume(enabled: Boolean) {}
        override val storageOrganizationMode = flowOf(StorageOrganizationMode.ARTIST_ALBUM)
        override suspend fun setStorageOrganizationMode(mode: StorageOrganizationMode) {}
        override val duplicatePolicy = flowOf(DuplicatePolicy.SKIP_EXISTING)
        override suspend fun setDuplicatePolicy(policy: DuplicatePolicy) {}
        override val preferredDownloadQuality = flowOf("BEST_AVAILABLE")
        override suspend fun setPreferredDownloadQuality(quality: String) {}
        override val preserveOriginalAudioFormat = flowOf(true)
        override suspend fun setPreserveOriginalAudioFormat(preserve: Boolean) {}
        override val convertToMp3Enabled = flowOf(false)
        override suspend fun setConvertToMp3Enabled(enabled: Boolean) {}
        override val mp3BitrateKbps = flowOf(192)
        override suspend fun setMp3BitrateKbps(bitrateKbps: Int) {}
        override val autoMetadataEnrichment = flowOf(true)
        override suspend fun setAutoMetadataEnrichment(enabled: Boolean) {}
        override val embedArtworkAndTags = flowOf(true)
        override suspend fun setEmbedArtworkAndTags(enabled: Boolean) {}
        override val artworkQualityPreference = flowOf(ArtworkQualityPreference.HIGH_RES_600)
        override suspend fun setArtworkQualityPreference(quality: ArtworkQualityPreference) {}
        override val autoLibrarySync = flowOf(true)
        override suspend fun setAutoLibrarySync(enabled: Boolean) {}
        override val downloadNotificationsEnabled = flowOf(true)
        override suspend fun setDownloadNotificationsEnabled(enabled: Boolean) {}
        override val providerFallbackEnabled = flowOf(true)
        override suspend fun setProviderFallbackEnabled(enabled: Boolean) {}
        override val searchDebounceMs = flowOf(debounceMs)
        override suspend fun setSearchDebounceMs(ms: Long) {}
        override val onlinePlaybackQuality = flowOf(OnlinePlaybackQuality.AUTO)
        override suspend fun setOnlinePlaybackQuality(quality: OnlinePlaybackQuality) {}
        override val wifiOnlyStreaming = flowOf(false)
        override suspend fun setWifiOnlyStreaming(wifiOnly: Boolean) {}
        override val playbackCacheMaxMb = flowOf(512)
        override suspend fun setPlaybackCacheMaxMb(maxMb: Int) {}
        override val preferredAudioContainer = flowOf(PreferredAudioContainer.ORIGINAL_BEST)
        override suspend fun setPreferredAudioContainer(container: PreferredAudioContainer) {}
        override val lastRuntimeUpdateAtMs = flowOf(0L)
        override suspend fun setLastRuntimeUpdate(version: String, updatedAtMs: Long) {}
        override val lastRuntimeUpdateVersion = flowOf("")
        override suspend fun migrateLegacyAcquisitionPreferences() {}
    }

    private fun buildViewModel(
        catalogSearchHandler: suspend (String) -> FsxResult<List<RemoteTrack>>,
    ): DiscoveryViewModel {
        val storage = mockk<FsxStorageManager>(relaxed = true)
        every { storage.getStorageInfo() } returns FsxStorageManager.StorageInfo("/Music/FSX", 0, 0L, 1_000_000_000L)
        val dlRepo = mockk<DownloadRepository>(relaxed = true)
        every { dlRepo.observeAllJobs() } returns MutableStateFlow(emptyList())
        val songRepo = mockk<SongRepository>(relaxed = true)
        every { songRepo.getAllSongs() } returns flowOf(emptyList())
        val playlistRepo = mockk<PlaylistRepository>(relaxed = true)
        every { playlistRepo.observePlaylists() } returns flowOf(emptyList())

        val catalog = object : CatalogMetadataSource {
            override val sourceName = "Mock Catalog"
            override suspend fun searchCatalog(query: String, limit: Int) = catalogSearchHandler(query)
            override suspend fun lookupById(catalogTrackId: String) = FsxResult.Error("Unused")
        }
        val engine = FsxPrecisionMusicEngine(
            registry = ProviderRegistry(emptyList()),
            catalogSource = catalog,
        )
        return DiscoveryViewModel(
            storageManager = storage,
            downloadRepository = dlRepo,
            precisionEngine = engine,
            songRepository = songRepo,
            playlistRepository = playlistRepo,
            preferences = fakePrefs(600L),
            ioDispatcher = testDispatcher,
            defaultDispatcher = testDispatcher,
        )
    }

    @Test
    fun `raw input preserves spaces, trailing spaces, consecutive spaces and Unicode during debounced typing`() = runTest(testDispatcher) {
        val networkQueries = mutableListOf<String>()
        val vm = buildViewModel { q ->
            networkQueries += q
            delay(150)
            FsxResult.Success(
                listOf(
                    RemoteTrack(
                        id = "cat-$q",
                        title = "Result for $q",
                        artist = "Arijit Singh",
                        album = "Aashiqui 2",
                        albumArtist = "Mithoon",
                        artworkUrl = "https://example.com/art.jpg",
                        duration = 262_000L,
                        year = 2013,
                        genre = "Bollywood",
                        isrc = null,
                        externalUrl = null,
                        provider = ProviderType.ITUNES_CATALOG,
                        canStream = false,
                        canDownload = false,
                        streamUrl = null,
                        downloadUrl = null,
                        quality = AudioQuality.UNKNOWN,
                        fileFormat = null,
                        attribution = "Catalog",
                    )
                )
            )
        }

        // Simulate realistic slow typing pausing after 3 chars ("Tum") while hitting spacebar
        vm.onRawQueryChange("T")
        advanceTimeBy(100)
        vm.onRawQueryChange("Tu")
        advanceTimeBy(100)
        vm.onRawQueryChange("Tum")
        // Pause slightly under debounce, then hit spacebar just before debounce fires
        advanceTimeBy(550)
        vm.onRawQueryChange("Tum ")
        assertThat(vm.rawQuery.value).isEqualTo("Tum ")

        // Wait until debounce emits first remote call, keep typing consecutive space & second word
        advanceTimeBy(650)
        assertThat(vm.rawQuery.value).isEqualTo("Tum ")
        assertThat(vm.uiState.value.programTextEvent).isNull()

        vm.onRawQueryChange("Tum  Hi Ho Arijit Singh")
        assertThat(vm.rawQuery.value).isEqualTo("Tum  Hi Ho Arijit Singh")

        // Before 600ms debounce elapses, second search must not fire
        advanceTimeBy(400)
        assertThat(networkQueries).hasSize(1)

        advanceTimeBy(400)
        advanceUntilIdle()
        assertThat(vm.rawQuery.value).isEqualTo("Tum  Hi Ho Arijit Singh")
        assertThat(vm.uiState.value.programTextEvent).isNull()
        assertThat(vm.uiState.value.remoteResults.firstOrNull()?.title).isEqualTo("Result for Tum  Hi Ho Arijit Singh")
    }

    @Test
    fun `explicit search and stale out-of-order response cancellation protect newest results`() = runTest(testDispatcher) {
        val vm = buildViewModel { q ->
            if (q.contains("Slow")) {
                delay(1200)
            } else {
                delay(50)
            }
            FsxResult.Success(
                listOf(
                    RemoteTrack(
                        id = "id-$q",
                        title = q,
                        artist = "Test Artist",
                        album = null,
                        albumArtist = null,
                        artworkUrl = null,
                        duration = 200_000L,
                        year = 2024,
                        genre = null,
                        isrc = null,
                        externalUrl = null,
                        provider = ProviderType.ITUNES_CATALOG,
                        canStream = false,
                        canDownload = false,
                        streamUrl = null,
                        downloadUrl = null,
                        quality = AudioQuality.UNKNOWN,
                        fileFormat = null,
                        attribution = "Catalog",
                    )
                )
            )
        }

        // Launch slow query immediately
        vm.submitExplicitSearch("Slow Query")
        advanceTimeBy(100)
        // Supersede with fast explicit query
        vm.submitExplicitSearch("Fast Query")
        advanceUntilIdle()

        assertThat(vm.uiState.value.remoteResults.map { it.title }).containsExactly("Fast Query")

        // Explicit Hindi input preserves script verbatim
        vm.onRawQueryChange("तुम ही हो ")
        assertThat(vm.rawQuery.value).isEqualTo("तुम ही हो ")
        vm.clearSearchInput()
        advanceUntilIdle()
        assertThat(vm.rawQuery.value).isEmpty()
        assertThat(vm.uiState.value.programTextEvent?.text).isEmpty()
    }

    @Test
    fun `canonical detail resolution is isolated from subsequent discovery typing and supports cancel and retry`() = runTest(testDispatcher) {
        var failFirst = true
        val vm = buildViewModel { q ->
            delay(100)
            if (failFirst) {
                failFirst = false
                FsxResult.Error("Temporary outage", code = dev.renomerx.fsx.core.common.result.ErrorCode.NETWORK_ERROR)
            } else {
                FsxResult.Success(
                    listOf(
                        RemoteTrack(
                            id = "cat-$q",
                            title = q,
                            artist = "Catalog Artist",
                            album = "Album",
                            albumArtist = "Catalog Artist",
                            artworkUrl = null,
                            duration = 210_000L,
                            year = 2024,
                            genre = "Pop",
                            isrc = null,
                            externalUrl = null,
                            provider = ProviderType.ITUNES_CATALOG,
                            canStream = false,
                            canDownload = false,
                            streamUrl = null,
                            downloadUrl = null,
                            quality = AudioQuality.UNKNOWN,
                            fileFormat = null,
                            attribution = "Catalog",
                            resolutionState = dev.renomerx.fsx.core.provider.TrackResolutionState.IDENTIFIED_METADATA_ONLY,
                        )
                    )
                )
            }
        }

        // First search errors cleanly -> Retry recovers
        vm.submitExplicitSearch("Cheques by Shubh")
        advanceUntilIdle()
        assertThat(vm.uiState.value.error).contains("Temporary")
        assertThat(vm.uiState.value.extractionStage).isEqualTo(ExtractionStage.FAILED)

        vm.retryLastSearch()
        advanceUntilIdle()
        assertThat(vm.uiState.value.error).isNull()
        assertThat(vm.uiState.value.remoteResults.firstOrNull()?.title).isEqualTo("Cheques by Shubh")

        // Opening track details launches dedicated lifecycle; typing new query does NOT clear or cancel details
        val target = vm.uiState.value.remoteResults.first()
        vm.openTrackDetails(target)
        advanceTimeBy(20)
        vm.onRawQueryChange("Kalyani")
        advanceTimeBy(100)
        assertThat(vm.uiState.value.trackDetails?.track?.id).isEqualTo(target.id)

        // Explicit cancel resets searching/stage cleanly
        vm.cancelActiveSearchOrResolution()
        assertThat(vm.uiState.value.isSearching).isFalse()
        assertThat(vm.uiState.value.extractionStage).isEqualTo(ExtractionStage.IDLE)
    }
}

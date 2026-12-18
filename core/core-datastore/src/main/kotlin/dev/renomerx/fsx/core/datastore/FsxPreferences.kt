/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.datastore

import dev.renomerx.fsx.core.model.FsxThemeMode
import dev.renomerx.fsx.core.model.RepeatMode
import dev.renomerx.fsx.core.model.ShuffleMode
import dev.renomerx.fsx.core.model.SortDirection
import dev.renomerx.fsx.core.model.SortOption
import kotlinx.coroutines.flow.Flow

enum class PlayerThemePreference { DEFAULT, MINIMAL, GRADIENT, BLUR, VINYL, FULL_ART }
enum class ViewMode               { LIST, GRID, COMPACT_LIST }
enum class ReplayGainMode         { OFF, TRACK, ALBUM, AUTO }
enum class StorageOrganizationMode { ARTIST_ALBUM, FLAT, ARTIST_ONLY }
enum class AcquisitionMode { FSX_SMART_DOWNLOAD, MANUAL_SOURCE_SELECTION, ARCHIVE_ORG_ONLY, DIRECT_URL_ONLY }
enum class DuplicatePolicy { SKIP_EXISTING, KEEP_BOTH_MANAGED }
enum class ArtworkQualityPreference { HIGH_RES_600, STANDARD_300, NONE }
enum class OnlinePlaybackQuality { AUTO, HIGH, DATA_SAVER }
enum class PreferredAudioContainer { ORIGINAL_BEST, MP3, M4A_AAC, OPUS }

interface FsxPreferences {
    val themeMode: Flow<FsxThemeMode>
    suspend fun setThemeMode(mode: FsxThemeMode)

    val playerTheme: Flow<PlayerThemePreference>
    suspend fun setPlayerTheme(theme: PlayerThemePreference)

    val songSortOption: Flow<SortOption>
    val songSortDirection: Flow<SortDirection>
    suspend fun setSongSort(option: SortOption, direction: SortDirection)

    val albumSortOption: Flow<SortOption>
    val albumSortDirection: Flow<SortDirection>
    suspend fun setAlbumSort(option: SortOption, direction: SortDirection)

    val artistSortOption: Flow<SortOption>
    val artistSortDirection: Flow<SortDirection>
    suspend fun setArtistSort(option: SortOption, direction: SortDirection)

    val libraryViewMode: Flow<ViewMode>
    suspend fun setLibraryViewMode(mode: ViewMode)

    val gridColumnCount: Flow<Int>
    suspend fun setGridColumnCount(count: Int)

    val lastShuffleMode: Flow<ShuffleMode>
    suspend fun setShuffleMode(mode: ShuffleMode)

    val lastRepeatMode: Flow<RepeatMode>
    suspend fun setRepeatMode(mode: RepeatMode)

    val gaplessPlayback: Flow<Boolean>
    suspend fun setGaplessPlayback(enabled: Boolean)

    val crossfadeDuration: Flow<Int>
    suspend fun setCrossfadeDuration(seconds: Int)

    val replayGainMode: Flow<ReplayGainMode>
    suspend fun setReplayGainMode(mode: ReplayGainMode)

    val playbackSpeed: Flow<Float>
    suspend fun setPlaybackSpeed(speed: Float)

    val autoFetchLyrics: Flow<Boolean>
    suspend fun setAutoFetchLyrics(enabled: Boolean)

    val preferSyncedLyrics: Flow<Boolean>
    suspend fun setPreferSyncedLyrics(enabled: Boolean)

    val lyricsFontSize: Flow<Float>
    suspend fun setLyricsFontSize(size: Float)

    val scrobblingEnabled: Flow<Boolean>
    suspend fun setScrobblingEnabled(enabled: Boolean)

    val statisticsEnabled: Flow<Boolean>
    suspend fun setStatisticsEnabled(enabled: Boolean)

    val excludedFolders: Flow<Set<String>>
    suspend fun addExcludedFolder(path: String)
    suspend fun removeExcludedFolder(path: String)

    val lastSleepTimerMinutes: Flow<Int>
    suspend fun setLastSleepTimerMinutes(minutes: Int)

    val hasCompletedOnboarding: Flow<Boolean>
    suspend fun setOnboardingCompleted()

    val lowPowerRendering: Flow<Boolean>
    suspend fun setLowPowerRendering(enabled: Boolean)

    val reducedMotion: Flow<Boolean>
    suspend fun setReducedMotion(enabled: Boolean)

    val maxDownloadSizeMb: Flow<Int>
    suspend fun setMaxDownloadSizeMb(limitMb: Int)

    val acquisitionMode: Flow<AcquisitionMode>
    suspend fun setAcquisitionMode(mode: AcquisitionMode)

    val preferredProvider: Flow<String>
    suspend fun setPreferredProvider(providerName: String)

    val disabledProviders: Flow<Set<String>>
    suspend fun setProviderEnabled(providerName: String, enabled: Boolean)

    val jamendoClientId: Flow<String>
    suspend fun setJamendoClientId(clientId: String)

    /** Experimental TypeTube provider opt-in; defaults to false. Credentials live elsewhere. */
    val typeTubeEnabled: Flow<Boolean>
    suspend fun setTypeTubeEnabled(enabled: Boolean)

    val maxConcurrentDownloads: Flow<Int>
    suspend fun setMaxConcurrentDownloads(count: Int)

    val wifiOnlyDownloads: Flow<Boolean>
    suspend fun setWifiOnlyDownloads(wifiOnly: Boolean)

    val autoRetryFailedDownloads: Flow<Boolean>
    suspend fun setAutoRetryFailedDownloads(enabled: Boolean)

    val enableHttpRangeResume: Flow<Boolean>
    suspend fun setEnableHttpRangeResume(enabled: Boolean)

    val storageOrganizationMode: Flow<StorageOrganizationMode>
    suspend fun setStorageOrganizationMode(mode: StorageOrganizationMode)

    val duplicatePolicy: Flow<DuplicatePolicy>
    suspend fun setDuplicatePolicy(policy: DuplicatePolicy)

    val preferredDownloadQuality: Flow<String>
    suspend fun setPreferredDownloadQuality(quality: String)

    val preserveOriginalAudioFormat: Flow<Boolean>
    suspend fun setPreserveOriginalAudioFormat(preserve: Boolean)

    val convertToMp3Enabled: Flow<Boolean>
    suspend fun setConvertToMp3Enabled(enabled: Boolean)

    val mp3BitrateKbps: Flow<Int>
    suspend fun setMp3BitrateKbps(bitrateKbps: Int)

    val autoMetadataEnrichment: Flow<Boolean>
    suspend fun setAutoMetadataEnrichment(enabled: Boolean)

    val embedArtworkAndTags: Flow<Boolean>
    suspend fun setEmbedArtworkAndTags(enabled: Boolean)

    val artworkQualityPreference: Flow<ArtworkQualityPreference>
    suspend fun setArtworkQualityPreference(quality: ArtworkQualityPreference)

    val autoLibrarySync: Flow<Boolean>
    suspend fun setAutoLibrarySync(enabled: Boolean)

    val downloadNotificationsEnabled: Flow<Boolean>
    suspend fun setDownloadNotificationsEnabled(enabled: Boolean)

    val providerFallbackEnabled: Flow<Boolean>
    suspend fun setProviderFallbackEnabled(enabled: Boolean)

    val searchDebounceMs: Flow<Long>
    suspend fun setSearchDebounceMs(ms: Long)

    val onlinePlaybackQuality: Flow<OnlinePlaybackQuality>
    suspend fun setOnlinePlaybackQuality(quality: OnlinePlaybackQuality)

    val wifiOnlyStreaming: Flow<Boolean>
    suspend fun setWifiOnlyStreaming(wifiOnly: Boolean)

    val playbackCacheMaxMb: Flow<Int>
    suspend fun setPlaybackCacheMaxMb(maxMb: Int)

    val preferredAudioContainer: Flow<PreferredAudioContainer>
    suspend fun setPreferredAudioContainer(container: PreferredAudioContainer)

    val lastRuntimeUpdateAtMs: Flow<Long>
    suspend fun setLastRuntimeUpdate(version: String, updatedAtMs: Long)

    val lastRuntimeUpdateVersion: Flow<String>

    suspend fun migrateLegacyAcquisitionPreferences()
}
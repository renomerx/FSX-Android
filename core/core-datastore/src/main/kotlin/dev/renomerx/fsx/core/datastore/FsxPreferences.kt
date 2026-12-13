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

    val spotidownCandidateEnabled: Flow<Boolean>
    suspend fun setSpotidownCandidateEnabled(enabled: Boolean)

    val spotidownGatewayUrl: Flow<String>
    suspend fun setSpotidownGatewayUrl(url: String)

    val spotidownProbePublicSite: Flow<Boolean>
    suspend fun setSpotidownProbePublicSite(enabled: Boolean)

    val preferredProvider: Flow<String>
    suspend fun setPreferredProvider(providerName: String)

    val disabledProviders: Flow<Set<String>>
    suspend fun setProviderEnabled(providerName: String, enabled: Boolean)

    val jamendoClientId: Flow<String>
    suspend fun setJamendoClientId(clientId: String)

    val maxConcurrentDownloads: Flow<Int>
    suspend fun setMaxConcurrentDownloads(count: Int)

    val wifiOnlyDownloads: Flow<Boolean>
    suspend fun setWifiOnlyDownloads(wifiOnly: Boolean)

    val storageOrganizationMode: Flow<StorageOrganizationMode>
    suspend fun setStorageOrganizationMode(mode: StorageOrganizationMode)

    val preferredDownloadQuality: Flow<String>
    suspend fun setPreferredDownloadQuality(quality: String)

    val embedArtworkAndTags: Flow<Boolean>
    suspend fun setEmbedArtworkAndTags(enabled: Boolean)

    val providerFallbackEnabled: Flow<Boolean>
    suspend fun setProviderFallbackEnabled(enabled: Boolean)
}
/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import dev.renomerx.fsx.core.model.FsxThemeMode
import dev.renomerx.fsx.core.model.RepeatMode
import dev.renomerx.fsx.core.model.ShuffleMode
import dev.renomerx.fsx.core.model.SortDirection
import dev.renomerx.fsx.core.model.SortOption
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class FsxPreferencesImpl @Inject constructor(
    private val ds: DataStore<Preferences>,
) : FsxPreferences {

    private object K {
        val THEME        = stringPreferencesKey("theme_mode")
        val PLAYER_THEME = stringPreferencesKey("player_theme")
        val SONG_SORT    = stringPreferencesKey("song_sort")
        val SONG_DIR     = stringPreferencesKey("song_dir")
        val ALBUM_SORT   = stringPreferencesKey("album_sort")
        val ALBUM_DIR    = stringPreferencesKey("album_dir")
        val ARTIST_SORT  = stringPreferencesKey("artist_sort")
        val ARTIST_DIR   = stringPreferencesKey("artist_dir")
        val VIEW_MODE    = stringPreferencesKey("view_mode")
        val GRID_COLS    = intPreferencesKey("grid_cols")
        val SHUFFLE      = stringPreferencesKey("shuffle_mode")
        val REPEAT       = stringPreferencesKey("repeat_mode")
        val GAPLESS      = booleanPreferencesKey("gapless")
        val CROSSFADE    = intPreferencesKey("crossfade")
        val REPLAY_GAIN  = stringPreferencesKey("replay_gain")
        val SPEED        = floatPreferencesKey("speed")
        val AUTO_LYRICS  = booleanPreferencesKey("auto_lyrics")
        val SYNCED       = booleanPreferencesKey("synced_lyrics")
        val LYRICS_SIZE  = floatPreferencesKey("lyrics_size")
        val SCROBBLING   = booleanPreferencesKey("scrobbling")
        val STATS        = booleanPreferencesKey("stats")
        val EXCLUDED     = stringSetPreferencesKey("excluded_folders")
        val SLEEP_TIMER  = intPreferencesKey("sleep_timer")
        val ONBOARDING   = booleanPreferencesKey("onboarding")
        val LOW_POWER    = booleanPreferencesKey("low_power_rendering")
        val REDUCED_MOT  = booleanPreferencesKey("reduced_motion")
        val MAX_DL_MB        = intPreferencesKey("max_download_size_mb")
        val LEGACY_SD_ON     = booleanPreferencesKey("spotidown_candidate_enabled")
        val LEGACY_SD_URL    = stringPreferencesKey("spotidown_gateway_url")
        val LEGACY_SD_PROBE  = booleanPreferencesKey("spotidown_probe_public_site")
        val ACQUISITION_MODE = stringPreferencesKey("acquisition_mode")
        val PREF_PROVIDER    = stringPreferencesKey("preferred_provider")
        val DISABLED_PROV    = stringSetPreferencesKey("disabled_providers")
        val JAMENDO_ID       = stringPreferencesKey("jamendo_client_id")
        val TYPE_TUBE_ENABLED = booleanPreferencesKey("type_tube_enabled")
        val MAX_CONCURRENT   = intPreferencesKey("max_concurrent_downloads")
        val WIFI_ONLY        = booleanPreferencesKey("wifi_only_downloads")
        val AUTO_RETRY       = booleanPreferencesKey("auto_retry_failed_downloads")
        val RANGE_RESUME     = booleanPreferencesKey("enable_http_range_resume")
        val STORAGE_ORG      = stringPreferencesKey("storage_organization_mode")
        val DUP_POLICY       = stringPreferencesKey("duplicate_policy")
        val DL_QUALITY       = stringPreferencesKey("preferred_download_quality")
        val PRESERVE_ORIG    = booleanPreferencesKey("preserve_original_audio_format")
        val CONVERT_MP3      = booleanPreferencesKey("convert_to_mp3_enabled")
        val MP3_BITRATE      = intPreferencesKey("mp3_bitrate_kbps")
        val AUTO_META_ENRICH = booleanPreferencesKey("auto_metadata_enrichment")
        val EMBED_TAGS       = booleanPreferencesKey("embed_artwork_and_tags")
        val ART_QUALITY      = stringPreferencesKey("artwork_quality_preference")
        val AUTO_LIB_SYNC    = booleanPreferencesKey("auto_library_sync")
        val DL_NOTIFS        = booleanPreferencesKey("download_notifications_enabled")
        val FALLBACK_ENABLED = booleanPreferencesKey("provider_fallback_enabled")
        val SEARCH_DEBOUNCE  = longPreferencesKey("search_debounce_ms")
        val ONLINE_QUALITY   = stringPreferencesKey("online_playback_quality")
        val WIFI_STREAMING   = booleanPreferencesKey("wifi_only_streaming")
        val CACHE_MAX_MB     = intPreferencesKey("playback_cache_max_mb")
        val PREF_CONTAINER   = stringPreferencesKey("preferred_audio_container")
        val RUNTIME_UPD_MS   = longPreferencesKey("last_runtime_update_ms")
        val RUNTIME_UPD_VER  = stringPreferencesKey("last_runtime_update_version")
    }

    private inline fun <reified T : Enum<T>> Flow<Preferences>.enumPref(
        key: Preferences.Key<String>,
        default: T,
    ): Flow<T> = map { prefs ->
        prefs[key]?.let { runCatching { enumValueOf<T>(it) }.getOrNull() } ?: default
    }

    override val themeMode = ds.data.enumPref(K.THEME, FsxThemeMode.DARK)
    override suspend fun setThemeMode(m: FsxThemeMode) {
        ds.edit { it[K.THEME] = m.name }
    }

    override val playerTheme = ds.data.enumPref(K.PLAYER_THEME, PlayerThemePreference.DEFAULT)
    override suspend fun setPlayerTheme(t: PlayerThemePreference) {
        ds.edit { it[K.PLAYER_THEME] = t.name }
    }

    override val songSortOption    = ds.data.enumPref(K.SONG_SORT, SortOption.TITLE)
    override val songSortDirection = ds.data.enumPref(K.SONG_DIR, SortDirection.ASCENDING)
    override suspend fun setSongSort(o: SortOption, d: SortDirection) {
        ds.edit { it[K.SONG_SORT] = o.name; it[K.SONG_DIR] = d.name }
    }

    override val albumSortOption    = ds.data.enumPref(K.ALBUM_SORT, SortOption.TITLE)
    override val albumSortDirection = ds.data.enumPref(K.ALBUM_DIR, SortDirection.ASCENDING)
    override suspend fun setAlbumSort(o: SortOption, d: SortDirection) {
        ds.edit { it[K.ALBUM_SORT] = o.name; it[K.ALBUM_DIR] = d.name }
    }

    override val artistSortOption    = ds.data.enumPref(K.ARTIST_SORT, SortOption.TITLE)
    override val artistSortDirection = ds.data.enumPref(K.ARTIST_DIR, SortDirection.ASCENDING)
    override suspend fun setArtistSort(o: SortOption, d: SortDirection) {
        ds.edit { it[K.ARTIST_SORT] = o.name; it[K.ARTIST_DIR] = d.name }
    }

    override val libraryViewMode = ds.data.enumPref(K.VIEW_MODE, ViewMode.LIST)
    override suspend fun setLibraryViewMode(m: ViewMode) {
        ds.edit { it[K.VIEW_MODE] = m.name }
    }

    override val gridColumnCount = ds.data.map { it[K.GRID_COLS] ?: 3 }
    override suspend fun setGridColumnCount(c: Int) {
        ds.edit { it[K.GRID_COLS] = c.coerceIn(2, 6) }
    }

    override val lastShuffleMode = ds.data.enumPref(K.SHUFFLE, ShuffleMode.OFF)
    override suspend fun setShuffleMode(m: ShuffleMode) {
        ds.edit { it[K.SHUFFLE] = m.name }
    }

    override val lastRepeatMode = ds.data.enumPref(K.REPEAT, RepeatMode.OFF)
    override suspend fun setRepeatMode(m: RepeatMode) {
        ds.edit { it[K.REPEAT] = m.name }
    }

    override val gaplessPlayback = ds.data.map { it[K.GAPLESS] ?: true }
    override suspend fun setGaplessPlayback(e: Boolean) {
        ds.edit { it[K.GAPLESS] = e }
    }

    override val crossfadeDuration = ds.data.map { it[K.CROSSFADE] ?: 0 }
    override suspend fun setCrossfadeDuration(s: Int) {
        ds.edit { it[K.CROSSFADE] = s.coerceIn(0, 12) }
    }

    override val replayGainMode = ds.data.enumPref(K.REPLAY_GAIN, ReplayGainMode.OFF)
    override suspend fun setReplayGainMode(m: ReplayGainMode) {
        ds.edit { it[K.REPLAY_GAIN] = m.name }
    }

    override val playbackSpeed = ds.data.map { it[K.SPEED] ?: 1.0f }
    override suspend fun setPlaybackSpeed(s: Float) {
        ds.edit { it[K.SPEED] = s.coerceIn(0.25f, 3f) }
    }

    override val autoFetchLyrics = ds.data.map { it[K.AUTO_LYRICS] ?: true }
    override suspend fun setAutoFetchLyrics(e: Boolean) {
        ds.edit { it[K.AUTO_LYRICS] = e }
    }

    override val preferSyncedLyrics = ds.data.map { it[K.SYNCED] ?: true }
    override suspend fun setPreferSyncedLyrics(e: Boolean) {
        ds.edit { it[K.SYNCED] = e }
    }

    override val lyricsFontSize = ds.data.map { it[K.LYRICS_SIZE] ?: 18f }
    override suspend fun setLyricsFontSize(s: Float) {
        ds.edit { it[K.LYRICS_SIZE] = s.coerceIn(12f, 36f) }
    }

    override val scrobblingEnabled = ds.data.map { it[K.SCROBBLING] ?: false }
    override suspend fun setScrobblingEnabled(e: Boolean) {
        ds.edit { it[K.SCROBBLING] = e }
    }

    override val statisticsEnabled = ds.data.map { it[K.STATS] ?: true }
    override suspend fun setStatisticsEnabled(e: Boolean) {
        ds.edit { it[K.STATS] = e }
    }

    override val excludedFolders = ds.data.map { it[K.EXCLUDED] ?: emptySet() }
    override suspend fun addExcludedFolder(p: String) {
        ds.edit { it[K.EXCLUDED] = (it[K.EXCLUDED] ?: emptySet()) + p }
    }
    override suspend fun removeExcludedFolder(p: String) {
        ds.edit { it[K.EXCLUDED] = (it[K.EXCLUDED] ?: emptySet()) - p }
    }

    override val lastSleepTimerMinutes = ds.data.map { it[K.SLEEP_TIMER] ?: 30 }
    override suspend fun setLastSleepTimerMinutes(m: Int) {
        ds.edit { it[K.SLEEP_TIMER] = m }
    }

    override val hasCompletedOnboarding = ds.data.map { it[K.ONBOARDING] ?: false }
    override suspend fun setOnboardingCompleted() {
        ds.edit { it[K.ONBOARDING] = true }
    }

    override val lowPowerRendering = ds.data.map { it[K.LOW_POWER] ?: false }
    override suspend fun setLowPowerRendering(enabled: Boolean) {
        ds.edit { it[K.LOW_POWER] = enabled }
    }

    override val reducedMotion = ds.data.map { it[K.REDUCED_MOT] ?: false }
    override suspend fun setReducedMotion(enabled: Boolean) {
        ds.edit { it[K.REDUCED_MOT] = enabled }
    }

    override val maxDownloadSizeMb = ds.data.map { it[K.MAX_DL_MB] ?: 150 }
    override suspend fun setMaxDownloadSizeMb(limitMb: Int) {
        ds.edit { it[K.MAX_DL_MB] = limitMb.coerceIn(10, 2048) }
    }

    override val acquisitionMode = ds.data.enumPref(K.ACQUISITION_MODE, AcquisitionMode.FSX_SMART_DOWNLOAD)
    override suspend fun setAcquisitionMode(mode: AcquisitionMode) {
        ds.edit { it[K.ACQUISITION_MODE] = mode.name }
    }

    override val preferredProvider = ds.data.map { prefs ->
        when (val stored = prefs[K.PREF_PROVIDER]) {
            null, "SPOTIDOWN", "ITUNES", "FSX_SMART" -> "FSX_PRECISION"
            else -> stored
        }
    }
    override suspend fun setPreferredProvider(providerName: String) {
        val clean = if (providerName == "SPOTIDOWN" || providerName == "ITUNES") "FSX_PRECISION" else providerName
        ds.edit { it[K.PREF_PROVIDER] = clean }
    }

    override val disabledProviders = ds.data.map { prefs ->
        (prefs[K.DISABLED_PROV] ?: emptySet()) - setOf("SPOTIDOWN", "ITUNES")
    }
    override suspend fun setProviderEnabled(providerName: String, enabled: Boolean) {
        ds.edit { prefs ->
            val current = (prefs[K.DISABLED_PROV] ?: emptySet()) - setOf("SPOTIDOWN", "ITUNES")
            prefs[K.DISABLED_PROV] = if (enabled) current - providerName else current + providerName
        }
    }

    override val jamendoClientId = ds.data.map { it[K.JAMENDO_ID] ?: "" }
    override suspend fun setJamendoClientId(clientId: String) {
        ds.edit { it[K.JAMENDO_ID] = clientId.trim() }
    }

    override val typeTubeEnabled = ds.data.map { it[K.TYPE_TUBE_ENABLED] ?: false }
    override suspend fun setTypeTubeEnabled(enabled: Boolean) {
        ds.edit { it[K.TYPE_TUBE_ENABLED] = enabled }
    }

    override val maxConcurrentDownloads = ds.data.map { it[K.MAX_CONCURRENT] ?: 2 }
    override suspend fun setMaxConcurrentDownloads(count: Int) {
        ds.edit { it[K.MAX_CONCURRENT] = count.coerceIn(1, 4) }
    }

    override val wifiOnlyDownloads = ds.data.map { it[K.WIFI_ONLY] ?: false }
    override suspend fun setWifiOnlyDownloads(wifiOnly: Boolean) {
        ds.edit { it[K.WIFI_ONLY] = wifiOnly }
    }

    override val autoRetryFailedDownloads = ds.data.map { it[K.AUTO_RETRY] ?: true }
    override suspend fun setAutoRetryFailedDownloads(enabled: Boolean) {
        ds.edit { it[K.AUTO_RETRY] = enabled }
    }

    override val enableHttpRangeResume = ds.data.map { it[K.RANGE_RESUME] ?: true }
    override suspend fun setEnableHttpRangeResume(enabled: Boolean) {
        ds.edit { it[K.RANGE_RESUME] = enabled }
    }

    override val storageOrganizationMode = ds.data.enumPref(K.STORAGE_ORG, StorageOrganizationMode.ARTIST_ALBUM)
    override suspend fun setStorageOrganizationMode(mode: StorageOrganizationMode) {
        ds.edit { it[K.STORAGE_ORG] = mode.name }
    }

    override val duplicatePolicy = ds.data.enumPref(K.DUP_POLICY, DuplicatePolicy.SKIP_EXISTING)
    override suspend fun setDuplicatePolicy(policy: DuplicatePolicy) {
        ds.edit { it[K.DUP_POLICY] = policy.name }
    }

    override val preferredDownloadQuality = ds.data.map { it[K.DL_QUALITY] ?: "BEST_AVAILABLE" }
    override suspend fun setPreferredDownloadQuality(quality: String) {
        ds.edit { it[K.DL_QUALITY] = quality }
    }

    override val preserveOriginalAudioFormat = ds.data.map { it[K.PRESERVE_ORIG] ?: true }
    override suspend fun setPreserveOriginalAudioFormat(preserve: Boolean) {
        ds.edit {
            it[K.PRESERVE_ORIG] = preserve
            if (preserve) it[K.CONVERT_MP3] = false
        }
    }

    override val convertToMp3Enabled = ds.data.map { it[K.CONVERT_MP3] ?: false }
    override suspend fun setConvertToMp3Enabled(enabled: Boolean) {
        ds.edit {
            it[K.CONVERT_MP3] = enabled
            if (enabled) it[K.PRESERVE_ORIG] = false
        }
    }

    override val mp3BitrateKbps = ds.data.map { it[K.MP3_BITRATE] ?: 192 }
    override suspend fun setMp3BitrateKbps(bitrateKbps: Int) {
        val valid = when (bitrateKbps) {
            128, 192, 256, 320 -> bitrateKbps
            else -> 192
        }
        ds.edit { it[K.MP3_BITRATE] = valid }
    }

    override val autoMetadataEnrichment = ds.data.map { it[K.AUTO_META_ENRICH] ?: true }
    override suspend fun setAutoMetadataEnrichment(enabled: Boolean) {
        ds.edit { it[K.AUTO_META_ENRICH] = enabled }
    }

    override val embedArtworkAndTags = ds.data.map { it[K.EMBED_TAGS] ?: true }
    override suspend fun setEmbedArtworkAndTags(enabled: Boolean) {
        ds.edit { it[K.EMBED_TAGS] = enabled }
    }

    override val artworkQualityPreference = ds.data.enumPref(K.ART_QUALITY, ArtworkQualityPreference.HIGH_RES_600)
    override suspend fun setArtworkQualityPreference(quality: ArtworkQualityPreference) {
        ds.edit { it[K.ART_QUALITY] = quality.name }
    }

    override val autoLibrarySync = ds.data.map { it[K.AUTO_LIB_SYNC] ?: true }
    override suspend fun setAutoLibrarySync(enabled: Boolean) {
        ds.edit { it[K.AUTO_LIB_SYNC] = enabled }
    }

    override val downloadNotificationsEnabled = ds.data.map { it[K.DL_NOTIFS] ?: true }
    override suspend fun setDownloadNotificationsEnabled(enabled: Boolean) {
        ds.edit { it[K.DL_NOTIFS] = enabled }
    }

    override val providerFallbackEnabled = ds.data.map { it[K.FALLBACK_ENABLED] ?: true }
    override suspend fun setProviderFallbackEnabled(enabled: Boolean) {
        ds.edit { it[K.FALLBACK_ENABLED] = enabled }
    }

    override val searchDebounceMs = ds.data.map { (it[K.SEARCH_DEBOUNCE] ?: 600L).coerceIn(300L, 1200L) }
    override suspend fun setSearchDebounceMs(ms: Long) {
        ds.edit { it[K.SEARCH_DEBOUNCE] = ms.coerceIn(300L, 1200L) }
    }

    override val onlinePlaybackQuality = ds.data.enumPref(K.ONLINE_QUALITY, OnlinePlaybackQuality.AUTO)
    override suspend fun setOnlinePlaybackQuality(quality: OnlinePlaybackQuality) {
        ds.edit { it[K.ONLINE_QUALITY] = quality.name }
    }

    override val wifiOnlyStreaming = ds.data.map { it[K.WIFI_STREAMING] ?: false }
    override suspend fun setWifiOnlyStreaming(wifiOnly: Boolean) {
        ds.edit { it[K.WIFI_STREAMING] = wifiOnly }
    }

    override val playbackCacheMaxMb = ds.data.map { (it[K.CACHE_MAX_MB] ?: 512).coerceIn(128, 2048) }
    override suspend fun setPlaybackCacheMaxMb(maxMb: Int) {
        val valid = when (maxMb) {
            128, 256, 512, 1024, 2048 -> maxMb
            else -> maxMb.coerceIn(128, 2048)
        }
        ds.edit { it[K.CACHE_MAX_MB] = valid }
    }

    override val preferredAudioContainer = ds.data.enumPref(K.PREF_CONTAINER, PreferredAudioContainer.ORIGINAL_BEST)
    override suspend fun setPreferredAudioContainer(container: PreferredAudioContainer) {
        ds.edit {
            it[K.PREF_CONTAINER] = container.name
            when (container) {
                PreferredAudioContainer.ORIGINAL_BEST -> {
                    it[K.PRESERVE_ORIG] = true
                    it[K.CONVERT_MP3] = false
                }
                PreferredAudioContainer.MP3 -> {
                    it[K.PRESERVE_ORIG] = false
                    it[K.CONVERT_MP3] = true
                }
                PreferredAudioContainer.M4A_AAC,
                PreferredAudioContainer.OPUS -> {
                    it[K.PRESERVE_ORIG] = false
                    it[K.CONVERT_MP3] = false
                }
            }
        }
    }

    override val lastRuntimeUpdateAtMs = ds.data.map { it[K.RUNTIME_UPD_MS] ?: 0L }
    override val lastRuntimeUpdateVersion = ds.data.map { it[K.RUNTIME_UPD_VER] ?: "" }
    override suspend fun setLastRuntimeUpdate(version: String, updatedAtMs: Long) {
        ds.edit {
            it[K.RUNTIME_UPD_VER] = version
            it[K.RUNTIME_UPD_MS] = updatedAtMs
        }
    }

    override suspend fun migrateLegacyAcquisitionPreferences() {
        ds.edit { prefs ->
            prefs.remove(K.LEGACY_SD_ON)
            prefs.remove(K.LEGACY_SD_URL)
            prefs.remove(K.LEGACY_SD_PROBE)
            val pref = prefs[K.PREF_PROVIDER]
            if (pref == "SPOTIDOWN" || pref == "ITUNES" || pref == "FSX_SMART") {
                prefs[K.PREF_PROVIDER] = "FSX_PRECISION"
                prefs[K.ACQUISITION_MODE] = AcquisitionMode.FSX_SMART_DOWNLOAD.name
            }
            val disabled = prefs[K.DISABLED_PROV]
            if (disabled != null && ("SPOTIDOWN" in disabled || "ITUNES" in disabled)) {
                prefs[K.DISABLED_PROV] = disabled - setOf("SPOTIDOWN", "ITUNES")
            }
        }
    }
}
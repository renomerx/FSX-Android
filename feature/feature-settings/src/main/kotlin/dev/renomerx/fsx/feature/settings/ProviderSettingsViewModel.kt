/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.renomerx.fsx.core.datastore.AcquisitionMode
import dev.renomerx.fsx.core.datastore.ArtworkQualityPreference
import dev.renomerx.fsx.core.datastore.DuplicatePolicy
import dev.renomerx.fsx.core.datastore.FsxPreferences
import dev.renomerx.fsx.core.datastore.StorageOrganizationMode
import dev.renomerx.fsx.core.provider.EngineDiagnosticSnapshot
import dev.renomerx.fsx.core.provider.FsxPrecisionMusicEngine
import dev.renomerx.fsx.core.provider.ProviderRegistry
import dev.renomerx.fsx.core.provider.ProviderStatusEntry
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.scanner.metadata.AudioProcessingCapabilities
import dev.renomerx.fsx.core.scanner.metadata.AudioProcessingEngine
import dev.renomerx.fsx.core.scanner.storage.FsxStorageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class ProviderSettingsUiState(
    val acquisitionMode: AcquisitionMode = AcquisitionMode.FSX_SMART_DOWNLOAD,
    val preferredProvider: ProviderType = ProviderType.FSX_PRECISION,
    val jamendoClientId: String = "",
    val maxConcurrentDownloads: Int = 2,
    val wifiOnlyDownloads: Boolean = false,
    val autoRetryFailedDownloads: Boolean = true,
    val enableHttpRangeResume: Boolean = true,
    val storageOrganizationMode: StorageOrganizationMode = StorageOrganizationMode.ARTIST_ALBUM,
    val duplicatePolicy: DuplicatePolicy = DuplicatePolicy.SKIP_EXISTING,
    val preferredQuality: String = "BEST_AVAILABLE",
    val preserveOriginalAudioFormat: Boolean = true,
    val convertToMp3Enabled: Boolean = false,
    val mp3BitrateKbps: Int = 192,
    val maxDownloadSizeMb: Int = 150,
    val autoMetadataEnrichment: Boolean = true,
    val embedArtworkAndTags: Boolean = true,
    val artworkQualityPreference: ArtworkQualityPreference = ArtworkQualityPreference.HIGH_RES_600,
    val autoLibrarySync: Boolean = true,
    val downloadNotificationsEnabled: Boolean = true,
    val fallbackEnabled: Boolean = true,
    val searchDebounceMs: Long = 600L,
    val providerStatuses: List<ProviderStatusEntry> = emptyList(),
    val diagnostics: EngineDiagnosticSnapshot? = null,
    val audioProcessingCaps: AudioProcessingCapabilities = AudioProcessingEngine.capabilities,
    val storageInfo: FsxStorageManager.StorageInfo? = null,
    val isRefreshing: Boolean = false,
    val statusBanner: String? = null,
    val errorBanner: String? = null,
)

@HiltViewModel
class ProviderSettingsViewModel @Inject constructor(
    private val preferences: FsxPreferences,
    private val providerRegistry: ProviderRegistry,
    private val precisionEngine: FsxPrecisionMusicEngine,
    private val storageManager: FsxStorageManager,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ProviderSettingsUiState())
    val uiState: StateFlow<ProviderSettingsUiState> = _uiState.asStateFlow()

    init {
        observePreferences()
        refreshProvidersAndStorage()
    }

    private fun observePreferences() {
        val coreFlow = combine(
            preferences.acquisitionMode,
            preferences.preferredProvider,
            preferences.jamendoClientId,
            preferences.maxConcurrentDownloads,
            preferences.wifiOnlyDownloads,
        ) { mode, prefName, jamId, maxConc, wifi ->
            CorePrefs(mode, prefName, jamId, maxConc, wifi)
        }

        val transferFlow = combine(
            preferences.autoRetryFailedDownloads,
            preferences.enableHttpRangeResume,
            preferences.storageOrganizationMode,
            preferences.duplicatePolicy,
            preferences.maxDownloadSizeMb,
        ) { retry, resume, orgMode, dup, maxMb ->
            TransferPrefs(retry, resume, orgMode, dup, maxMb)
        }

        val processingFlow = combine(
            preferences.preferredDownloadQuality,
            preferences.preserveOriginalAudioFormat,
            preferences.convertToMp3Enabled,
            preferences.mp3BitrateKbps,
            preferences.searchDebounceMs,
        ) { quality, preserveOrig, convMp3, bitrate, debounce ->
            ProcessingPrefs(quality, preserveOrig, convMp3, bitrate, debounce)
        }

        val metadataSyncFlow = combine(
            preferences.autoMetadataEnrichment,
            preferences.embedArtworkAndTags,
            preferences.artworkQualityPreference,
            preferences.autoLibrarySync,
            preferences.downloadNotificationsEnabled,
        ) { enrich, embed, artQual, libSync, notifs ->
            MetadataSyncPrefs(enrich, embed, artQual, libSync, notifs)
        }

        viewModelScope.launch {
            combine(
                coreFlow,
                transferFlow,
                processingFlow,
                metadataSyncFlow,
                preferences.providerFallbackEnabled,
            ) { core, xfer, proc, meta, fallback ->
                val prefType = ProviderType.fromStoredName(core.preferredName)
                _uiState.value.copy(
                    acquisitionMode = core.mode,
                    preferredProvider = prefType,
                    jamendoClientId = core.jamendoId,
                    maxConcurrentDownloads = core.maxConc,
                    wifiOnlyDownloads = core.wifiOnly,
                    autoRetryFailedDownloads = xfer.autoRetry,
                    enableHttpRangeResume = xfer.rangeResume,
                    storageOrganizationMode = xfer.orgMode,
                    duplicatePolicy = xfer.dupPolicy,
                    maxDownloadSizeMb = xfer.maxSizeMb,
                    preferredQuality = proc.quality,
                    preserveOriginalAudioFormat = proc.preserveOrig,
                    convertToMp3Enabled = proc.convertMp3,
                    mp3BitrateKbps = proc.mp3BitrateKbps,
                    searchDebounceMs = proc.debounceMs,
                    autoMetadataEnrichment = meta.autoEnrich,
                    embedArtworkAndTags = meta.embedTags,
                    artworkQualityPreference = meta.artQual,
                    autoLibrarySync = meta.autoLibSync,
                    downloadNotificationsEnabled = meta.notifications,
                    fallbackEnabled = fallback,
                )
            }.collect { updated ->
                _uiState.value = updated
            }
        }
    }

    fun refreshProvidersAndStorage() {
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshing = true) }
            val (diag, info) = withContext(Dispatchers.IO) {
                precisionEngine.diagnosticSnapshot() to storageManager.getStorageInfo()
            }
            _uiState.update {
                it.copy(
                    providerStatuses = diag.activeAudioProviders,
                    diagnostics = diag,
                    storageInfo = info,
                    isRefreshing = false,
                )
            }
        }
    }

    fun setAcquisitionMode(mode: AcquisitionMode) {
        viewModelScope.launch {
            preferences.setAcquisitionMode(mode)
            val mappedProvider = when (mode) {
                AcquisitionMode.FSX_SMART_DOWNLOAD,
                AcquisitionMode.MANUAL_SOURCE_SELECTION -> ProviderType.FSX_PRECISION
                AcquisitionMode.ARCHIVE_ORG_ONLY -> ProviderType.ARCHIVE_ORG
                AcquisitionMode.DIRECT_URL_ONLY -> ProviderType.DIRECT_URL
            }
            preferences.setPreferredProvider(mappedProvider.name)
            providerRegistry.setPreferredProvider(mappedProvider)
            refreshProvidersAndStorage()
        }
    }

    fun setProviderEnabled(provider: ProviderType, enabled: Boolean) {
        viewModelScope.launch {
            preferences.setProviderEnabled(provider.name, enabled)
            providerRegistry.setProviderEnabled(provider, enabled)
            refreshProvidersAndStorage()
        }
    }

    fun saveJamendoClientId(clientId: String) {
        viewModelScope.launch {
            preferences.setJamendoClientId(clientId.trim())
            providerRegistry.reportSuccess(ProviderType.JAMENDO)
            refreshProvidersAndStorage()
            _uiState.update { it.copy(statusBanner = "Updated Jamendo client_id", errorBanner = null) }
        }
    }

    fun setPreserveOriginalAudioFormat(preserve: Boolean) {
        viewModelScope.launch { preferences.setPreserveOriginalAudioFormat(preserve) }
    }

    fun setConvertToMp3Enabled(enabled: Boolean) {
        viewModelScope.launch { preferences.setConvertToMp3Enabled(enabled) }
    }

    fun setMp3BitrateKbps(bitrate: Int) {
        viewModelScope.launch { preferences.setMp3BitrateKbps(bitrate) }
    }

    fun setMaxConcurrentDownloads(count: Int) {
        viewModelScope.launch { preferences.setMaxConcurrentDownloads(count) }
    }

    fun setWifiOnlyDownloads(wifiOnly: Boolean) {
        viewModelScope.launch { preferences.setWifiOnlyDownloads(wifiOnly) }
    }

    fun setAutoRetryFailedDownloads(enabled: Boolean) {
        viewModelScope.launch { preferences.setAutoRetryFailedDownloads(enabled) }
    }

    fun setEnableHttpRangeResume(enabled: Boolean) {
        viewModelScope.launch { preferences.setEnableHttpRangeResume(enabled) }
    }

    fun setStorageOrganizationMode(mode: StorageOrganizationMode) {
        viewModelScope.launch { preferences.setStorageOrganizationMode(mode) }
    }

    fun setDuplicatePolicy(policy: DuplicatePolicy) {
        viewModelScope.launch { preferences.setDuplicatePolicy(policy) }
    }

    fun setPreferredQuality(quality: String) {
        viewModelScope.launch { preferences.setPreferredDownloadQuality(quality) }
    }

    fun setMaxDownloadSizeMb(limitMb: Int) {
        viewModelScope.launch { preferences.setMaxDownloadSizeMb(limitMb) }
    }

    fun setAutoMetadataEnrichment(enabled: Boolean) {
        viewModelScope.launch { preferences.setAutoMetadataEnrichment(enabled) }
    }

    fun setEmbedArtworkAndTags(enabled: Boolean) {
        viewModelScope.launch { preferences.setEmbedArtworkAndTags(enabled) }
    }

    fun setArtworkQualityPreference(quality: ArtworkQualityPreference) {
        viewModelScope.launch { preferences.setArtworkQualityPreference(quality) }
    }

    fun setAutoLibrarySync(enabled: Boolean) {
        viewModelScope.launch { preferences.setAutoLibrarySync(enabled) }
    }

    fun setDownloadNotificationsEnabled(enabled: Boolean) {
        viewModelScope.launch { preferences.setDownloadNotificationsEnabled(enabled) }
    }

    fun setFallbackEnabled(enabled: Boolean) {
        viewModelScope.launch { preferences.setProviderFallbackEnabled(enabled) }
    }

    fun setSearchDebounceMs(ms: Long) {
        viewModelScope.launch { preferences.setSearchDebounceMs(ms) }
    }

    fun dismissBanners() {
        _uiState.update { it.copy(statusBanner = null, errorBanner = null) }
    }

    private data class CorePrefs(
        val mode: AcquisitionMode,
        val preferredName: String,
        val jamendoId: String,
        val maxConc: Int,
        val wifiOnly: Boolean,
    )

    private data class TransferPrefs(
        val autoRetry: Boolean,
        val rangeResume: Boolean,
        val orgMode: StorageOrganizationMode,
        val dupPolicy: DuplicatePolicy,
        val maxSizeMb: Int,
    )

    private data class ProcessingPrefs(
        val quality: String,
        val preserveOrig: Boolean,
        val convertMp3: Boolean,
        val mp3BitrateKbps: Int,
        val debounceMs: Long,
    )

    private data class MetadataSyncPrefs(
        val autoEnrich: Boolean,
        val embedTags: Boolean,
        val artQual: ArtworkQualityPreference,
        val autoLibSync: Boolean,
        val notifications: Boolean,
    )
}

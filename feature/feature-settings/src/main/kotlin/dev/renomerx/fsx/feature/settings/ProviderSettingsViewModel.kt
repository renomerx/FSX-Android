/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.datastore.AcquisitionMode
import dev.renomerx.fsx.core.datastore.ArtworkQualityPreference
import dev.renomerx.fsx.core.datastore.DuplicatePolicy
import dev.renomerx.fsx.core.datastore.FsxPreferences
import dev.renomerx.fsx.core.datastore.OnlinePlaybackQuality
import dev.renomerx.fsx.core.datastore.PreferredAudioContainer
import dev.renomerx.fsx.core.datastore.StorageOrganizationMode
import dev.renomerx.fsx.core.media.cache.PlaybackCacheManager
import dev.renomerx.fsx.core.provider.EngineDiagnosticSnapshot
import dev.renomerx.fsx.core.provider.ExtractionRuntimeDiagnostics
import dev.renomerx.fsx.core.provider.FsxPrecisionMusicEngine
import dev.renomerx.fsx.core.provider.PermittedExtractionAdapter
import dev.renomerx.fsx.core.provider.ProviderRegistry
import dev.renomerx.fsx.core.provider.ProviderStatusEntry
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.provider.RuntimeInitState
import dev.renomerx.fsx.core.scanner.metadata.AudioProcessingCapabilities
import dev.renomerx.fsx.core.scanner.metadata.AudioProcessingEngine
import dev.renomerx.fsx.core.scanner.storage.FsxStorageManager
import dev.renomerx.fsx.provider.typetube.TypeTubeAccountUiState
import dev.renomerx.fsx.provider.typetube.TypeTubeApiResult
import dev.renomerx.fsx.provider.typetube.TypeTubeCredentialStore
import dev.renomerx.fsx.provider.typetube.TypeTubeProvider
import dev.renomerx.fsx.provider.typetube.TypeTubeRedactor
import kotlinx.coroutines.CancellationException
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
    val typeTubeEnabled: Boolean = false,
    val typeTubeAccount: TypeTubeAccountUiState = TypeTubeAccountUiState(),
    val maxConcurrentDownloads: Int = 2,
    val wifiOnlyDownloads: Boolean = false,
    val autoRetryFailedDownloads: Boolean = true,
    val enableHttpRangeResume: Boolean = true,
    val storageOrganizationMode: StorageOrganizationMode = StorageOrganizationMode.ARTIST_ALBUM,
    val duplicatePolicy: DuplicatePolicy = DuplicatePolicy.SKIP_EXISTING,
    val preferredQuality: String = "BEST_AVAILABLE",
    val preferredAudioContainer: PreferredAudioContainer = PreferredAudioContainer.ORIGINAL_BEST,
    val preserveOriginalAudioFormat: Boolean = true,
    val convertToMp3Enabled: Boolean = false,
    val mp3BitrateKbps: Int = 192,
    val maxDownloadSizeMb: Int = 150,
    val onlinePlaybackQuality: OnlinePlaybackQuality = OnlinePlaybackQuality.AUTO,
    val wifiOnlyStreaming: Boolean = false,
    val playbackCacheMaxMb: Int = 512,
    val cacheUsageBytes: Long = 0L,
    val autoMetadataEnrichment: Boolean = true,
    val embedArtworkAndTags: Boolean = true,
    val artworkQualityPreference: ArtworkQualityPreference = ArtworkQualityPreference.HIGH_RES_600,
    val autoLibrarySync: Boolean = true,
    val downloadNotificationsEnabled: Boolean = true,
    val fallbackEnabled: Boolean = true,
    val searchDebounceMs: Long = 600L,
    val providerStatuses: List<ProviderStatusEntry> = emptyList(),
    val diagnostics: EngineDiagnosticSnapshot? = null,
    val runtimeDiagnostics: ExtractionRuntimeDiagnostics = ExtractionRuntimeDiagnostics(RuntimeInitState.UNINITIALIZED),
    val isUpdatingRuntime: Boolean = false,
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
    private val extractionAdapter: PermittedExtractionAdapter,
    private val playbackCacheManager: PlaybackCacheManager,
    private val typeTubeCredentialStore: TypeTubeCredentialStore,
    private val typeTubeProvider: TypeTubeProvider,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ProviderSettingsUiState())
    val uiState: StateFlow<ProviderSettingsUiState> = _uiState.asStateFlow()

    init {
        observePreferences()
        observeRuntimeAndCache()
        observeTypeTubeSettings()
        refreshProvidersAndStorage()
    }

    private fun observeTypeTubeSettings() {
        viewModelScope.launch {
            preferences.typeTubeEnabled.collect { enabled ->
                typeTubeProvider.setFeatureEnabled(enabled)
                val configured = typeTubeCredentialStore.hasCredentialHint()
                _uiState.update {
                    it.copy(
                        typeTubeEnabled = enabled,
                        typeTubeAccount = it.typeTubeAccount.copy(
                            isConfigured = configured,
                            connectionLabel = if (configured) "Key saved" else "Not configured",
                        ),
                    )
                }
                refreshProvidersAndStorage()
            }
        }
        viewModelScope.launch {
            typeTubeProvider.playbackDiagnostics.collect { diagnostics ->
                _uiState.update { it.copy(typeTubeAccount = it.typeTubeAccount.copy(playbackDiagnostics = diagnostics)) }
            }
        }
        viewModelScope.launch {
            val budget = try {
                typeTubeProvider.localBudgetSnapshot()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (budget != null) {
                _uiState.update {
                    it.copy(typeTubeAccount = it.typeTubeAccount.copy(
                        minuteLimit = budget.minuteLimit,
                        minuteRemaining = budget.minuteRemaining,
                        minuteResetAfterSeconds = budget.minuteResetAfterSeconds,
                        dailyLimit = budget.dailyLimit,
                        localDailyRemaining = budget.dailyRemaining,
                    ))
                }
            }
        }
    }

    private fun observeRuntimeAndCache() {
        viewModelScope.launch {
            extractionAdapter.observeRuntimeState().collect { rt ->
                _uiState.update { it.copy(runtimeDiagnostics = rt) }
            }
        }
        viewModelScope.launch {
            playbackCacheManager.cacheUsageBytes.collect { bytes ->
                _uiState.update { it.copy(cacheUsageBytes = bytes) }
            }
        }
        viewModelScope.launch {
            combine(
                preferences.onlinePlaybackQuality,
                preferences.wifiOnlyStreaming,
                preferences.playbackCacheMaxMb,
                preferences.preferredAudioContainer,
            ) { onlineQ, wifiStream, cacheMaxMb, container ->
                OnlineMediaPrefs(onlineQ, wifiStream, cacheMaxMb, container)
            }.collect { p ->
                _uiState.update {
                    it.copy(
                        onlinePlaybackQuality = p.quality,
                        wifiOnlyStreaming = p.wifiOnly,
                        playbackCacheMaxMb = p.cacheMaxMb,
                        preferredAudioContainer = p.container,
                    )
                }
            }
        }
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
                playbackCacheManager.refreshCacheUsage()
                precisionEngine.diagnosticSnapshot() to storageManager.getStorageInfo()
            }
            _uiState.update {
                it.copy(
                    providerStatuses = diag.activeAudioProviders,
                    diagnostics = diag,
                    runtimeDiagnostics = extractionAdapter.runtimeDiagnostics(),
                    cacheUsageBytes = playbackCacheManager.cacheUsageBytes.value,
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

    fun setTypeTubeEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setTypeTubeEnabled(enabled)
            typeTubeProvider.setFeatureEnabled(enabled)
            _uiState.update {
                it.copy(
                    typeTubeEnabled = enabled,
                    statusBanner = if (enabled) {
                        "TypeTube experimental discovery and direct-URL downloads enabled. Requests use the conservative local budget."
                    } else {
                        "TypeTube discovery disabled. Existing local music and other providers are unchanged."
                    },
                    errorBanner = null,
                )
            }
            refreshProvidersAndStorage()
        }
    }

    fun saveTypeTubeApiKey(rawKey: String) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { typeTubeCredentialStore.saveByokApiKey(rawKey) }
                _uiState.update {
                    it.copy(
                        typeTubeAccount = it.typeTubeAccount.copy(
                            isConfigured = true,
                            isValidating = false,
                            connectionLabel = "Key saved · not yet verified",
                            message = "Encrypted locally; no network request was made.",
                        ),
                        statusBanner = "TypeTube API key saved in Android Keystore-backed no-backup storage.",
                        errorBanner = null,
                    )
                }
                refreshProvidersAndStorage()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.update {
                    it.copy(
                        typeTubeAccount = it.typeTubeAccount.copy(isValidating = false),
                        errorBanner = "TypeTube key could not be saved securely. Check the key text and device storage.",
                    )
                }
            }
        }
    }

    fun removeTypeTubeApiKey() {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { typeTubeCredentialStore.removeCredential() }
                _uiState.update {
                    it.copy(
                        typeTubeAccount = TypeTubeAccountUiState(),
                        statusBanner = "Removed the encrypted TypeTube API key.",
                        errorBanner = null,
                    )
                }
                refreshProvidersAndStorage()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.update { it.copy(errorBanner = "The saved TypeTube key could not be removed securely.") }
            }
        }
    }

    fun testTypeTubeConnection() {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    typeTubeAccount = it.typeTubeAccount.copy(isValidating = true, message = null),
                    errorBanner = null,
                )
            }
            when (val result = typeTubeProvider.probeQuota()) {
                is TypeTubeApiResult.Success -> {
                    val account = result.value
                    val budget = account.localBudget
                    _uiState.update {
                        it.copy(
                            typeTubeAccount = it.typeTubeAccount.copy(
                                isConfigured = true,
                                isValidating = false,
                                connectionLabel = "Connected · ${account.tier ?: account.plan ?: "account verified"}",
                                message = "TypeTube REST quota check succeeded. Server daily-quota fields remain unmapped; figures below are FSX local estimates.",
                                tier = account.tier,
                                plan = account.plan,
                                accountStatus = account.status,
                                scopes = account.scopes,
                                minuteLimit = budget?.minuteLimit ?: it.typeTubeAccount.minuteLimit,
                                minuteRemaining = budget?.minuteRemaining ?: it.typeTubeAccount.minuteRemaining,
                                minuteResetAfterSeconds = budget?.minuteResetAfterSeconds,
                                dailyLimit = budget?.dailyLimit ?: it.typeTubeAccount.dailyLimit,
                                localDailyRemaining = budget?.dailyRemaining ?: it.typeTubeAccount.localDailyRemaining,
                            ),
                            statusBanner = "TypeTube key accepted for the quota route; account quota fields are not inferred.",
                            errorBanner = null,
                        )
                    }
                }
                is TypeTubeApiResult.Failure -> {
                    val safeMessage = TypeTubeRedactor.redact(result.error.message)
                    _uiState.update {
                        it.copy(
                            typeTubeAccount = it.typeTubeAccount.copy(
                                isConfigured = typeTubeCredentialStore.hasCredentialHint(),
                                isValidating = false,
                                connectionLabel = result.error.kind.name.replace('_', ' ').lowercase().replaceFirstChar { it.uppercase() },
                                message = safeMessage,
                            ),
                            errorBanner = safeMessage,
                        )
                    }
                }
            }
            refreshProvidersAndStorage()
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

    fun setPreferredAudioContainer(container: PreferredAudioContainer) {
        viewModelScope.launch { preferences.setPreferredAudioContainer(container) }
    }

    fun setOnlinePlaybackQuality(quality: OnlinePlaybackQuality) {
        viewModelScope.launch { preferences.setOnlinePlaybackQuality(quality) }
    }

    fun setWifiOnlyStreaming(wifiOnly: Boolean) {
        viewModelScope.launch { preferences.setWifiOnlyStreaming(wifiOnly) }
    }

    fun setPlaybackCacheMaxMb(maxMb: Int) {
        viewModelScope.launch { preferences.setPlaybackCacheMaxMb(maxMb) }
    }

    fun clearPlaybackCache() {
        viewModelScope.launch(Dispatchers.IO) {
            val freed = playbackCacheManager.clearCache()
            val mb = freed / (1024L * 1024L)
            _uiState.update {
                it.copy(
                    cacheUsageBytes = playbackCacheManager.cacheUsageBytes.value,
                    statusBanner = "Cleared playback cache (${mb} MB freed). Saved offline songs are untouched.",
                    errorBanner = null,
                )
            }
        }
    }

    fun reinitializeExtractionRuntime() {
        viewModelScope.launch {
            _uiState.update { it.copy(isUpdatingRuntime = true, statusBanner = null, errorBanner = null) }
            val rt = withContext(Dispatchers.IO) { extractionAdapter.ensureInitialized() }
            refreshProvidersAndStorage()
            _uiState.update {
                it.copy(
                    isUpdatingRuntime = false,
                    runtimeDiagnostics = rt,
                    statusBanner = if (rt.initState.canAttemptExtraction) rt.statusMessage else null,
                    errorBanner = if (!rt.initState.canAttemptExtraction) rt.statusMessage else null,
                )
            }
        }
    }

    fun runRuntimeDiagnostics(includeNetworkProbe: Boolean = true) {
        viewModelScope.launch {
            _uiState.update { it.copy(isUpdatingRuntime = true, statusBanner = null, errorBanner = null) }
            val rt = withContext(Dispatchers.IO) {
                extractionAdapter.runDiagnostics(includeNetworkProbe = includeNetworkProbe)
            }
            refreshProvidersAndStorage()
            _uiState.update {
                it.copy(
                    isUpdatingRuntime = false,
                    runtimeDiagnostics = rt,
                    statusBanner = if (rt.healthState == dev.renomerx.fsx.core.provider.RuntimeHealthState.OPERATIONAL) {
                        rt.statusMessage
                    } else null,
                    errorBanner = if (rt.healthState == dev.renomerx.fsx.core.provider.RuntimeHealthState.FAILED ||
                        rt.healthState == dev.renomerx.fsx.core.provider.RuntimeHealthState.DEGRADED
                    ) rt.statusMessage else null,
                )
            }
        }
    }

    fun runFullEndToEndDiagnostics() {
        viewModelScope.launch {
            _uiState.update { it.copy(isUpdatingRuntime = true, statusBanner = null, errorBanner = null) }
            val rt = withContext(Dispatchers.IO) {
                extractionAdapter.runFullEndToEndDiagnostics()
            }
            refreshProvidersAndStorage()
            _uiState.update {
                it.copy(
                    isUpdatingRuntime = false,
                    runtimeDiagnostics = rt,
                    statusBanner = if (rt.healthState == dev.renomerx.fsx.core.provider.RuntimeHealthState.OPERATIONAL) {
                        rt.statusMessage
                    } else null,
                    errorBanner = if (rt.healthState == dev.renomerx.fsx.core.provider.RuntimeHealthState.FAILED ||
                        rt.healthState == dev.renomerx.fsx.core.provider.RuntimeHealthState.DEGRADED
                    ) rt.statusMessage else null,
                )
            }
        }
    }

    fun updateExtractionRuntime() {
        viewModelScope.launch {
            _uiState.update { it.copy(isUpdatingRuntime = true, statusBanner = null, errorBanner = null) }
            val res = withContext(Dispatchers.IO) { extractionAdapter.updateRuntime() }
            refreshProvidersAndStorage()
            _uiState.update {
                when (res) {
                    is FsxResult.Success -> it.copy(isUpdatingRuntime = false, statusBanner = res.data, errorBanner = null)
                    is FsxResult.Error -> it.copy(isUpdatingRuntime = false, errorBanner = res.userMessage())
                    is FsxResult.Loading -> it.copy(isUpdatingRuntime = false)
                }
            }
        }
    }

    fun rollbackExtractionRuntime() {
        viewModelScope.launch {
            _uiState.update { it.copy(isUpdatingRuntime = true, statusBanner = null, errorBanner = null) }
            val res = withContext(Dispatchers.IO) { extractionAdapter.rollbackRuntime() }
            refreshProvidersAndStorage()
            _uiState.update {
                when (res) {
                    is FsxResult.Success -> it.copy(isUpdatingRuntime = false, statusBanner = res.data, errorBanner = null)
                    is FsxResult.Error -> it.copy(isUpdatingRuntime = false, errorBanner = res.userMessage())
                    is FsxResult.Loading -> it.copy(isUpdatingRuntime = false)
                }
            }
        }
    }

    fun exportSanitizedDiagnosticsReport(): String {
        val report = extractionAdapter.exportSanitizedDiagnosticsReport()
        _uiState.update {
            it.copy(statusBanner = "Sanitized diagnostics report copied to clipboard.", errorBanner = null)
        }
        return report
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

    private data class OnlineMediaPrefs(
        val quality: OnlinePlaybackQuality,
        val wifiOnly: Boolean,
        val cacheMaxMb: Int,
        val container: PreferredAudioContainer,
    )
}

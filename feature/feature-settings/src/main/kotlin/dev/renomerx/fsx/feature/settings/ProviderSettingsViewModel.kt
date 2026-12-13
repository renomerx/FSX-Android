/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.renomerx.fsx.core.datastore.FsxPreferences
import dev.renomerx.fsx.core.datastore.StorageOrganizationMode
import dev.renomerx.fsx.core.provider.ProviderRegistry
import dev.renomerx.fsx.core.provider.ProviderStatusEntry
import dev.renomerx.fsx.core.provider.ProviderType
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
    val providerStatuses: List<ProviderStatusEntry> = emptyList(),
    val preferredProvider: ProviderType = ProviderType.SPOTIDOWN,
    val spotidownEnabled: Boolean = false,
    val spotidownGatewayUrl: String = "",
    val spotidownProbePublicSite: Boolean = false,
    val jamendoClientId: String = "",
    val maxConcurrentDownloads: Int = 2,
    val wifiOnlyDownloads: Boolean = false,
    val storageOrganizationMode: StorageOrganizationMode = StorageOrganizationMode.ARTIST_ALBUM,
    val preferredQuality: String = "BEST_AVAILABLE",
    val maxDownloadSizeMb: Int = 150,
    val embedArtworkAndTags: Boolean = true,
    val fallbackEnabled: Boolean = true,
    val storageInfo: FsxStorageManager.StorageInfo? = null,
    val isRefreshing: Boolean = false,
    val statusBanner: String? = null,
    val errorBanner: String? = null,
)

@HiltViewModel
class ProviderSettingsViewModel @Inject constructor(
    private val preferences: FsxPreferences,
    private val providerRegistry: ProviderRegistry,
    private val storageManager: FsxStorageManager,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ProviderSettingsUiState())
    val uiState: StateFlow<ProviderSettingsUiState> = _uiState.asStateFlow()

    init {
        observePreferences()
        refreshProvidersAndStorage()
    }

    private fun observePreferences() {
        viewModelScope.launch {
            combine(
                preferences.preferredProvider,
                preferences.spotidownCandidateEnabled,
                preferences.spotidownGatewayUrl,
                preferences.spotidownProbePublicSite,
                preferences.jamendoClientId,
                preferences.maxConcurrentDownloads,
                preferences.wifiOnlyDownloads,
                preferences.storageOrganizationMode,
                preferences.preferredDownloadQuality,
                preferences.maxDownloadSizeMb,
                preferences.embedArtworkAndTags,
                preferences.providerFallbackEnabled,
            ) { values ->
                val prefType = runCatching { ProviderType.valueOf(values[0] as String) }.getOrNull()
                    ?: ProviderType.SPOTIDOWN
                _uiState.update { st ->
                    st.copy(
                        preferredProvider = prefType,
                        spotidownEnabled = values[1] as Boolean,
                        spotidownGatewayUrl = values[2] as String,
                        spotidownProbePublicSite = values[3] as Boolean,
                        jamendoClientId = values[4] as String,
                        maxConcurrentDownloads = values[5] as Int,
                        wifiOnlyDownloads = values[6] as Boolean,
                        storageOrganizationMode = values[7] as StorageOrganizationMode,
                        preferredQuality = values[8] as String,
                        maxDownloadSizeMb = values[9] as Int,
                        embedArtworkAndTags = values[10] as Boolean,
                        fallbackEnabled = values[11] as Boolean,
                    )
                }
            }.collect {}
        }
    }

    fun refreshProvidersAndStorage() {
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshing = true) }
            val (statuses, info) = withContext(Dispatchers.IO) {
                providerRegistry.statusSnapshot() to storageManager.getStorageInfo()
            }
            _uiState.update {
                it.copy(
                    providerStatuses = statuses,
                    storageInfo = info,
                    isRefreshing = false,
                )
            }
        }
    }

    fun setPreferredProvider(provider: ProviderType) {
        viewModelScope.launch {
            preferences.setPreferredProvider(provider.name)
            providerRegistry.setPreferredProvider(provider)
            refreshProvidersAndStorage()
            _uiState.update { it.copy(statusBanner = "Default provider set to ${provider.name}", errorBanner = null) }
        }
    }

    fun setProviderEnabled(provider: ProviderType, enabled: Boolean) {
        viewModelScope.launch {
            preferences.setProviderEnabled(provider.name, enabled)
            providerRegistry.setProviderEnabled(provider, enabled)
            if (provider == ProviderType.SPOTIDOWN && !enabled) {
                preferences.setSpotidownCandidateEnabled(false)
            }
            refreshProvidersAndStorage()
        }
    }

    fun setSpotidownEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setSpotidownCandidateEnabled(enabled)
            if (enabled) {
                preferences.setProviderEnabled(ProviderType.SPOTIDOWN.name, true)
                providerRegistry.setProviderEnabled(ProviderType.SPOTIDOWN, true)
            }
            refreshProvidersAndStorage()
        }
    }

    fun saveSpotidownGatewayUrl(rawUrl: String) {
        val clean = rawUrl.trim()
        if (clean.isNotEmpty() && !clean.startsWith("https://", ignoreCase = true)) {
            _uiState.update { it.copy(errorBanner = "Gateway URL must start with https://", statusBanner = null) }
            return
        }
        viewModelScope.launch {
            preferences.setSpotidownGatewayUrl(clean)
            if (clean.isNotEmpty()) {
                preferences.setSpotidownCandidateEnabled(true)
                preferences.setProviderEnabled(ProviderType.SPOTIDOWN.name, true)
                providerRegistry.setProviderEnabled(ProviderType.SPOTIDOWN, true)
            }
            refreshProvidersAndStorage()
            _uiState.update {
                it.copy(
                    statusBanner = if (clean.isEmpty()) "Cleared SpotiDown gateway URL" else "Saved SpotiDown gateway URL",
                    errorBanner = null,
                )
            }
        }
    }

    fun setSpotidownProbePublicSite(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setSpotidownProbePublicSite(enabled)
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

    fun setMaxConcurrentDownloads(count: Int) {
        viewModelScope.launch { preferences.setMaxConcurrentDownloads(count) }
    }

    fun setWifiOnlyDownloads(wifiOnly: Boolean) {
        viewModelScope.launch { preferences.setWifiOnlyDownloads(wifiOnly) }
    }

    fun setStorageOrganizationMode(mode: StorageOrganizationMode) {
        viewModelScope.launch { preferences.setStorageOrganizationMode(mode) }
    }

    fun setPreferredQuality(quality: String) {
        viewModelScope.launch { preferences.setPreferredDownloadQuality(quality) }
    }

    fun setMaxDownloadSizeMb(limitMb: Int) {
        viewModelScope.launch { preferences.setMaxDownloadSizeMb(limitMb) }
    }

    fun setEmbedArtworkAndTags(enabled: Boolean) {
        viewModelScope.launch { preferences.setEmbedArtworkAndTags(enabled) }
    }

    fun setFallbackEnabled(enabled: Boolean) {
        viewModelScope.launch { preferences.setProviderFallbackEnabled(enabled) }
    }

    fun dismissBanners() {
        _uiState.update { it.copy(statusBanner = null, errorBanner = null) }
    }
}

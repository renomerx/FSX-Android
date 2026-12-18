/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.renomerx.fsx.core.common.extensions.formatFileSize
import dev.renomerx.fsx.core.datastore.AcquisitionMode
import dev.renomerx.fsx.core.datastore.ArtworkQualityPreference
import dev.renomerx.fsx.core.datastore.DuplicatePolicy
import dev.renomerx.fsx.core.datastore.OnlinePlaybackQuality
import dev.renomerx.fsx.core.datastore.PreferredAudioContainer
import dev.renomerx.fsx.core.datastore.StorageOrganizationMode
import dev.renomerx.fsx.core.provider.ExtractionCapabilityStatus
import dev.renomerx.fsx.core.provider.ProviderAvailability
import dev.renomerx.fsx.core.provider.ProviderCapability
import dev.renomerx.fsx.core.provider.ProviderStatusEntry
import dev.renomerx.fsx.core.provider.RuntimeInitState
import dev.renomerx.fsx.core.ui.theme.FsxColors

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val viewModel: ProviderSettingsViewModel = hiltViewModel()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    var jamendoDraft by remember(uiState.jamendoClientId) {
        mutableStateOf(uiState.jamendoClientId)
    }
    var typeTubeDraft by remember { mutableStateOf("") }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(FsxColors.Black)
            .statusBarsPadding(),
    ) {
        // Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onBack != null) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White)
                    }
                }
                Column(modifier = Modifier.padding(start = 4.dp)) {
                    Text(
                        "Advanced Download Settings",
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                        color = Color.White,
                    )
                    Text(
                        "FSX Precision Music Engine, audio processing & storage",
                        style = MaterialTheme.typography.bodySmall,
                        color = FsxColors.TextTertiary,
                    )
                }
            }
            IconButton(onClick = viewModel::refreshProvidersAndStorage) {
                if (uiState.isRefreshing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = FsxColors.EmeraldAccent,
                    )
                } else {
                    Icon(Icons.Filled.Refresh, "Refresh diagnostics", tint = FsxColors.EmeraldAccent)
                }
            }
        }

        val banner = uiState.errorBanner ?: uiState.statusBanner
        val isErr = uiState.errorBanner != null
        if (banner != null) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (isErr) Color(0xFF3D1A1A) else FsxColors.ElevatedSurface,
                ),
            ) {
                Row(
                    Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        if (isErr) Icons.Filled.Error else Icons.Filled.CheckCircle,
                        null,
                        tint = if (isErr) FsxColors.Error else FsxColors.EmeraldAccent,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        banner,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isErr) FsxColors.Error else FsxColors.TextPrimary,
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 8.dp),
                    )
                    IconButton(onClick = viewModel::dismissBanners, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Filled.Clear, "Dismiss", tint = FsxColors.TextTertiary)
                    }
                }
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 120.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 1. Default Acquisition Mode
            item {
                SettingsCard(title = "FSX Smart Download Mode", icon = Icons.Filled.Tune) {
                    Text(
                        "FSX Precision Music Engine coordinates track identification, catalog metadata, recording matching, permitted audio resolution, tagging, and library sync.",
                        style = MaterialTheme.typography.bodySmall,
                        color = FsxColors.TextSecondary,
                    )
                    Spacer(Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            AcquisitionMode.FSX_SMART_DOWNLOAD to "FSX Smart Download",
                            AcquisitionMode.MANUAL_SOURCE_SELECTION to "Manual Source Choice",
                            AcquisitionMode.ARCHIVE_ORG_ONLY to "Archive.org Only",
                            AcquisitionMode.DIRECT_URL_ONLY to "Direct HTTPS Only",
                        ).forEach { (mode, label) ->
                            FilterChip(
                                selected = uiState.acquisitionMode == mode,
                                onClick = { viewModel.setAcquisitionMode(mode) },
                                label = { Text(label) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = FsxColors.EmeraldAccent,
                                    selectedLabelColor = FsxColors.Black,
                                    containerColor = FsxColors.CardSurface,
                                    labelColor = FsxColors.TextSecondary,
                                ),
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    SettingSwitchRow(
                        title = "Automatic permitted-source fallback",
                        subtitle = "Check alternative open-access sources when primary source lacks audio",
                        checked = uiState.fallbackEnabled,
                        onCheckedChange = viewModel::setFallbackEnabled,
                    )
                }
            }

            // 2. Audio Processing & Format Preferences
            item {
                SettingsCard(title = "Audio Processing & Output Format", icon = Icons.Filled.AudioFile) {
                    Text(
                        uiState.audioProcessingCaps.losslessPreservationNote,
                        style = MaterialTheme.typography.bodySmall,
                        color = FsxColors.TextSecondary,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text("Preferred Output Container", style = MaterialTheme.typography.labelLarge, color = Color.White)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            PreferredAudioContainer.ORIGINAL_BEST to "Original Stream",
                            PreferredAudioContainer.MP3 to "Convert to MP3",
                            PreferredAudioContainer.M4A_AAC to "M4A (AAC)",
                            PreferredAudioContainer.OPUS to "Opus",
                        ).forEach { (container, label) ->
                            FilterChip(
                                selected = uiState.preferredAudioContainer == container,
                                onClick = { viewModel.setPreferredAudioContainer(container) },
                                label = { Text(label) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = FsxColors.EmeraldAccent,
                                    selectedLabelColor = FsxColors.Black,
                                    containerColor = FsxColors.CardSurface,
                                    labelColor = FsxColors.TextSecondary,
                                ),
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    SettingSwitchRow(
                        title = "Preserve original audio format",
                        subtitle = "Keep source FLAC, M4A, AAC, OGG, Opus, or MP3 streams untouched (recommended)",
                        checked = uiState.preserveOriginalAudioFormat,
                        onCheckedChange = viewModel::setPreserveOriginalAudioFormat,
                    )
                    if (uiState.audioProcessingCaps.mp3ConversionSupported) {
                        SettingSwitchRow(
                            title = "Convert WAV/non-MP3 audio to MP3",
                            subtitle = "Uses ${uiState.audioProcessingCaps.encoderEngineName}; never upscales lower-bitrate MP3s",
                            checked = uiState.convertToMp3Enabled,
                            onCheckedChange = viewModel::setConvertToMp3Enabled,
                        )
                    }
                    if (uiState.convertToMp3Enabled && uiState.audioProcessingCaps.supportedMp3BitratesKbps.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text("MP3 Output Bitrate (CBR)", style = MaterialTheme.typography.labelLarge, color = Color.White)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            uiState.audioProcessingCaps.supportedMp3BitratesKbps.forEach { kbps ->
                                FilterChip(
                                    selected = uiState.mp3BitrateKbps == kbps,
                                    onClick = { viewModel.setMp3BitrateKbps(kbps) },
                                    label = { Text("$kbps kbps") },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = FsxColors.EmeraldAccent,
                                        selectedLabelColor = FsxColors.Black,
                                        containerColor = FsxColors.CardSurface,
                                        labelColor = FsxColors.TextSecondary,
                                    ),
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("Source Quality Preference (when source offers variants)", style = MaterialTheme.typography.labelLarge, color = Color.White)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("BEST_AVAILABLE" to "Best Available", "LOSSLESS" to "Lossless", "HIGH" to "High", "MEDIUM" to "Medium").forEach { (key, label) ->
                            FilterChip(
                                selected = uiState.preferredQuality == key,
                                onClick = { viewModel.setPreferredQuality(key) },
                                label = { Text(label) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = FsxColors.EmeraldAccent,
                                    selectedLabelColor = FsxColors.Black,
                                    containerColor = FsxColors.CardSurface,
                                    labelColor = FsxColors.TextSecondary,
                                ),
                            )
                        }
                    }
                }
            }

            // 3. Queue, Transfers, Metadata & Storage
            item {
                SettingsCard(title = "Queue, Storage & Metadata", icon = Icons.Filled.Storage) {
                    uiState.storageInfo?.let { info ->
                        Text(
                            "Library folder: ${info.path} • ${info.fileCount} files (${info.totalBytes.formatFileSize()}) • ${info.freeBytes.formatFileSize()} free",
                            style = MaterialTheme.typography.bodySmall,
                            color = FsxColors.EmeraldAccent,
                        )
                        Spacer(Modifier.height(8.dp))
                    }

                    Text("Max Concurrent Downloads", style = MaterialTheme.typography.labelLarge, color = Color.White)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(1, 2, 3, 4).forEach { count ->
                            FilterChip(
                                selected = uiState.maxConcurrentDownloads == count,
                                onClick = { viewModel.setMaxConcurrentDownloads(count) },
                                label = { Text("$count") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = FsxColors.EmeraldAccent,
                                    selectedLabelColor = FsxColors.Black,
                                    containerColor = FsxColors.CardSurface,
                                    labelColor = FsxColors.TextSecondary,
                                ),
                            )
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    Text("Folder Structure in Music/FSX/", style = MaterialTheme.typography.labelLarge, color = Color.White)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            StorageOrganizationMode.ARTIST_ALBUM to "Artist / Album / Track",
                            StorageOrganizationMode.ARTIST_ONLY to "Artist / Track",
                            StorageOrganizationMode.FLAT to "Flat (Artist - Title)",
                        ).forEach { (mode, label) ->
                            FilterChip(
                                selected = uiState.storageOrganizationMode == mode,
                                onClick = { viewModel.setStorageOrganizationMode(mode) },
                                label = { Text(label) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = FsxColors.EmeraldAccent,
                                    selectedLabelColor = FsxColors.Black,
                                    containerColor = FsxColors.CardSurface,
                                    labelColor = FsxColors.TextSecondary,
                                ),
                            )
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    Text("Duplicate Recording Handling", style = MaterialTheme.typography.labelLarge, color = Color.White)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            DuplicatePolicy.SKIP_EXISTING to "Skip if in Library",
                            DuplicatePolicy.KEEP_BOTH_MANAGED to "Keep Managed Copy",
                        ).forEach { (policy, label) ->
                            FilterChip(
                                selected = uiState.duplicatePolicy == policy,
                                onClick = { viewModel.setDuplicatePolicy(policy) },
                                label = { Text(label) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = FsxColors.EmeraldAccent,
                                    selectedLabelColor = FsxColors.Black,
                                    containerColor = FsxColors.CardSurface,
                                    labelColor = FsxColors.TextSecondary,
                                ),
                            )
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    Text("Max Download File Size", style = MaterialTheme.typography.labelLarge, color = Color.White)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(50, 150, 300, 500).forEach { mb ->
                            FilterChip(
                                selected = uiState.maxDownloadSizeMb == mb,
                                onClick = { viewModel.setMaxDownloadSizeMb(mb) },
                                label = { Text("$mb MB") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = FsxColors.EmeraldAccent,
                                    selectedLabelColor = FsxColors.Black,
                                    containerColor = FsxColors.CardSurface,
                                    labelColor = FsxColors.TextSecondary,
                                ),
                            )
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    Text("Embedded Artwork Quality", style = MaterialTheme.typography.labelLarge, color = Color.White)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            ArtworkQualityPreference.HIGH_RES_600 to "High-Res (600px)",
                            ArtworkQualityPreference.STANDARD_300 to "Standard (300px)",
                            ArtworkQualityPreference.NONE to "Omit Artwork",
                        ).forEach { (q, label) ->
                            FilterChip(
                                selected = uiState.artworkQualityPreference == q,
                                onClick = { viewModel.setArtworkQualityPreference(q) },
                                label = { Text(label) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = FsxColors.EmeraldAccent,
                                    selectedLabelColor = FsxColors.Black,
                                    containerColor = FsxColors.CardSurface,
                                    labelColor = FsxColors.TextSecondary,
                                ),
                            )
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    Text("Discovery Search Debounce", style = MaterialTheme.typography.labelLarge, color = Color.White)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(400L to "400 ms", 600L to "600 ms (Default)", 900L to "900 ms").forEach { (ms, label) ->
                            FilterChip(
                                selected = uiState.searchDebounceMs == ms,
                                onClick = { viewModel.setSearchDebounceMs(ms) },
                                label = { Text(label) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = FsxColors.EmeraldAccent,
                                    selectedLabelColor = FsxColors.Black,
                                    containerColor = FsxColors.CardSurface,
                                    labelColor = FsxColors.TextSecondary,
                                ),
                            )
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    Text("Preferred Output Container", style = MaterialTheme.typography.labelLarge, color = Color.White)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            PreferredAudioContainer.ORIGINAL_BEST to "Original Stream",
                            PreferredAudioContainer.MP3 to "Convert to MP3",
                            PreferredAudioContainer.M4A_AAC to "M4A (AAC)",
                            PreferredAudioContainer.OPUS to "Opus",
                        ).forEach { (container, label) ->
                            FilterChip(
                                selected = uiState.preferredAudioContainer == container,
                                onClick = { viewModel.setPreferredAudioContainer(container) },
                                label = { Text(label) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = FsxColors.EmeraldAccent,
                                    selectedLabelColor = FsxColors.Black,
                                    containerColor = FsxColors.CardSurface,
                                    labelColor = FsxColors.TextSecondary,
                                ),
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    SettingSwitchRow(
                        title = "Wi-Fi only downloads",
                        subtitle = "Require unmetered Wi-Fi before starting transfers",
                        checked = uiState.wifiOnlyDownloads,
                        onCheckedChange = viewModel::setWifiOnlyDownloads,
                    )
                    SettingSwitchRow(
                        title = "Automatic retry on transient errors",
                        subtitle = "Bounded exponential backoff on network/429 responses",
                        checked = uiState.autoRetryFailedDownloads,
                        onCheckedChange = viewModel::setAutoRetryFailedDownloads,
                    )
                    SettingSwitchRow(
                        title = "HTTP range pause & resume",
                        subtitle = "Resume paused transfers when server provides matching ETag & Content-Range",
                        checked = uiState.enableHttpRangeResume,
                        onCheckedChange = viewModel::setEnableHttpRangeResume,
                    )
                    SettingSwitchRow(
                        title = "Automatic metadata enrichment & tagging",
                        subtitle = "Write format-aware ID3/FLAC/MP4 tags and offline artwork",
                        checked = uiState.embedArtworkAndTags,
                        onCheckedChange = {
                            viewModel.setEmbedArtworkAndTags(it)
                            viewModel.setAutoMetadataEnrichment(it)
                        },
                    )
                    SettingSwitchRow(
                        title = "Automatic library synchronization",
                        subtitle = "Index completed downloads immediately for offline Media3 playback",
                        checked = uiState.autoLibrarySync,
                        onCheckedChange = viewModel::setAutoLibrarySync,
                    )
                    SettingSwitchRow(
                        title = "Foreground download notifications",
                        subtitle = "Show persistent transfer stage and byte progress in status bar",
                        checked = uiState.downloadNotificationsEnabled,
                        onCheckedChange = viewModel::setDownloadNotificationsEnabled,
                    )
                }
            }

            // 4. Online Playback & Cache Settings
            item {
                SettingsCard(title = "Online Playback & Cache", icon = Icons.Filled.Storage) {
                    Text("Online Stream Quality", style = MaterialTheme.typography.labelLarge, color = Color.White)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            OnlinePlaybackQuality.AUTO to "Auto (Balanced)",
                            OnlinePlaybackQuality.HIGH to "High Audio",
                            OnlinePlaybackQuality.DATA_SAVER to "Data Saver",
                        ).forEach { (q, label) ->
                            FilterChip(
                                selected = uiState.onlinePlaybackQuality == q,
                                onClick = { viewModel.setOnlinePlaybackQuality(q) },
                                label = { Text(label) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = FsxColors.EmeraldAccent,
                                    selectedLabelColor = FsxColors.Black,
                                    containerColor = FsxColors.CardSurface,
                                    labelColor = FsxColors.TextSecondary,
                                ),
                            )
                        }
                    }
                    SettingSwitchRow(
                        title = "Wi-Fi only online playback",
                        subtitle = "Block remote streaming on metered mobile connections",
                        checked = uiState.wifiOnlyStreaming,
                        onCheckedChange = viewModel::setWifiOnlyStreaming,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text("Playback Cache Limit", style = MaterialTheme.typography.labelLarge, color = Color.White)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(128, 256, 512, 1024, 2048).forEach { mb ->
                            val label = if (mb >= 1024) "${mb / 1024} GB" else "$mb MB"
                            FilterChip(
                                selected = uiState.playbackCacheMaxMb == mb,
                                onClick = { viewModel.setPlaybackCacheMaxMb(mb) },
                                label = { Text(label) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = FsxColors.EmeraldAccent,
                                    selectedLabelColor = FsxColors.Black,
                                    containerColor = FsxColors.CardSurface,
                                    labelColor = FsxColors.TextSecondary,
                                ),
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    val maxBytes = uiState.playbackCacheMaxMb.toLong().coerceAtLeast(1L) * 1024L * 1024L
                    val usageFrac = (uiState.cacheUsageBytes.toFloat() / maxBytes.toFloat()).coerceIn(0f, 1f)
                    Text(
                        "Cached stream buffer: ${uiState.cacheUsageBytes.formatFileSize()} / ${uiState.playbackCacheMaxMb} MB",
                        style = MaterialTheme.typography.bodySmall,
                        color = FsxColors.TextSecondary,
                    )
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(
                        progress = { usageFrac },
                        modifier = Modifier.fillMaxWidth().height(5.dp),
                        color = FsxColors.EmeraldAccent,
                        trackColor = FsxColors.CardSurface,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = viewModel::clearPlaybackCache) {
                        Text("Clear Playback Cache (Keeps Music/FSX)", color = Color.White, fontSize = 12.sp)
                    }
                }
            }

            // 5. Extraction Runtime & Diagnostics (yt-dlp + FFmpeg)
            item {
                val clipboardManager = LocalClipboardManager.current
                SettingsCard(title = "Extraction Runtime & Diagnostics", icon = Icons.Filled.Info) {
                    val rt = uiState.runtimeDiagnostics
                    val diag = uiState.diagnostics
                    val stateColor = when (rt.healthState) {
                        dev.renomerx.fsx.core.provider.RuntimeHealthState.OPERATIONAL -> FsxColors.EmeraldAccent
                        dev.renomerx.fsx.core.provider.RuntimeHealthState.INITIALIZED,
                        dev.renomerx.fsx.core.provider.RuntimeHealthState.INITIALIZING,
                        dev.renomerx.fsx.core.provider.RuntimeHealthState.CHECKING -> Color(0xFF90CAF9)
                        dev.renomerx.fsx.core.provider.RuntimeHealthState.DEGRADED,
                        dev.renomerx.fsx.core.provider.RuntimeHealthState.NOT_INITIALIZED -> FsxColors.Warning
                        dev.renomerx.fsx.core.provider.RuntimeHealthState.FAILED -> FsxColors.Error
                    }
                    Text(
                        "Health: ${rt.healthState.name} (${rt.initState.name}) ${rt.ytdlpVersion?.let { "• yt-dlp $it" }.orEmpty()}",
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = stateColor,
                    )
                    Text(
                        "Python: ${rt.pythonVersion ?: "Pending check"} • FFmpeg: ${if (rt.ffmpegAvailable) (rt.ffmpegVersion ?: "Ready") else "Unavailable"}${if (rt.ffprobeAvailable) " (+ffprobe)" else ""}",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (rt.ffmpegAvailable) FsxColors.EmeraldAccent else FsxColors.Warning,
                    )
                    if (rt.supportedAbis.isNotEmpty()) {
                        Text(
                            "Device ABIs: ${rt.supportedAbis.joinToString(", ")}",
                            style = MaterialTheme.typography.labelSmall,
                            color = FsxColors.TextTertiary,
                        )
                    }
                    rt.networkDiagnosticSummary?.let { net ->
                        Text(
                            "Network & DNS: $net",
                            style = MaterialTheme.typography.labelSmall,
                            color = FsxColors.TextTertiary,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    Text(
                        rt.statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = FsxColors.TextSecondary,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    rt.lastFailureReason?.let { reason ->
                        Text(
                            "Last failure: $reason",
                            style = MaterialTheme.typography.labelSmall,
                            color = FsxColors.Error,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    rt.recoveryHint?.let { hint ->
                        Text(
                            hint,
                            style = MaterialTheme.typography.labelSmall,
                            color = FsxColors.Warning,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    if (rt.componentChecks.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        rt.componentChecks.forEach { check ->
                            val checkColor = when (check.status) {
                                dev.renomerx.fsx.core.provider.ComponentCheckStatus.PASSED -> FsxColors.EmeraldAccent
                                dev.renomerx.fsx.core.provider.ComponentCheckStatus.DEGRADED -> FsxColors.Warning
                                dev.renomerx.fsx.core.provider.ComponentCheckStatus.FAILED -> FsxColors.Error
                                dev.renomerx.fsx.core.provider.ComponentCheckStatus.CHECKING -> Color(0xFF90CAF9)
                                dev.renomerx.fsx.core.provider.ComponentCheckStatus.NOT_CHECKED -> FsxColors.TextTertiary
                            }
                            val durationSuffix = if (check.durationMs != null && "${check.durationMs}ms" !in check.summary) {
                                " (${check.durationMs}ms)"
                            } else ""
                            Text(
                                "${check.label}: ${check.status.name} — ${check.summary}$durationSuffix",
                                style = MaterialTheme.typography.labelSmall,
                                color = checkColor,
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Internal Catalog: ${diag?.catalogSourceName ?: "iTunes Catalog + MusicBrainz"} (${if (diag?.catalogAvailable != false) "Active" else "Unavailable"})",
                        style = MaterialTheme.typography.bodySmall,
                        color = FsxColors.TextSecondary,
                    )
                    Text(
                        "Native Fallback Encoder: ${uiState.audioProcessingCaps.encoderEngineName}",
                        style = MaterialTheme.typography.labelSmall,
                        color = FsxColors.TextTertiary,
                    )
                    Spacer(Modifier.height(10.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(
                            onClick = { viewModel.runRuntimeDiagnostics(includeNetworkProbe = true) },
                            enabled = !uiState.isUpdatingRuntime,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = FsxColors.EmeraldAccent,
                                contentColor = FsxColors.Black,
                            ),
                        ) {
                            Text(if (uiState.isUpdatingRuntime) "Working…" else "Run Diagnostics", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                        OutlinedButton(
                            onClick = { viewModel.runFullEndToEndDiagnostics() },
                            enabled = !uiState.isUpdatingRuntime,
                        ) {
                            Text("Run Full E2E Test", color = FsxColors.EmeraldAccent, fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = viewModel::updateExtractionRuntime,
                            enabled = !uiState.isUpdatingRuntime,
                        ) {
                            Text("Update yt-dlp", color = Color.White, fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = viewModel::reinitializeExtractionRuntime,
                            enabled = !uiState.isUpdatingRuntime,
                        ) {
                            Text("Re-initialize", color = Color.White, fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = viewModel::rollbackExtractionRuntime,
                            enabled = !uiState.isUpdatingRuntime,
                        ) {
                            Text("Rollback", color = FsxColors.Warning, fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                val report = viewModel.exportSanitizedDiagnosticsReport()
                                clipboardManager.setText(AnnotatedString(report))
                            },
                        ) {
                            Text("Export Report", color = Color(0xFF90CAF9), fontSize = 12.sp)
                        }
                    }
                }
            }

            // Experimental TypeTube BYOK: deliberately opt-in; downloads use only returned direct HTTPS audio URLs.
            item {
                SettingsCard(title = "TypeTube (Experimental)", icon = Icons.Filled.Settings) {
                    Text(
                        "Optional TypeTube-first discovery via the published v4 SDK REST mappings. Search text is sent over HTTPS to api.typetube.xyz. You can request downloads of the returned direct audio URL; only save media you have rights to download. FSX cannot verify licensing or server-side authorization, and live contract/device acceptance remain pending.",
                        style = MaterialTheme.typography.bodySmall,
                        color = FsxColors.TextSecondary,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Enable TypeTube discovery and downloads", color = Color.White, fontSize = 14.sp)
                            Text("Off by default. Downloads are explicit user actions and use direct URLs only.", color = FsxColors.TextTertiary, fontSize = 11.sp)
                        }
                        Switch(
                            checked = uiState.typeTubeEnabled,
                            onCheckedChange = viewModel::setTypeTubeEnabled,
                            colors = SwitchDefaults.colors(checkedThumbColor = FsxColors.EmeraldAccent),
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = typeTubeDraft,
                        onValueChange = { typeTubeDraft = it.take(4_096) },
                        label = { Text("TypeTube API key (BYOK)", fontSize = 12.sp) },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = KeyboardType.Password),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = FsxColors.EmeraldAccent,
                            unfocusedBorderColor = FsxColors.ControlDimmed,
                        ),
                    )
                    Spacer(Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(
                            onClick = {
                                viewModel.saveTypeTubeApiKey(typeTubeDraft)
                                typeTubeDraft = ""
                            },
                            enabled = typeTubeDraft.isNotBlank(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = FsxColors.CardSurface,
                                contentColor = Color.White,
                            ),
                        ) { Text("Save encrypted key") }
                        OutlinedButton(
                            onClick = viewModel::testTypeTubeConnection,
                            enabled = uiState.typeTubeAccount.isConfigured && !uiState.typeTubeAccount.isValidating,
                        ) {
                            if (uiState.typeTubeAccount.isValidating) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            } else {
                                Text("Test key / quota", color = FsxColors.EmeraldAccent)
                            }
                        }
                        OutlinedButton(
                            onClick = viewModel::removeTypeTubeApiKey,
                            enabled = uiState.typeTubeAccount.isConfigured,
                        ) { Text("Remove key", color = FsxColors.Warning) }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "${uiState.typeTubeAccount.connectionLabel}${uiState.typeTubeAccount.tier?.let { " · tier $it" }.orEmpty()}${uiState.typeTubeAccount.plan?.let { " · plan $it" }.orEmpty()}",
                        style = MaterialTheme.typography.bodySmall,
                        color = FsxColors.TextPrimary,
                    )
                    uiState.typeTubeAccount.message?.let { message ->
                        Spacer(Modifier.height(4.dp))
                        Text(message, style = MaterialTheme.typography.bodySmall, color = FsxColors.TextSecondary)
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "FSX local budget only: ${uiState.typeTubeAccount.minuteRemaining}/${uiState.typeTubeAccount.minuteLimit} requests in the minute window; ${uiState.typeTubeAccount.localDailyRemaining}/${uiState.typeTubeAccount.dailyLimit} requests today. This is not a server quota report. Daily server fields are intentionally unmapped.",
                        style = MaterialTheme.typography.bodySmall,
                        color = FsxColors.TextTertiary,
                    )
                    if (uiState.typeTubeAccount.scopes.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Reported scopes: ${uiState.typeTubeAccount.scopes.joinToString()}",
                            style = MaterialTheme.typography.bodySmall,
                            color = FsxColors.TextTertiary,
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    val playback = uiState.typeTubeAccount.playbackDiagnostics
                    Text(
                        "TypeTube Media3 evidence: ${playback.lastOutcome ?: "not tested"} · ${playback.successfulCount} verified / ${playback.failedCount} failed",
                        style = MaterialTheme.typography.bodySmall,
                        color = FsxColors.TextTertiary,
                    )
                    playback.lastDetail?.let { detail ->
                        Text(detail, style = MaterialTheme.typography.bodySmall, color = FsxColors.TextTertiary)
                    }
                }
            }

            // Jamendo Optional License Key
            item {
                SettingsCard(title = "Jamendo Optional License Key", icon = Icons.Filled.Settings) {
                    Text(
                        "Jamendo provides Creative Commons audio. If shared demo quota is rate-limited, configure your own Jamendo client_id.",
                        style = MaterialTheme.typography.bodySmall,
                        color = FsxColors.TextSecondary,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = jamendoDraft,
                        onValueChange = { jamendoDraft = it },
                        label = { Text("Jamendo client_id (optional)", fontSize = 12.sp) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = FsxColors.EmeraldAccent,
                            unfocusedBorderColor = FsxColors.ControlDimmed,
                        ),
                    )
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = { viewModel.saveJamendoClientId(jamendoDraft) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = FsxColors.CardSurface,
                            contentColor = Color.White,
                        ),
                    ) {
                        Text("Save Jamendo Key")
                    }
                }
            }

            // 6. Active Audio & Identification Sources
            item {
                Text(
                    "Permitted Sources",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = FsxColors.TextPrimary,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }

            items(uiState.providerStatuses, key = { it.providerType.name }) { entry ->
                ProviderStatusCard(
                    entry = entry,
                    onToggle = { enabled -> viewModel.setProviderEnabled(entry.providerType, enabled) },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProviderStatusCard(
    entry: ProviderStatusEntry,
    onToggle: (Boolean) -> Unit,
) {
    val (statusLabel, statusColor, reasonText) = when (val av = entry.availability) {
        ProviderAvailability.Available -> Triple("Operational", FsxColors.EmeraldAccent, null)
        is ProviderAvailability.FeatureFlaggedOff -> Triple("Disabled by Policy", FsxColors.Warning, av.reason)
        is ProviderAvailability.Unconfigured -> Triple("Needs Config", FsxColors.Warning, av.reason)
        is ProviderAvailability.ChallengeRequired -> Triple("Challenge Gate", FsxColors.Error, av.reason)
        is ProviderAvailability.AuthRequired -> Triple("Auth Required", FsxColors.Error, av.reason)
        is ProviderAvailability.RateLimited -> Triple("Rate Limited (${av.retryAfterSeconds}s)", FsxColors.Warning, av.reason)
        is ProviderAvailability.Disabled -> Triple("Disabled", FsxColors.TextTertiary, av.reason)
        is ProviderAvailability.Unavailable -> Triple("Unavailable", FsxColors.Error, av.reason)
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = FsxColors.ElevatedSurface),
        shape = RoundedCornerShape(12.dp),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        entry.displayName,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                        color = Color.White,
                    )
                    Text(
                        statusLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColor,
                    )
                }
                Switch(
                    checked = entry.enabled,
                    onCheckedChange = onToggle,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = FsxColors.Black,
                        checkedTrackColor = FsxColors.EmeraldAccent,
                    ),
                )
            }

            if (!reasonText.isNullOrBlank()) {
                Text(
                    reasonText,
                    style = MaterialTheme.typography.bodySmall,
                    color = FsxColors.TextSecondary,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }

            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                entry.capabilities.forEach { cap ->
                    val label = when (cap) {
                        ProviderCapability.SEARCH_TRACKS -> "Search"
                        ProviderCapability.LINK_RESOLUTION -> "Links"
                        ProviderCapability.STREAM -> "Stream"
                        ProviderCapability.DOWNLOAD -> "Download"
                        ProviderCapability.METADATA_ENRICHMENT -> "Metadata"
                        ProviderCapability.ARTWORK_RETRIEVAL -> "Artwork"
                        ProviderCapability.DIRECT_URL_IMPORT -> "Direct URL"
                        else -> cap.name.lowercase().replace('_', ' ')
                    }
                    Text(
                        label,
                        style = MaterialTheme.typography.labelSmall,
                        color = FsxColors.TextTertiary,
                        fontSize = 10.sp,
                        modifier = Modifier
                            .background(FsxColors.CardSurface, RoundedCornerShape(4.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingsCard(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = FsxColors.ElevatedSurface),
        shape = RoundedCornerShape(14.dp),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(icon, null, tint = FsxColors.EmeraldAccent, modifier = Modifier.size(18.dp))
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = Color.White,
                )
            }
            Spacer(Modifier.height(8.dp))
            content()
        }
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = FsxColors.TextTertiary)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = FsxColors.Black,
                checkedTrackColor = FsxColors.EmeraldAccent,
            ),
        )
    }
}

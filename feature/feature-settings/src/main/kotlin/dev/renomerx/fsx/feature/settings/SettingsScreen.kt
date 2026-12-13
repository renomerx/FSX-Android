/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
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
import dev.renomerx.fsx.core.datastore.StorageOrganizationMode
import dev.renomerx.fsx.core.provider.ProviderAvailability
import dev.renomerx.fsx.core.provider.ProviderCapability
import dev.renomerx.fsx.core.provider.ProviderStatusEntry
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.ui.theme.FsxColors

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val viewModel: ProviderSettingsViewModel = hiltViewModel()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    var gatewayDraft by remember(uiState.spotidownGatewayUrl) {
        mutableStateOf(uiState.spotidownGatewayUrl)
    }
    var jamendoDraft by remember(uiState.jamendoClientId) {
        mutableStateOf(uiState.jamendoClientId)
    }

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
                        "Providers & Downloads",
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                        color = Color.White,
                    )
                    Text(
                        "Source priority, SpotiDown adapter, storage & concurrency",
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
                    Icon(Icons.Filled.Refresh, "Refresh health", tint = FsxColors.EmeraldAccent)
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
            // Preferred Provider Selection
            item {
                SettingsCard(title = "Preferred Download Provider", icon = Icons.Filled.Settings) {
                    Text(
                        "FSX prioritizes your selected provider first and falls back across other permitted sources when fallback is enabled.",
                        style = MaterialTheme.typography.bodySmall,
                        color = FsxColors.TextSecondary,
                    )
                    Spacer(Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            ProviderType.SPOTIDOWN to "SpotiDown",
                            ProviderType.ARCHIVE_ORG to "Internet Archive",
                            ProviderType.JAMENDO to "Jamendo",
                            ProviderType.DIRECT_URL to "Direct URL",
                        ).forEach { (type, label) ->
                            FilterChip(
                                selected = uiState.preferredProvider == type,
                                onClick = { viewModel.setPreferredProvider(type) },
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
                        title = "Automatic provider fallback",
                        subtitle = "Try next enabled source if preferred provider is unavailable",
                        checked = uiState.fallbackEnabled,
                        onCheckedChange = viewModel::setFallbackEnabled,
                    )
                }
            }

            // SpotiDown Adapter Configuration
            item {
                SettingsCard(title = "SpotiDown Adapter", icon = Icons.Filled.Security) {
                    Text(
                        "SpotiDown is isolated behind an adapter boundary. Public spotidown.app uses Turnstile/CAPTCHA verification; FSX never bypasses anti-bot gates. Configure an authorized HTTPS gateway or enable honest challenge probing.",
                        style = MaterialTheme.typography.bodySmall,
                        color = FsxColors.TextSecondary,
                    )
                    Spacer(Modifier.height(8.dp))
                    SettingSwitchRow(
                        title = "Enable SpotiDown candidate",
                        subtitle = "Allow SpotiDown in Spotify link resolution",
                        checked = uiState.spotidownEnabled,
                        onCheckedChange = viewModel::setSpotidownEnabled,
                    )
                    SettingSwitchRow(
                        title = "Probe public site when no gateway is set",
                        subtitle = "Reports live Turnstile/CAPTCHA or rate-limit state",
                        checked = uiState.spotidownProbePublicSite,
                        onCheckedChange = viewModel::setSpotidownProbePublicSite,
                    )
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = gatewayDraft,
                        onValueChange = { gatewayDraft = it },
                        label = { Text("Authorized HTTPS Gateway URL (optional)", fontSize = 12.sp) },
                        placeholder = { Text("https://your-gateway.example.com", fontSize = 12.sp) },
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
                        onClick = { viewModel.saveSpotidownGatewayUrl(gatewayDraft) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = FsxColors.EmeraldAccent,
                            contentColor = FsxColors.Black,
                        ),
                    ) {
                        Text("Save Gateway URL")
                    }
                }
            }

            // Jamendo Client ID Configuration
            item {
                SettingsCard(title = "Jamendo Optional License Key", icon = Icons.Filled.Settings) {
                    Text(
                        "Jamendo provides Creative Commons tracks. If the shared demo quota is rate-limited, paste your own free Jamendo API client_id.",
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

            // Registered Providers Status List
            item {
                Text(
                    "Registered Sources",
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

            // Download & Storage Preferences
            item {
                SettingsCard(title = "Download & Storage Behavior", icon = Icons.Filled.Storage) {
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
                    Text("Folder Organization in Music/FSX/", style = MaterialTheme.typography.labelLarge, color = Color.White)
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
                    Text("Max File Size Limit", style = MaterialTheme.typography.labelLarge, color = Color.White)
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
                    Text("Preferred Audio Quality (when offered)", style = MaterialTheme.typography.labelLarge, color = Color.White)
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

                    Spacer(Modifier.height(8.dp))
                    SettingSwitchRow(
                        title = "Wi-Fi only downloads",
                        subtitle = "Require unmetered Wi-Fi before starting transfers",
                        checked = uiState.wifiOnlyDownloads,
                        onCheckedChange = viewModel::setWifiOnlyDownloads,
                    )
                    SettingSwitchRow(
                        title = "Embed metadata tags & album artwork",
                        subtitle = "Write ID3/Vorbis/MP4 tags and offline cover art",
                        checked = uiState.embedArtworkAndTags,
                        onCheckedChange = viewModel::setEmbedArtworkAndTags,
                    )
                }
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
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            entry.displayName,
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                            color = Color.White,
                        )
                        if (entry.isPreferred) {
                            Text(
                                "PREFERRED",
                                style = MaterialTheme.typography.labelSmall,
                                color = FsxColors.EmeraldAccent,
                                fontSize = 9.sp,
                                modifier = Modifier
                                    .background(FsxColors.EmeraldSubtle, RoundedCornerShape(4.dp))
                                    .padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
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

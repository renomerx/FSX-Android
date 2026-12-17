/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.feature.importfeature

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.compose.rememberAsyncImagePainter
import dev.renomerx.fsx.core.common.extensions.formatDuration
import dev.renomerx.fsx.core.common.extensions.formatFileSize
import dev.renomerx.fsx.core.model.RemoteTrackPlaybackRequest
import dev.renomerx.fsx.core.model.Song
import dev.renomerx.fsx.core.provider.AudioFormatOption
import dev.renomerx.fsx.core.provider.MatchConfidence
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.provider.RemoteTrack
import dev.renomerx.fsx.core.provider.TrackMatchResult
import dev.renomerx.fsx.core.provider.TrackResolutionState
import dev.renomerx.fsx.core.ui.artwork.ArtworkUtils
import dev.renomerx.fsx.core.ui.theme.FsxColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiscoveryScreen(
    initialQuery      : String? = null,
    onConsumeInitial  : () -> Unit = {},
    onPlaySong        : (Song) -> Unit = {},
    onPlayOnlineTrack : (RemoteTrackPlaybackRequest) -> Unit = {},
    onAddRemoteNext   : (RemoteTrackPlaybackRequest) -> Unit = {},
    onAddRemoteToQueue: (RemoteTrackPlaybackRequest) -> Unit = {},
    onOpenDownloads   : () -> Unit = {},
    onOpenSettings    : () -> Unit = {},
    modifier          : Modifier = Modifier,
) {
    val viewModel: DiscoveryViewModel = hiltViewModel()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val jobs by viewModel.jobs.collectAsStateWithLifecycle()
    val uriHandler = LocalUriHandler.current

    var showDirectUrlDialog by remember { mutableStateOf(false) }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) viewModel.importLocalUris(uris)
    }

    LaunchedEffect(initialQuery) {
        if (!initialQuery.isNullOrBlank()) {
            viewModel.applyExternalQuery(initialQuery)
            onConsumeInitial()
        }
    }

    val activeJobs = remember(jobs) { jobs.filter { it.status.isActive } }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(FsxColors.Black)
            .statusBarsPadding(),
    ) {
        // Header
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "Discover",
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                    color = Color.White,
                )
                Text(
                    "FSX Smart Download • Titles, Spotify links & open audio",
                    style = MaterialTheme.typography.bodySmall,
                    color = FsxColors.TextTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { showDirectUrlDialog = true }) {
                    Icon(Icons.Filled.Link, "Direct HTTPS Audio URL", tint = FsxColors.ControlInactive)
                }
                IconButton(onClick = { filePicker.launch(arrayOf("audio/*")) }) {
                    Icon(Icons.Filled.FolderOpen, "Import Local Audio", tint = FsxColors.ControlInactive)
                }
                IconButton(onClick = onOpenDownloads) {
                    if (activeJobs.isNotEmpty()) {
                        BadgedBox(badge = { Badge { Text("${activeJobs.size}") } }) {
                            Icon(Icons.Filled.Download, "Downloads", tint = FsxColors.EmeraldAccent)
                        }
                    } else {
                        Icon(Icons.Filled.Download, "Downloads", tint = FsxColors.ControlInactive)
                    }
                }
                IconButton(onClick = onOpenSettings) {
                    Icon(Icons.Filled.Settings, "Download Settings", tint = FsxColors.ControlInactive)
                }
            }
        }

        // Error or status notice banner
        val bannerText = uiState.error ?: uiState.statusNotice
        val isErrorBanner = uiState.error != null
        if (bannerText != null) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (isErrorBanner) Color(0xFF3D1A1A) else FsxColors.ElevatedSurface,
                ),
                shape = RoundedCornerShape(8.dp),
            ) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = if (isErrorBanner) Icons.Filled.Error else Icons.Filled.Info,
                        contentDescription = null,
                        tint = if (isErrorBanner) FsxColors.Error else FsxColors.EmeraldAccent,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        text = bannerText,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isErrorBanner) FsxColors.Error else FsxColors.TextSecondary,
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 8.dp),
                    )
                    if (isErrorBanner) {
                        TextButton(onClick = viewModel::retryLastSearch) {
                            Text("Retry", color = FsxColors.EmeraldAccent, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    IconButton(onClick = viewModel::clearError, modifier = Modifier.size(32.dp)) {
                        Icon(
                            Icons.Filled.Clear,
                            "Dismiss",
                            tint = if (isErrorBanner) FsxColors.Error else FsxColors.TextTertiary,
                        )
                    }
                }
            }
        }

        if (uiState.extractionStage != ExtractionStage.IDLE &&
            uiState.extractionStage != ExtractionStage.FAILED &&
            uiState.extractionStage != ExtractionStage.COMPLETED
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(13.dp),
                        color = FsxColors.EmeraldAccent,
                        strokeWidth = 2.dp,
                    )
                    Spacer(Modifier.size(8.dp))
                    Text(
                        uiState.extractionStage.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = FsxColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TextButton(onClick = viewModel::cancelActiveSearchOrResolution) {
                    Text("Cancel", color = FsxColors.Warning, fontSize = 11.sp)
                }
            }
        }

        // Isolated search bar with synchronous TextFieldValue state (zero keystroke interference)
        DiscoverySearchInputBar(
            programEvent = uiState.programTextEvent,
            isSearching = uiState.isSearching,
            onRawChange = viewModel::onRawQueryChange,
            onExplicitSearch = { raw -> viewModel.submitExplicitSearch(raw, uiState.activeProvider) },
            onClear = viewModel::clearSearchInput,
        )

        // Acquisition mode / source filter chips (no SpotiDown, no standalone iTunes download chip)
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                FilterChip(
                    selected = uiState.activeProvider == null,
                    onClick = { viewModel.selectProviderFilter(null) },
                    label = { Text("FSX Smart") },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = FsxColors.EmeraldAccent,
                        selectedLabelColor = FsxColors.Black,
                        containerColor = FsxColors.ElevatedSurface,
                        labelColor = FsxColors.TextSecondary,
                    ),
                )
            }
            items(
                listOf(
                    ProviderType.EXTRACTOR to "YouTube / Media",
                    ProviderType.ARCHIVE_ORG to "Archive.org",
                    ProviderType.JAMENDO to "Jamendo",
                    ProviderType.DIRECT_URL to "Direct HTTPS",
                ),
                key = { it.first.name },
            ) { (provider, label) ->
                FilterChip(
                    selected = uiState.activeProvider == provider,
                    onClick = { viewModel.selectProviderFilter(provider) },
                    label = { Text(label) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = FsxColors.EmeraldAccent,
                        selectedLabelColor = FsxColors.Black,
                        containerColor = FsxColors.ElevatedSurface,
                        labelColor = FsxColors.TextSecondary,
                    ),
                )
            }
        }

        DiscoveryResultsList(
            uiState = uiState,
            jobs = jobs,
            activeJobs = activeJobs,
            onPlaySong = onPlaySong,
            onPlayOrResolveTrack = { track ->
                viewModel.playOrResolveOnline(
                    track = track,
                    onPlayOffline = onPlaySong,
                    onPlayOnline = onPlayOnlineTrack,
                )
            },
            findLocalSong = viewModel::findLocalMatchingSong,
            onOpenDownloads = onOpenDownloads,
            onOpenSettings = onOpenSettings,
            onOpenTrackDetails = viewModel::openTrackDetails,
            onDownloadTrack = { viewModel.downloadTrack(it) },
            onPauseJob = viewModel::pauseJob,
            onResumeJob = viewModel::resumeJob,
            onCancelJob = viewModel::cancelJob,
            onRetryJob = viewModel::retryJob,
            onDeleteJob = viewModel::deleteJob,
        )
    }

    // Track Details & Download Initiation Bottom Sheet
    uiState.trackDetails?.let { details ->
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = viewModel::closeTrackDetails,
            sheetState = sheetState,
            containerColor = FsxColors.DarkSurface,
        ) {
            TrackDetailsSheetContent(
                details = details,
                onSelectFormat = viewModel::selectFormatOption,
                onPlayOnline = {
                    val req = viewModel.buildPlaybackRequest(details.track, details.selectedFormat)
                    if (req != null) {
                        viewModel.closeTrackDetails()
                        onPlayOnlineTrack(req)
                    } else {
                        viewModel.findAlternativeProviders()
                    }
                },
                onAddNext = {
                    viewModel.buildPlaybackRequest(details.track, details.selectedFormat)?.let { req ->
                        onAddRemoteNext(req)
                        viewModel.closeTrackDetails()
                    }
                },
                onAddToQueue = {
                    viewModel.buildPlaybackRequest(details.track, details.selectedFormat)?.let { req ->
                        onAddRemoteToQueue(req)
                        viewModel.closeTrackDetails()
                    }
                },
                onDownload = { viewModel.downloadTrack(details.track, details.selectedFormat) },
                onDownloadAlternative = { altTrack -> viewModel.downloadTrack(altTrack) },
                onPlayAlternative = { altTrack ->
                    viewModel.buildPlaybackRequest(altTrack)?.let { req ->
                        viewModel.closeTrackDetails()
                        onPlayOnlineTrack(req)
                    }
                },
                onAttachAuthorizedUrl = { url -> viewModel.attachAuthorizedUrlToRecording(details.track, url) },
                onPlayExisting = { song ->
                    viewModel.closeTrackDetails()
                    onPlaySong(song)
                },
                onFindAlternatives = viewModel::findAlternativeProviders,
                onOpenSettings = {
                    viewModel.closeTrackDetails()
                    onOpenSettings()
                },
                onOpenExternal = { url -> uriHandler.openUri(url) },
                onOpenDownloads = {
                    viewModel.closeTrackDetails()
                    onOpenDownloads()
                },
                onRetryInspection = viewModel::retryTrackInspection,
                onCancelResolution = viewModel::cancelActiveSearchOrResolution,
            )
        }
    }

    if (showDirectUrlDialog) {
        DirectUrlImportDialog(
            onDismiss = { showDirectUrlDialog = false },
            onSubmit = { url ->
                showDirectUrlDialog = false
                viewModel.importDirectUrl(url)
            },
        )
    }
}

@Composable
private fun DiscoverySearchInputBar(
    programEvent: ProgrammaticTextEvent?,
    isSearching: Boolean,
    onRawChange: (String) -> Unit,
    onExplicitSearch: (String) -> Unit,
    onClear: () -> Unit,
) {
    // Authoritative synchronous local editable text state — preserves spaces, cursor & IME composition verbatim
    var fieldValue by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(""))
    }

    LaunchedEffect(programEvent?.token) {
        if (programEvent != null) {
            fieldValue = TextFieldValue(programEvent.text, TextRange(programEvent.text.length))
        }
    }

    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TextField(
            value = fieldValue,
            onValueChange = { next ->
                fieldValue = next
                onRawChange(next.text)
            },
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(12.dp)),
            placeholder = {
                Text(
                    "Song title, artist, Spotify link, or HTTPS audio...",
                    color = FsxColors.TextTertiary,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            leadingIcon = { Icon(Icons.Filled.Search, null, tint = FsxColors.ControlInactive) },
            trailingIcon = if (fieldValue.text.isNotEmpty()) {
                {
                    IconButton(
                        onClick = {
                            fieldValue = TextFieldValue("")
                            onClear()
                        },
                    ) {
                        Icon(Icons.Filled.Clear, "Clear search", tint = FsxColors.ControlInactive)
                    }
                }
            } else null,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onExplicitSearch(fieldValue.text) }),
            singleLine = true,
            colors = TextFieldDefaults.colors(
                focusedContainerColor = FsxColors.ElevatedSurface,
                unfocusedContainerColor = FsxColors.ElevatedSurface,
                focusedTextColor = FsxColors.TextPrimary,
                unfocusedTextColor = FsxColors.TextPrimary,
                cursorColor = FsxColors.EmeraldAccent,
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
            ),
        )
        Button(
            onClick = { onExplicitSearch(fieldValue.text) },
            colors = ButtonDefaults.buttonColors(
                containerColor = FsxColors.EmeraldAccent,
                contentColor = FsxColors.Black,
            ),
            shape = RoundedCornerShape(12.dp),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
        ) {
            if (isSearching) {
                CircularProgressIndicator(
                    color = FsxColors.Black,
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                )
            } else {
                Text("Go", fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun DiscoveryResultsList(
    uiState: DiscoveryUiState,
    jobs: List<DownloadJob>,
    activeJobs: List<DownloadJob>,
    onPlaySong: (Song) -> Unit,
    onPlayOrResolveTrack: (RemoteTrack) -> Unit,
    findLocalSong: (RemoteTrack) -> Song?,
    onOpenDownloads: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenTrackDetails: (RemoteTrack) -> Unit,
    onDownloadTrack: (RemoteTrack) -> Unit,
    onPauseJob: (String) -> Unit,
    onResumeJob: (String) -> Unit,
    onCancelJob: (String) -> Unit,
    onRetryJob: (String) -> Unit,
    onDeleteJob: (String) -> Unit,
) {
    val jobsByTrack = remember(jobs) {
        jobs.associateBy { "${it.provider}:${it.sourceTrackId}" }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 128.dp),
    ) {
        if (activeJobs.isNotEmpty()) {
            item(key = "active_dl_header") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionHeader("Active Downloads (${activeJobs.size})")
                    TextButton(onClick = onOpenDownloads) {
                        Text("Manage All", color = FsxColors.EmeraldAccent, fontSize = 12.sp)
                    }
                }
            }
            items(activeJobs.take(3), key = { "active_job:${it.id}" }) { job ->
                Box(Modifier.padding(horizontal = 16.dp, vertical = 3.dp)) {
                    ManagedDownloadCard(
                        job = job,
                        onPause = { onPauseJob(job.id) },
                        onResume = { onResumeJob(job.id) },
                        onCancel = { onCancelJob(job.id) },
                        onRetry = { onRetryJob(job.id) },
                        onDelete = { onDeleteJob(job.id) },
                        onPlayNow = {},
                        onPlayNext = {},
                        onAddToQueue = {},
                        onAddToPlaylist = {},
                    )
                }
            }
        }

        if (uiState.localMatches.isNotEmpty()) {
            item(key = "local_matches_hdr") {
                SectionHeader("Already In Library (${uiState.localMatches.size})")
            }
            items(uiState.localMatches, key = { "local:${it.id}" }) { song ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onPlaySong(song) }
                        .padding(horizontal = 16.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Filled.PlayArrow, null, tint = FsxColors.EmeraldAccent, modifier = Modifier.size(20.dp))
                    Column(Modifier.weight(1f).padding(start = 10.dp)) {
                        Text(song.title, color = Color.White, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${song.artist} • Offline ready", color = FsxColors.EmeraldAccent, style = MaterialTheme.typography.labelSmall, maxLines = 1)
                    }
                }
            }
        }

        if (uiState.remoteResults.isNotEmpty()) {
            item(key = "remote_hdr") { SectionHeader("Results (${uiState.remoteResults.size})") }
            items(uiState.remoteResults, key = { "${it.provider}:${it.id}" }) { track ->
                val matchingJob = jobsByTrack["${track.provider.name}:${track.id}"]
                val localSong = findLocalSong(track)
                RemoteTrackRow(
                    track = track,
                    matchingJob = matchingJob,
                    localSong = localSong,
                    isResolvingAction = uiState.resolvingTrackId == track.id,
                    onClick = { onOpenTrackDetails(track) },
                    onPlay = { onPlayOrResolveTrack(track) },
                    onDownload = {
                        if (localSong != null) onPlaySong(localSong) else onDownloadTrack(track)
                    },
                    onOpen = { onOpenTrackDetails(track) },
                )
            }
        }

        if (uiState.uncertainResults.isNotEmpty()) {
            item(key = "uncertain_hdr") {
                SectionHeader("Possible Matches — Verify Version (${uiState.uncertainResults.size})")
            }
            items(
                uiState.uncertainResults,
                key = { "uncertain:${it.candidate.provider}:${it.candidate.id}" },
            ) { match ->
                val matchingJob = jobsByTrack["${match.candidate.provider.name}:${match.candidate.id}"]
                val localSong = findLocalSong(match.candidate)
                RemoteTrackRow(
                    track = match.candidate,
                    matchingJob = matchingJob,
                    localSong = localSong,
                    isResolvingAction = uiState.resolvingTrackId == match.candidate.id,
                    uncertainReason = match.reasons.firstOrNull(),
                    onClick = { onOpenTrackDetails(match.candidate) },
                    onPlay = { onPlayOrResolveTrack(match.candidate) },
                    onDownload = { onOpenTrackDetails(match.candidate) },
                    onOpen = { onOpenTrackDetails(match.candidate) },
                )
            }
        }

        if (!uiState.isSearching && uiState.remoteResults.isEmpty() && uiState.uncertainResults.isEmpty() && activeJobs.isEmpty()) {
            item(key = "empty_discover") {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Filled.Search, null, tint = FsxColors.ControlDimmed, modifier = Modifier.size(64.dp))
                        Text(
                            if (uiState.hasSearched) "No matching tracks" else "FSX Precision Music Engine",
                            style = MaterialTheme.typography.titleMedium,
                            color = FsxColors.TextSecondary,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                        Text(
                            "Search any song title (English, Hindi, Punjabi, Urdu, Bengali...), paste a Spotify track link, import a direct HTTPS audio URL, or pick local audio files.",
                            style = MaterialTheme.typography.bodySmall,
                            color = FsxColors.TextTertiary,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                        Spacer(Modifier.height(14.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(onClick = onOpenSettings) {
                                Text("Settings", color = Color.White, fontSize = 12.sp)
                            }
                            OutlinedButton(onClick = onOpenDownloads) {
                                Text("Downloads", color = FsxColors.EmeraldAccent, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
        color = FsxColors.TextPrimary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 4.dp),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RemoteTrackRow(
    track: RemoteTrack,
    matchingJob: DownloadJob?,
    localSong: Song? = null,
    isResolvingAction: Boolean = false,
    uncertainReason: String? = null,
    onClick: () -> Unit,
    onPlay: () -> Unit,
    onDownload: () -> Unit,
    onOpen: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(50.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(FsxColors.CardSurface),
        ) {
            AsyncImage(
                model = ArtworkUtils.resolveArtworkUri(track.artworkUrl),
                contentDescription = track.title,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                error = rememberAsyncImagePainter(ArtworkUtils.DEFAULT_ARTWORK_URI),
                fallback = rememberAsyncImagePainter(ArtworkUtils.DEFAULT_ARTWORK_URI),
            )
        }

        Column(
            Modifier
                .weight(1f)
                .padding(start = 12.dp),
        ) {
            Text(
                track.title,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                buildString {
                    if (track.artist.isNotBlank()) append(track.artist) else append("Unknown Artist")
                    if (!track.album.isNullOrBlank()) append(" • ${track.album}")
                    track.duration?.takeIf { it > 0L }?.let { append(" • ${it.formatDuration()}") }
                },
                style = MaterialTheme.typography.bodySmall,
                color = FsxColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.padding(top = 3.dp),
            ) {
                ProviderBadge(track.provider, track.sourcePlatform)
                if (localSong != null) {
                    CapabilityBadge("SAVED OFFLINE", FsxColors.EmeraldBright)
                } else if (track.resolutionState == TrackResolutionState.UNAVAILABLE ||
                    track.resolutionState == TrackResolutionState.RUNTIME_UNAVAILABLE
                ) {
                    CapabilityBadge("UNAVAILABLE", FsxColors.Error)
                } else if (track.canDownload && !track.isPreviewOnly) {
                    CapabilityBadge(
                        track.streamFormatLabel ?: track.fileFormat?.uppercase() ?: "VERIFIED AUDIO",
                        FsxColors.EmeraldAccent,
                    )
                } else if (track.resolutionState == TrackResolutionState.UNINSPECTED_CANDIDATE) {
                    CapabilityBadge("UNINSPECTED", FsxColors.Warning)
                } else if (track.supportsOnlinePlayback || track.canStream) {
                    CapabilityBadge("STREAM", Color(0xFF64B5F6))
                } else {
                    CapabilityBadge("CATALOG ONLY", FsxColors.TextTertiary)
                }
                if (track.recordingVersion != null && track.recordingVersion != "Original") {
                    CapabilityBadge(track.recordingVersion!!.uppercase(), Color(0xFF90CAF9))
                }
                if (track.matchConfidence == MatchConfidence.EXACT_ISRC ||
                    track.matchConfidence == MatchConfidence.EXACT_ID ||
                    track.matchConfidence == MatchConfidence.HIGH
                ) {
                    CapabilityBadge("VERIFIED", FsxColors.Success)
                }
                if (matchingJob != null) {
                    val dlText = if (matchingJob.status == DownloadStatus.DOWNLOADING && matchingJob.bytesTotal > 0L) {
                        "${(matchingJob.progress * 100).toInt()}%"
                    } else matchingJob.status.label.uppercase()
                    CapabilityBadge(dlText, FsxColors.EmeraldBright)
                }
            }
            if (!uncertainReason.isNullOrBlank()) {
                Text(
                    uncertainReason,
                    style = MaterialTheme.typography.labelSmall,
                    color = FsxColors.Warning,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }

        if (isResolvingAction) {
            CircularProgressIndicator(
                modifier = Modifier.padding(end = 8.dp).size(20.dp),
                color = FsxColors.EmeraldAccent,
                strokeWidth = 2.dp,
            )
        } else {
            if (localSong != null || track.supportsOnlinePlayback || track.canStream || track.canDownload ||
                track.provider == ProviderType.SPOTIFY || track.provider == ProviderType.ITUNES_CATALOG
            ) {
                IconButton(onClick = onPlay, modifier = Modifier.size(38.dp)) {
                    Icon(
                        Icons.Filled.PlayArrow,
                        if (localSong != null) "Play Offline" else "Play Online",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            if (track.canDownload) {
                IconButton(onClick = onDownload, modifier = Modifier.size(40.dp)) {
                    Icon(
                        if (localSong != null || matchingJob?.status == DownloadStatus.COMPLETED) Icons.Filled.CheckCircle else Icons.Filled.Download,
                        "Download",
                        tint = FsxColors.EmeraldAccent,
                        modifier = Modifier.size(20.dp),
                    )
                }
            } else {
                IconButton(onClick = onOpen, modifier = Modifier.size(40.dp)) {
                    Icon(Icons.Filled.Info, "Details & Audio Sources", tint = FsxColors.ControlInactive, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrackDetailsSheetContent(
    details: TrackDetailsState,
    onSelectFormat: (AudioFormatOption) -> Unit,
    onPlayOnline: () -> Unit,
    onAddNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onDownload: () -> Unit,
    onDownloadAlternative: (RemoteTrack) -> Unit,
    onPlayAlternative: (RemoteTrack) -> Unit,
    onAttachAuthorizedUrl: (String) -> Unit,
    onPlayExisting: (Song) -> Unit,
    onFindAlternatives: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenExternal: (String) -> Unit,
    onOpenDownloads: () -> Unit,
    onRetryInspection: () -> Unit = {},
    onCancelResolution: () -> Unit = {},
) {
    val track = details.track
    var customAudioUrl by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(FsxColors.CardSurface),
            ) {
                AsyncImage(
                    model = ArtworkUtils.resolveArtworkUri(track.artworkUrl),
                    contentDescription = track.title,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    error = rememberAsyncImagePainter(ArtworkUtils.DEFAULT_ARTWORK_URI),
                    fallback = rememberAsyncImagePainter(ArtworkUtils.DEFAULT_ARTWORK_URI),
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 14.dp),
            ) {
                Text(track.title, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = Color.White)
                if (track.artist.isNotBlank()) {
                    Text(track.artist, style = MaterialTheme.typography.bodyMedium, color = FsxColors.TextSecondary)
                }
                val sub = listOfNotNull(
                    track.album,
                    track.year?.toString(),
                    track.duration?.takeIf { it > 0L }?.formatDuration(),
                    track.recordingVersion,
                ).joinToString(" • ")
                if (sub.isNotBlank()) {
                    Text(sub, style = MaterialTheme.typography.bodySmall, color = FsxColors.TextTertiary)
                }
                Spacer(Modifier.height(4.dp))
                ProviderBadge(track.provider, track.sourcePlatform)
            }
        }

        Spacer(Modifier.height(12.dp))

        // Format selector ONLY when actually offered by audio source
        if (track.canDownload && track.availableFormats.isNotEmpty()) {
            Text("Available Source Formats", style = MaterialTheme.typography.labelLarge, color = Color.White)
            Spacer(Modifier.height(6.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                track.availableFormats.forEach { option ->
                    val label = buildString {
                        append(option.format.uppercase())
                        option.bitrateKbps?.let { append(" • ${it}kbps") }
                        option.fileSizeBytes?.let { append(" (${it.formatFileSize()})") }
                    }
                    FilterChip(
                        selected = details.selectedFormat == option,
                        onClick = { onSelectFormat(option) },
                        label = { Text(label) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = FsxColors.EmeraldAccent,
                            selectedLabelColor = FsxColors.Black,
                            containerColor = FsxColors.ElevatedSurface,
                            labelColor = FsxColors.TextSecondary,
                        ),
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        details.localExistingSong?.let { existing ->
            Card(
                colors = CardDefaults.cardColors(containerColor = FsxColors.ElevatedSurface),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "Already in your FSX library",
                        style = MaterialTheme.typography.bodySmall,
                        color = FsxColors.EmeraldAccent,
                        modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = { onPlayExisting(existing) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = FsxColors.EmeraldAccent,
                            contentColor = FsxColors.Black,
                        ),
                    ) {
                        Icon(Icons.Filled.PlayArrow, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(4.dp))
                        Text("Play Existing")
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        details.existingQueueJob?.let { job ->
            if (job.status.isActive) {
                OutlinedButton(
                    onClick = onOpenDownloads,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Currently ${job.status.label} — View in Downloads", color = FsxColors.EmeraldAccent)
                }
                Spacer(Modifier.height(8.dp))
            }
        }

        if (track.canDownload || track.supportsOnlinePlayback || track.canStream) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = onPlayOnline,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Filled.PlayArrow, null, modifier = Modifier.size(16.dp), tint = Color.White)
                    Spacer(Modifier.size(4.dp))
                    Text("Play Online", color = Color.White, fontSize = 12.sp)
                }
                if (track.canDownload) {
                    Button(
                        onClick = onDownload,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = FsxColors.EmeraldAccent,
                            contentColor = FsxColors.Black,
                        ),
                    ) {
                        Icon(Icons.Filled.Download, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(4.dp))
                        Text(
                            "Download ${details.selectedFormat?.format?.uppercase() ?: track.fileFormat?.uppercase() ?: "Audio"}",
                            fontWeight = FontWeight.Bold,
                            fontSize = 12.sp,
                        )
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(onClick = onAddNext, modifier = Modifier.weight(1f)) {
                    Text("Play Next", color = FsxColors.TextSecondary, fontSize = 12.sp)
                }
                TextButton(onClick = onAddToQueue, modifier = Modifier.weight(1f)) {
                    Icon(Icons.AutoMirrored.Filled.QueueMusic, null, modifier = Modifier.size(15.dp), tint = FsxColors.TextSecondary)
                    Spacer(Modifier.size(4.dp))
                    Text("Add to Queue", color = FsxColors.TextSecondary, fontSize = 12.sp)
                }
            }
        } else {
            details.availabilityExplanation?.let { msg ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = FsxColors.ElevatedSurface),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.Top) {
                        Icon(Icons.Filled.Warning, null, tint = FsxColors.Warning, modifier = Modifier.size(18.dp))
                        Text(
                            msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = FsxColors.TextSecondary,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            // Direct authorized audio URL attachment for this verified recording
            OutlinedTextField(
                value = customAudioUrl,
                onValueChange = { customAudioUrl = it },
                label = { Text("Attach Authorized HTTPS Audio URL", fontSize = 12.sp) },
                placeholder = { Text("https://.../track.flac or .mp3", fontSize = 12.sp) },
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
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = { onAttachAuthorizedUrl(customAudioUrl) },
                    enabled = customAudioUrl.isNotBlank(),
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = FsxColors.EmeraldAccent,
                        contentColor = FsxColors.Black,
                    ),
                ) {
                    Text("Download URL", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
                OutlinedButton(
                    onClick = onFindAlternatives,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Open Sources", color = Color.White, fontSize = 12.sp, maxLines = 1)
                }
                OutlinedButton(
                    onClick = onOpenSettings,
                ) {
                    Icon(Icons.Filled.Settings, "Settings", tint = FsxColors.EmeraldAccent, modifier = Modifier.size(16.dp))
                }
            }

            if (details.isInspectingCandidate || details.isLoadingAlternatives) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 12.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), color = FsxColors.EmeraldAccent, strokeWidth = 2.dp)
                    Spacer(Modifier.size(8.dp))
                    Text(
                        if (details.isInspectingCandidate) "Resolving media streams…" else "Searching supported sources…",
                        style = MaterialTheme.typography.bodySmall,
                        color = FsxColors.TextSecondary,
                    )
                    Spacer(Modifier.size(8.dp))
                    TextButton(onClick = onCancelResolution) {
                        Text("Cancel", color = FsxColors.Warning, fontSize = 12.sp)
                    }
                }
            } else {
                details.inspectionError?.let {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        OutlinedButton(onClick = onRetryInspection) {
                            Text("Retry Inspection", color = FsxColors.EmeraldAccent, fontSize = 12.sp)
                        }
                    }
                }
                if (details.alternativeCandidates.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    HorizontalDivider(color = FsxColors.Divider)
                    Spacer(Modifier.height(8.dp))
                    Text("Permitted Download Candidates", style = MaterialTheme.typography.labelLarge, color = Color.White)
                    details.alternativeCandidates.take(4).forEach { match ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(match.candidate.title, color = Color.White, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                                Text(
                                    "${match.candidate.sourcePlatform ?: match.candidate.provider.name} • ${match.candidate.artist} • ${match.confidence.name}",
                                    color = FsxColors.TextTertiary,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            IconButton(onClick = { onPlayAlternative(match.candidate) }, modifier = Modifier.size(36.dp)) {
                                Icon(Icons.Filled.PlayArrow, "Play Online", tint = Color.White, modifier = Modifier.size(18.dp))
                            }
                            Button(
                                onClick = { onDownloadAlternative(match.candidate) },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = FsxColors.EmeraldAccent,
                                    contentColor = FsxColors.Black,
                                ),
                            ) {
                                Text("Download", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }

        if (!track.externalUrl.isNullOrBlank()) {
            TextButton(
                onClick = { onOpenExternal(track.externalUrl!!) },
                modifier = Modifier.align(Alignment.End),
            ) {
                Icon(Icons.AutoMirrored.Filled.OpenInNew, null, modifier = Modifier.size(15.dp), tint = FsxColors.TextTertiary)
                Spacer(Modifier.size(4.dp))
                Text("Open in ${track.provider.name}", color = FsxColors.TextTertiary, fontSize = 12.sp)
            }
        }

        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun ProviderBadge(provider: ProviderType, sourcePlatform: String? = null) {
    val (label, color) = when (provider) {
        ProviderType.EXTRACTOR      -> (sourcePlatform ?: "Media") to Color(0xFFFF7043)
        ProviderType.ARCHIVE_ORG    -> "Archive.org" to FsxColors.EmeraldAccent
        ProviderType.JAMENDO        -> "Jamendo" to FsxColors.EmeraldBright
        ProviderType.SPOTIFY        -> "Spotify" to Color(0xFF1DB954)
        ProviderType.ITUNES_CATALOG -> "FSX Catalog" to Color(0xFF64B5F6)
        ProviderType.FSX_PRECISION  -> "FSX Precision" to FsxColors.EmeraldAccent
        ProviderType.DIRECT_URL     -> "Direct HTTPS" to Color(0xFFBA68C8)
        else                        -> (sourcePlatform ?: provider.name) to FsxColors.TextTertiary
    }
    Text(
        label,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        fontSize = 9.sp,
        modifier = Modifier
            .background(color.copy(alpha = 0.14f), RoundedCornerShape(4.dp))
            .padding(horizontal = 5.dp, vertical = 1.dp),
    )
}

@Composable
private fun CapabilityBadge(label: String, color: Color) {
    Text(
        label,
        style = MaterialTheme.typography.labelSmall,
        color = color,
        fontSize = 9.sp,
        modifier = Modifier
            .background(color.copy(alpha = 0.14f), RoundedCornerShape(4.dp))
            .padding(horizontal = 5.dp, vertical = 1.dp),
    )
}

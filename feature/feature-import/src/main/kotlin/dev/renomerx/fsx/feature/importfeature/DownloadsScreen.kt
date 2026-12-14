/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.feature.importfeature

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.platform.LocalContext
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.compose.rememberAsyncImagePainter
import dev.renomerx.fsx.core.common.extensions.formatFileSize
import dev.renomerx.fsx.core.model.Playlist
import dev.renomerx.fsx.core.model.Song
import dev.renomerx.fsx.core.ui.artwork.ArtworkUtils
import dev.renomerx.fsx.core.ui.theme.FsxColors

@Composable
fun DownloadsScreen(
    onPlaySong       : (Song) -> Unit = {},
    onPlayNext       : (Song) -> Unit = {},
    onAddToQueue     : (Song) -> Unit = {},
    onOpenSettings   : () -> Unit = {},
    onOpenDiscover   : () -> Unit = {},
    onImportDirectUrl: (String) -> Unit = {},
    modifier         : Modifier = Modifier,
) {
    val viewModel: ImportViewModel = hiltViewModel()
    val jobs by viewModel.jobs.collectAsStateWithLifecycle()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val playlists by viewModel.playlists.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var showDirectUrlDialog by remember { mutableStateOf(false) }
    var playlistTargetSong by remember { mutableStateOf<Song?>(null) }
    var deleteFileConfirmJob by remember { mutableStateOf<DownloadJob?>(null) }

    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) viewModel.importLocalUris(uris)
    }

    val activeRunning = jobs.filter { it.status.isRunning || it.status == DownloadStatus.PAUSED }
    val queuedJobs = jobs.filter { it.status == DownloadStatus.QUEUED }
    val failedJobs = jobs.filter { it.status == DownloadStatus.FAILED || it.status == DownloadStatus.CANCELLED }
    val completedJobs = jobs.filter { it.status == DownloadStatus.COMPLETED }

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
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "Downloads",
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                    color = Color.White,
                )
                Text(
                    "Music/FSX • ${uiState.storageInfo?.fileCount ?: 0} files • ${(uiState.storageInfo?.freeBytes ?: 0L).formatFileSize()} free",
                    style = MaterialTheme.typography.bodySmall,
                    color = FsxColors.TextTertiary,
                )
            }
            if (completedJobs.isNotEmpty()) {
                TextButton(onClick = viewModel::clearCompleted) {
                    Text("Clear done", color = FsxColors.TextTertiary, fontSize = 12.sp)
                }
            }
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Filled.Settings, "Provider Settings", tint = FsxColors.ControlInactive)
            }
        }

        // Action bar: Import Local Files & Import Direct URL
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = { filePicker.launch(arrayOf("audio/*")) },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(10.dp),
            ) {
                Icon(Icons.Filled.FolderOpen, null, tint = FsxColors.EmeraldAccent, modifier = Modifier.size(16.dp))
                Spacer(Modifier.size(6.dp))
                Text("Import Files", color = Color.White, fontSize = 12.sp, maxLines = 1)
            }
            OutlinedButton(
                onClick = { showDirectUrlDialog = true },
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(10.dp),
            ) {
                Icon(Icons.Filled.Link, null, tint = FsxColors.EmeraldAccent, modifier = Modifier.size(16.dp))
                Spacer(Modifier.size(6.dp))
                Text("Import URL", color = Color.White, fontSize = 12.sp, maxLines = 1)
            }
        }

        // Banner
        val bannerText = uiState.error ?: uiState.statusNotice
        val isError = uiState.error != null
        if (bannerText != null) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (isError) Color(0xFF3D1A1A) else FsxColors.ElevatedSurface,
                ),
            ) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        if (isError) Icons.Filled.Error else Icons.Filled.CheckCircle,
                        null,
                        tint = if (isError) FsxColors.Error else FsxColors.EmeraldAccent,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        bannerText,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isError) FsxColors.Error else FsxColors.TextPrimary,
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 8.dp),
                    )
                    IconButton(onClick = viewModel::dismissBanner, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Filled.Clear, "Dismiss", tint = FsxColors.TextTertiary)
                    }
                }
            }
        }

        if (jobs.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(28.dp),
                ) {
                    Icon(Icons.Filled.Download, null, tint = FsxColors.ControlDimmed, modifier = Modifier.size(64.dp))
                    Text(
                        "No downloads yet",
                        style = MaterialTheme.typography.titleMedium,
                        color = FsxColors.TextSecondary,
                        modifier = Modifier.padding(top = 12.dp),
                    )
                    Text(
                        "Search music, paste a Spotify or HTTPS audio link, or import your local audio files.",
                        style = MaterialTheme.typography.bodySmall,
                        color = FsxColors.TextTertiary,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    Spacer(Modifier.height(14.dp))
                    Button(
                        onClick = onOpenDiscover,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = FsxColors.EmeraldAccent,
                            contentColor = FsxColors.Black,
                        ),
                    ) {
                        Text("Discover Music")
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 128.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (activeRunning.isNotEmpty()) {
                    item { DownloadSectionTitle("Active (${activeRunning.size})") }
                    items(activeRunning, key = { it.id }) { job ->
                        ManagedDownloadCard(
                            job = job,
                            onPause = { viewModel.pauseJob(job.id) },
                            onResume = { viewModel.resumeJob(job.id) },
                            onCancel = { viewModel.cancelJob(job.id) },
                            onRetry = { viewModel.retryJob(job.id) },
                            onDelete = { viewModel.deleteJob(job.id) },
                            onPlayNow = {},
                            onPlayNext = {},
                            onAddToQueue = {},
                            onAddToPlaylist = {},
                        )
                    }
                }

                if (queuedJobs.isNotEmpty()) {
                    item { DownloadSectionTitle("Queued (${queuedJobs.size})") }
                    items(queuedJobs, key = { it.id }) { job ->
                        ManagedDownloadCard(
                            job = job,
                            onPause = { viewModel.pauseJob(job.id) },
                            onResume = { viewModel.resumeJob(job.id) },
                            onCancel = { viewModel.cancelJob(job.id) },
                            onRetry = { viewModel.retryJob(job.id) },
                            onDelete = { viewModel.deleteJob(job.id) },
                            onPlayNow = {},
                            onPlayNext = {},
                            onAddToQueue = {},
                            onAddToPlaylist = {},
                        )
                    }
                }

                if (failedJobs.isNotEmpty()) {
                    item { DownloadSectionTitle("Needs Attention (${failedJobs.size})") }
                    items(failedJobs, key = { it.id }) { job ->
                        ManagedDownloadCard(
                            job = job,
                            onPause = {},
                            onResume = {},
                            onCancel = {},
                            onRetry = { viewModel.retryJob(job.id) },
                            onDelete = { viewModel.deleteJob(job.id) },
                            onPlayNow = {},
                            onPlayNext = {},
                            onAddToQueue = {},
                            onAddToPlaylist = {},
                        )
                    }
                }

                if (completedJobs.isNotEmpty()) {
                    item { DownloadSectionTitle("Completed (${completedJobs.size})") }
                    items(completedJobs, key = { it.id }) { job ->
                        ManagedDownloadCard(
                            job = job,
                            onPause = {},
                            onResume = {},
                            onCancel = {},
                            onRetry = {},
                            onDelete = { viewModel.deleteJob(job.id) },
                            onPlayNow = { viewModel.resolveSongForJob(job, onPlaySong) },
                            onPlayNext = { viewModel.resolveSongForJob(job, onPlayNext) },
                            onAddToQueue = { viewModel.resolveSongForJob(job, onAddToQueue) },
                            onAddToPlaylist = {
                                viewModel.resolveSongForJob(job) { song -> playlistTargetSong = song }
                            },
                            onOpenFile = job.mediaStoreUri?.takeIf { it.isNotBlank() }?.let { uriStr ->
                                {
                                    runCatching {
                                        val intent = Intent(Intent.ACTION_VIEW).apply {
                                            setDataAndType(Uri.parse(uriStr), "audio/*")
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        context.startActivity(Intent.createChooser(intent, "Open audio with"))
                                    }
                                    Unit
                                }
                            },
                            onDeleteOwnedFile = { deleteFileConfirmJob = job },
                        )
                    }
                }
            }
        }
    }

    if (showDirectUrlDialog) {
        DirectUrlImportDialog(
            onDismiss = { showDirectUrlDialog = false },
            onSubmit = { url ->
                showDirectUrlDialog = false
                onImportDirectUrl(url)
            },
        )
    }

    playlistTargetSong?.let { targetSong ->
        AddToPlaylistDialog(
            song = targetSong,
            playlists = playlists,
            onDismiss = { playlistTargetSong = null },
            onSelectPlaylist = { playlistId ->
                viewModel.addSongToPlaylist(playlistId, targetSong.id)
                playlistTargetSong = null
            },
            onCreatePlaylist = { newName ->
                viewModel.createPlaylistWithSong(newName, targetSong.id)
                playlistTargetSong = null
            },
        )
    }

    deleteFileConfirmJob?.let { targetJob ->
        AlertDialog(
            onDismissRequest = { deleteFileConfirmJob = null },
            containerColor = FsxColors.ElevatedSurface,
            title = { Text("Delete Downloaded File?", color = Color.White) },
            text = {
                Text(
                    "This permanently deletes \"${targetJob.title}\" (${targetJob.outputPath ?: "Music/FSX"}) from device storage and removes it from your FSX library.",
                    style = MaterialTheme.typography.bodySmall,
                    color = FsxColors.TextSecondary,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deleteOwnedDownloadFile(targetJob.id)
                        deleteFileConfirmJob = null
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = FsxColors.Error,
                        contentColor = Color.White,
                    ),
                ) {
                    Text("Delete File")
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteFileConfirmJob = null }) {
                    Text("Cancel", color = FsxColors.TextSecondary)
                }
            },
        )
    }
}

@Composable
private fun DownloadSectionTitle(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
        color = FsxColors.TextPrimary,
        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
    )
}

@Composable
internal fun ManagedDownloadCard(
    job: DownloadJob,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onDelete: () -> Unit,
    onPlayNow: () -> Unit,
    onPlayNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onOpenFile: (() -> Unit)? = null,
    onDeleteOwnedFile: (() -> Unit)? = null,
) {
    var showMenu by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (job.status == DownloadStatus.COMPLETED) Modifier.clickable(onClick = onPlayNow) else Modifier),
        colors = CardDefaults.cardColors(containerColor = FsxColors.ElevatedSurface),
        shape = RoundedCornerShape(12.dp),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(FsxColors.CardSurface),
                ) {
                    AsyncImage(
                        model = ArtworkUtils.resolveArtworkUri(job.artworkUrl),
                        contentDescription = job.title,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                        error = rememberAsyncImagePainter(ArtworkUtils.DEFAULT_ARTWORK_URI),
                        fallback = rememberAsyncImagePainter(ArtworkUtils.DEFAULT_ARTWORK_URI),
                    )
                }

                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 12.dp),
                ) {
                    Text(
                        job.title,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        buildString {
                            append(job.artist)
                            if (!job.album.isNullOrBlank()) append(" • ${job.album}")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = FsxColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val metaLine = buildString {
                        append(job.sourcePlatform ?: job.provider)
                        append(" • ")
                        append(job.status.label)
                        if (job.status == DownloadStatus.DOWNLOADING || job.status == DownloadStatus.PAUSED) {
                            if (job.bytesTotal > 0L) {
                                append(" • ${job.bytesDone.formatFileSize()} / ${job.bytesTotal.formatFileSize()}")
                            } else if (job.bytesDone > 0L) {
                                append(" • ${job.bytesDone.formatFileSize()}")
                            }
                            if (job.transferSpeedBps > 0L && job.status == DownloadStatus.DOWNLOADING) {
                                append(" • ${job.transferSpeedBps.formatFileSize()}/s")
                            }
                            job.etaSeconds?.let { if (job.status == DownloadStatus.DOWNLOADING) append(" • ${it}s") }
                        } else if (job.status == DownloadStatus.COMPLETED && !job.fileFormat.isNullOrBlank()) {
                            append(" • ${job.fileFormat.uppercase()}")
                            if (job.bytesTotal > 0L) append(" • ${job.bytesTotal.formatFileSize()}")
                        }
                    }
                    Text(
                        metaLine,
                        style = MaterialTheme.typography.labelSmall,
                        color = when (job.status) {
                            DownloadStatus.COMPLETED -> FsxColors.EmeraldAccent
                            DownloadStatus.FAILED -> FsxColors.Error
                            DownloadStatus.PAUSED -> FsxColors.Warning
                            else -> FsxColors.TextTertiary
                        },
                        maxLines = 2,
                    )
                }

                // Controls
                when {
                    job.status == DownloadStatus.PAUSED -> {
                        IconButton(onClick = onResume, modifier = Modifier.size(40.dp)) {
                            Icon(Icons.Filled.PlayArrow, "Resume", tint = FsxColors.EmeraldAccent)
                        }
                        IconButton(onClick = onCancel, modifier = Modifier.size(40.dp)) {
                            Icon(Icons.Filled.Clear, "Cancel", tint = FsxColors.TextTertiary)
                        }
                    }
                    job.status.isActive -> {
                        if (job.status == DownloadStatus.DOWNLOADING && job.canResume) {
                            IconButton(onClick = onPause, modifier = Modifier.size(40.dp)) {
                                Icon(Icons.Filled.Pause, "Pause", tint = FsxColors.ControlActive)
                            }
                        }
                        IconButton(onClick = onCancel, modifier = Modifier.size(40.dp)) {
                            Icon(Icons.Filled.Clear, "Cancel", tint = FsxColors.TextTertiary)
                        }
                    }
                    job.status == DownloadStatus.FAILED || job.status == DownloadStatus.CANCELLED -> {
                        IconButton(onClick = onRetry, modifier = Modifier.size(40.dp)) {
                            Icon(Icons.Filled.Refresh, "Retry", tint = FsxColors.EmeraldAccent)
                        }
                        IconButton(onClick = onDelete, modifier = Modifier.size(40.dp)) {
                            Icon(Icons.Filled.Delete, "Delete", tint = FsxColors.TextTertiary)
                        }
                    }
                    job.status == DownloadStatus.COMPLETED -> {
                        IconButton(onClick = onPlayNow, modifier = Modifier.size(40.dp)) {
                            Icon(Icons.Filled.PlayArrow, "Play Now", tint = FsxColors.EmeraldAccent)
                        }
                        Box {
                            IconButton(onClick = { showMenu = true }, modifier = Modifier.size(40.dp)) {
                                Icon(Icons.Filled.MoreVert, "More actions", tint = FsxColors.TextSecondary)
                            }
                            DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                                DropdownMenuItem(
                                    text = { Text("Play Now") },
                                    leadingIcon = { Icon(Icons.Filled.PlayArrow, null) },
                                    onClick = { showMenu = false; onPlayNow() },
                                )
                                DropdownMenuItem(
                                    text = { Text("Play Next") },
                                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.QueueMusic, null) },
                                    onClick = { showMenu = false; onPlayNext() },
                                )
                                DropdownMenuItem(
                                    text = { Text("Add to Queue") },
                                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.QueueMusic, null) },
                                    onClick = { showMenu = false; onAddToQueue() },
                                )
                                DropdownMenuItem(
                                    text = { Text("Add to Playlist") },
                                    leadingIcon = { Icon(Icons.AutoMirrored.Filled.PlaylistAdd, null) },
                                    onClick = { showMenu = false; onAddToPlaylist() },
                                )
                                if (onOpenFile != null) {
                                    DropdownMenuItem(
                                        text = { Text("Open Audio File") },
                                        leadingIcon = { Icon(Icons.Filled.FolderOpen, null) },
                                        onClick = { showMenu = false; onOpenFile() },
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text("Remove from History") },
                                    leadingIcon = { Icon(Icons.Filled.Clear, null) },
                                    onClick = { showMenu = false; onDelete() },
                                )
                                if (onDeleteOwnedFile != null && !job.mediaStoreUri.isNullOrBlank()) {
                                    DropdownMenuItem(
                                        text = { Text("Delete File from Storage", color = FsxColors.Error) },
                                        leadingIcon = { Icon(Icons.Filled.Delete, null, tint = FsxColors.Error) },
                                        onClick = { showMenu = false; onDeleteOwnedFile() },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (job.status.isRunning) {
                Spacer(Modifier.height(6.dp))
                if (job.isIndeterminate || job.status != DownloadStatus.DOWNLOADING) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = FsxColors.EmeraldAccent,
                        trackColor = FsxColors.ProgressTrack,
                    )
                } else {
                    LinearProgressIndicator(
                        progress = { job.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = FsxColors.EmeraldAccent,
                        trackColor = FsxColors.ProgressTrack,
                    )
                }
            }

            if (job.status == DownloadStatus.COMPLETED && !job.outputPath.isNullOrBlank()) {
                val pathLine = buildString {
                    append(job.outputPath)
                    if (!job.processingSummary.isNullOrBlank()) append(" • ${job.processingSummary}")
                }
                Text(
                    pathLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = FsxColors.TextTertiary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }

            if (!job.errorMessage.isNullOrBlank()) {
                Text(
                    job.errorMessage,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (job.metadataIncomplete) FsxColors.Warning else FsxColors.Error,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

@Composable
internal fun DirectUrlImportDialog(
    onDismiss: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    var urlInput by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = FsxColors.ElevatedSurface,
        title = { Text("Import Direct HTTPS Audio", color = Color.White) },
        text = {
            Column {
                Text(
                    "Paste a direct HTTPS URL to an authorized MP3, FLAC, M4A, OGG, OPUS, or WAV file.",
                    style = MaterialTheme.typography.bodySmall,
                    color = FsxColors.TextSecondary,
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = { urlInput = it },
                    placeholder = { Text("https://example.com/track.mp3") },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = FsxColors.EmeraldAccent,
                        unfocusedBorderColor = FsxColors.ControlDimmed,
                    ),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSubmit(urlInput) },
                enabled = urlInput.trim().startsWith("https://", ignoreCase = true),
                colors = ButtonDefaults.buttonColors(
                    containerColor = FsxColors.EmeraldAccent,
                    contentColor = FsxColors.Black,
                ),
            ) {
                Text("Verify & Download")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = FsxColors.TextSecondary)
            }
        },
    )
}

@Composable
internal fun AddToPlaylistDialog(
    song: Song,
    playlists: List<Playlist>,
    onDismiss: () -> Unit,
    onSelectPlaylist: (Long) -> Unit,
    onCreatePlaylist: (String) -> Unit,
) {
    var newName by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = FsxColors.ElevatedSurface,
        title = { Text("Add \"${song.title}\" to Playlist", color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (playlists.isNotEmpty()) {
                    playlists.forEach { pl ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .background(FsxColors.CardSurface)
                                .clickable { onSelectPlaylist(pl.id) }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(pl.name, color = Color.White, style = MaterialTheme.typography.bodyMedium)
                            Text("${pl.songCount} songs", color = FsxColors.TextTertiary, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text("Or create new playlist", fontSize = 12.sp) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        focusedBorderColor = FsxColors.EmeraldAccent,
                        unfocusedBorderColor = FsxColors.ControlDimmed,
                    ),
                )
            }
        },
        confirmButton = {
            if (newName.isNotBlank()) {
                Button(
                    onClick = { onCreatePlaylist(newName.trim()) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = FsxColors.EmeraldAccent,
                        contentColor = FsxColors.Black,
                    ),
                ) {
                    Text("Create & Add")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Close", color = FsxColors.TextSecondary)
            }
        },
    )
}

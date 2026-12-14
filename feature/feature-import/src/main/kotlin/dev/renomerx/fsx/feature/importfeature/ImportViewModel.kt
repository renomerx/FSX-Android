/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.feature.importfeature

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.database.dao.DownloadJobDao
import dev.renomerx.fsx.core.database.entity.DownloadJobEntity
import dev.renomerx.fsx.core.model.Playlist
import dev.renomerx.fsx.core.model.Song
import dev.renomerx.fsx.core.scanner.download.DownloadJobState
import dev.renomerx.fsx.core.scanner.download.DownloadRepository
import dev.renomerx.fsx.core.scanner.download.DownloadRequest
import dev.renomerx.fsx.core.scanner.repository.PlaylistRepository
import dev.renomerx.fsx.core.scanner.repository.SongRepository
import dev.renomerx.fsx.core.scanner.storage.FsxStorageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class DownloadJob(
    val id                 : String,
    val title              : String,
    val artist             : String,
    val album              : String?,
    val artworkUrl         : String?,
    val status             : DownloadStatus,
    val progress           : Float,
    val bytesDone          : Long,
    val bytesTotal         : Long,
    val transferSpeedBps   : Long = 0L,
    val etaSeconds         : Int? = null,
    val errorMessage       : String?,
    val errorCode          : String? = null,
    val outputPath         : String?,
    val mediaStoreUri      : String? = null,
    val createdAt          : Long,
    val provider           : String = "local",
    val sourceTrackId      : String? = null,
    val fileFormat         : String? = null,
    val canResume          : Boolean = false,
    val metadataIncomplete : Boolean = false,
    val metadataProvenance : String? = null,
    val isrc               : String? = null,
    val recordingVersion   : String? = null,
    val processingSummary  : String? = null,
    val sourcePlatform     : String? = null,
) {
    val isIndeterminate: Boolean get() = bytesTotal <= 0L && status == DownloadStatus.DOWNLOADING
}

enum class DownloadStatus(val label: String) {
    QUEUED("Queued"),
    IDENTIFYING_TRACK("Identifying track"),
    FETCHING_METADATA("Fetching metadata"),
    MATCHING_RECORDING("Matching recording"),
    RESOLVING_AUDIO("Resolving audio"),
    DOWNLOADING("Downloading"),
    PAUSED("Paused"),
    VERIFYING_AUDIO("Verifying audio"),
    PROCESSING_AUDIO("Processing audio"),
    EMBEDDING_METADATA("Embedding metadata"),
    SAVING_TO_STORAGE("Saving to Music/FSX"),
    SYNCHRONIZING_LIBRARY("Syncing library"),
    COMPLETED("Completed"),
    FAILED("Failed"),
    CANCELLED("Cancelled");

    val isRunning: Boolean
        get() = this != QUEUED && this != PAUSED && !isTerminal

    val isActive: Boolean
        get() = !isTerminal

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED
}

internal fun DownloadJobState.toUiStatus(): DownloadStatus = when (this) {
    DownloadJobState.QUEUED -> DownloadStatus.QUEUED
    DownloadJobState.IDENTIFYING_TRACK -> DownloadStatus.IDENTIFYING_TRACK
    DownloadJobState.FETCHING_METADATA -> DownloadStatus.FETCHING_METADATA
    DownloadJobState.MATCHING_RECORDING -> DownloadStatus.MATCHING_RECORDING
    DownloadJobState.RESOLVING_AUDIO -> DownloadStatus.RESOLVING_AUDIO
    DownloadJobState.DOWNLOADING -> DownloadStatus.DOWNLOADING
    DownloadJobState.PAUSED -> DownloadStatus.PAUSED
    DownloadJobState.VERIFYING_AUDIO -> DownloadStatus.VERIFYING_AUDIO
    DownloadJobState.PROCESSING_AUDIO -> DownloadStatus.PROCESSING_AUDIO
    DownloadJobState.EMBEDDING_METADATA -> DownloadStatus.EMBEDDING_METADATA
    DownloadJobState.SAVING_TO_STORAGE -> DownloadStatus.SAVING_TO_STORAGE
    DownloadJobState.SYNCHRONIZING_LIBRARY -> DownloadStatus.SYNCHRONIZING_LIBRARY
    DownloadJobState.COMPLETED -> DownloadStatus.COMPLETED
    DownloadJobState.FAILED -> DownloadStatus.FAILED
    DownloadJobState.CANCELLED -> DownloadStatus.CANCELLED
}

internal fun DownloadJobEntity.toUiDomainJob() = DownloadJob(
    id = id,
    title = title,
    artist = artist,
    album = album,
    artworkUrl = artworkUrl,
    status = DownloadJobState.fromRaw(status).toUiStatus(),
    progress = progress,
    bytesDone = bytesDone,
    bytesTotal = bytesTotal,
    transferSpeedBps = transferSpeedBps,
    etaSeconds = etaSeconds,
    errorMessage = errorMessage,
    errorCode = errorCode,
    outputPath = outputPath,
    mediaStoreUri = mediaStoreUri,
    createdAt = createdAt,
    provider = provider,
    sourceTrackId = sourceTrackId,
    fileFormat = fileFormat,
    canResume = canResume,
    metadataIncomplete = metadataIncomplete,
    metadataProvenance = metadataProvenance,
    isrc = isrc,
    recordingVersion = recordingVersion,
    processingSummary = processingSummary,
    sourcePlatform = sourcePlatform,
)

data class ImportUiState(
    val query          : String                         = "",
    val storageInfo    : FsxStorageManager.StorageInfo? = null,
    val isImporting    : Boolean                        = false,
    val statusNotice   : String?                        = null,
    val error          : String?                        = null,
)

@HiltViewModel
class ImportViewModel @Inject constructor(
    private val storageManager    : FsxStorageManager,
    private val downloadRepository: DownloadRepository,
    private val songRepository    : SongRepository,
    private val playlistRepository: PlaylistRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ImportUiState())
    val uiState: StateFlow<ImportUiState> = _uiState.asStateFlow()

    val jobs: StateFlow<List<DownloadJob>> = downloadRepository
        .observeAllJobs()
        .map { entities -> entities.map { it.toUiDomainJob() } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val playlists: StateFlow<List<Playlist>> = playlistRepository
        .observePlaylists()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        refreshStorageInfo()
    }

    fun refreshStorageInfo() {
        viewModelScope.launch(Dispatchers.IO) {
            storageManager.cleanupTempFiles()
            val info = storageManager.getStorageInfo()
            _uiState.update { it.copy(storageInfo = info) }
        }
    }

    fun importLocalUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isImporting = true, error = null, statusNotice = null) }
            val result = withContext(Dispatchers.IO) {
                downloadRepository.importLocalAudioUris(uris)
            }
            when (result) {
                is FsxResult.Success -> {
                    refreshStorageInfo()
                    _uiState.update {
                        it.copy(
                            isImporting = false,
                            statusNotice = "Imported ${result.data} audio file(s) into Music/FSX and library.",
                        )
                    }
                }
                is FsxResult.Error -> {
                    _uiState.update { it.copy(isImporting = false, error = result.userMessage()) }
                }
                is FsxResult.Loading -> Unit
            }
        }
    }

    fun pauseJob(jobId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            when (val res = downloadRepository.pauseJob(jobId)) {
                is FsxResult.Error -> _uiState.update { it.copy(error = res.userMessage()) }
                else -> Unit
            }
        }
    }

    fun resumeJob(jobId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            when (val res = downloadRepository.resumeJob(jobId)) {
                is FsxResult.Error -> _uiState.update { it.copy(error = res.userMessage()) }
                else -> Unit
            }
        }
    }

    fun retryJob(jobId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            when (val res = downloadRepository.retryJob(jobId)) {
                is FsxResult.Error -> _uiState.update { it.copy(error = res.userMessage()) }
                else -> Unit
            }
        }
    }

    fun cancelJob(jobId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            downloadRepository.cancelJob(jobId)
        }
    }

    fun deleteJob(jobId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            downloadRepository.deleteJob(jobId)
            refreshStorageInfo()
        }
    }

    fun deleteOwnedDownloadFile(jobId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            when (val res = downloadRepository.deleteOwnedDownloadFile(jobId)) {
                is FsxResult.Success -> {
                    refreshStorageInfo()
                    _uiState.update { it.copy(statusNotice = "Deleted downloaded file from Music/FSX and library.") }
                }
                is FsxResult.Error -> _uiState.update { it.copy(error = res.userMessage()) }
                is FsxResult.Loading -> Unit
            }
        }
    }

    fun clearCompleted() {
        viewModelScope.launch(Dispatchers.IO) {
            downloadRepository.clearCompleted()
            refreshStorageInfo()
        }
    }

    fun resolveSongForJob(job: DownloadJob, onResolved: (Song) -> Unit) {
        viewModelScope.launch {
            val found = withContext(Dispatchers.IO) {
                val all = songRepository.getAllSongs().first()
                all.firstOrNull {
                    (!job.mediaStoreUri.isNullOrBlank() && it.contentUri == job.mediaStoreUri) ||
                        (!job.outputPath.isNullOrBlank() && it.filePath == job.outputPath)
                } ?: songRepository.findMatchingLocalSong(
                    title = job.title,
                    artist = job.artist,
                    isrc = job.isrc,
                    sourceProvider = job.provider,
                    sourceTrackId = job.sourceTrackId,
                )
            }
            if (found != null) {
                onResolved(found)
            } else {
                _uiState.update { it.copy(error = "Song is not yet indexed in local library; tap Scan Library if moved externally.") }
            }
        }
    }

    fun addSongToPlaylist(playlistId: Long, songId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            when (val res = playlistRepository.addSongToPlaylist(playlistId, songId)) {
                is FsxResult.Success -> _uiState.update {
                    it.copy(statusNotice = if (res.data) "Added to playlist." else "Song already in playlist.")
                }
                is FsxResult.Error -> _uiState.update { it.copy(error = res.userMessage()) }
                is FsxResult.Loading -> Unit
            }
        }
    }

    fun createPlaylistWithSong(name: String, songId: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            when (val res = playlistRepository.createPlaylist(name, initialSongIds = listOf(songId))) {
                is FsxResult.Success -> _uiState.update { it.copy(statusNotice = "Created playlist '$name'.") }
                is FsxResult.Error -> _uiState.update { it.copy(error = res.userMessage()) }
                is FsxResult.Loading -> Unit
            }
        }
    }

    fun dismissBanner() {
        _uiState.update { it.copy(error = null, statusNotice = null) }
    }
}

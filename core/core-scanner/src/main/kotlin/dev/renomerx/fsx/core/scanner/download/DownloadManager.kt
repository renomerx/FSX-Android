/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.scanner.download

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.database.FsxDatabase
import dev.renomerx.fsx.core.database.dao.DownloadJobDao
import dev.renomerx.fsx.core.database.dao.SongDao
import dev.renomerx.fsx.core.database.entity.DownloadJobEntity
import dev.renomerx.fsx.core.datastore.DuplicatePolicy
import dev.renomerx.fsx.core.datastore.FsxPreferences
import dev.renomerx.fsx.core.datastore.StorageOrganizationMode
import dev.renomerx.fsx.core.provider.ExternalTrackIdentifier
import dev.renomerx.fsx.core.provider.NoBundledExtractionRuntime
import dev.renomerx.fsx.core.provider.PermittedExtractionAdapter
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.provider.SpotifyLinkParser
import dev.renomerx.fsx.core.scanner.metadata.AudioMetadataEngine
import dev.renomerx.fsx.core.scanner.metadata.AudioTagData
import dev.renomerx.fsx.core.scanner.metadata.MetadataMerger
import dev.renomerx.fsx.core.scanner.storage.FsxStorageManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import timber.log.Timber
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

data class DownloadRequest(
    val title        : String,
    val artist       : String,
    val album        : String?,
    val artworkUrl   : String?,
    val downloadUrl  : String,
    val providerName : String,
    val sourceTrackId: String? = null,
    val fileFormatHint: String? = null,
    val attribution  : String? = null,
    val albumArtist  : String? = null,
    val trackNumber  : Int? = null,
    val discNumber   : Int? = null,
    val year         : Int? = null,
    val releaseDate  : String? = null,
    val genre        : String? = null,
    val durationMs   : Long? = null,
    val isrc         : String? = null,
    val recordingVersion: String? = null,
    val maxFileSizeMb: Int? = null,
    val allowDuplicate: Boolean = false,
    val executionBackend: String? = null,
    val selectedFormatId: String? = null,
    val sourcePlatform: String? = null,
)

interface DownloadRepository {
    fun observeAllJobs(): Flow<List<DownloadJobEntity>>
    fun observeActiveJobs(): Flow<List<DownloadJobEntity>>
    suspend fun queueDownload(request: DownloadRequest): FsxResult<String>
    suspend fun pauseJob(jobId: String): FsxResult<Unit>
    suspend fun resumeJob(jobId: String): FsxResult<String>
    suspend fun retryJob(jobId: String): FsxResult<String>
    suspend fun cancelJob(jobId: String)
    suspend fun deleteJob(jobId: String)
    suspend fun deleteOwnedDownloadFile(jobId: String): FsxResult<Unit>
    suspend fun clearCompleted()
    suspend fun reconcileInterruptedJobs()
    suspend fun importLocalAudioUris(uris: List<Uri>): FsxResult<Int>
}

@Singleton
class DownloadManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val downloadJobDao: DownloadJobDao,
    private val songDao: SongDao,
    private val database: FsxDatabase,
    private val storageManager: FsxStorageManager,
    private val preferences: FsxPreferences,
    private val extractionAdapter: PermittedExtractionAdapter = NoBundledExtractionRuntime,
) : DownloadRepository {

    companion object {
        const val DEFAULT_MAX_CONCURRENT_DOWNLOADS = 2
        const val WORK_TAG_DOWNLOAD = "fsx_download"
    }

    override fun observeAllJobs(): Flow<List<DownloadJobEntity>> =
        downloadJobDao.getAllJobs()

    override fun observeActiveJobs(): Flow<List<DownloadJobEntity>> =
        downloadJobDao.getActiveJobs()

    override suspend fun queueDownload(request: DownloadRequest): FsxResult<String> {
        val isTypeTubeRequest = ProviderType.fromStoredName(request.providerName) == ProviderType.TYPE_TUBE
        when (val urlCheck = validateDownloadUrlForProvider(request.providerName, request.downloadUrl)) {
            is FsxResult.Error -> return urlCheck
            is FsxResult.Loading -> return FsxResult.Error("Invalid URL", code = ErrorCode.INVALID_URL)
            is FsxResult.Success -> Unit
        }

        if (!storageManager.hasSufficientSpace(requiredBytes = 5L * 1024L * 1024L)) {
            return FsxResult.Error(
                message = "Insufficient storage space to queue '${request.title}'.",
                code = ErrorCode.INSUFFICIENT_STORAGE,
            )
        }

        val dupPolicy = preferences.duplicatePolicy.first()
        if (!request.allowDuplicate && dupPolicy == DuplicatePolicy.SKIP_EXISTING) {
            val existingByUrl = downloadJobDao.findExistingBySourceUrl(request.downloadUrl)
            if (existingByUrl != null) {
                val state = DownloadJobState.fromRaw(existingByUrl.status)
                if (state.isActive) {
                    return FsxResult.Error(
                        message = "'${request.title}' is already in the download queue.",
                        code = ErrorCode.DUPLICATE_DOWNLOAD,
                    )
                }
                if (state == DownloadJobState.COMPLETED && storageManager.isContentUriReadable(existingByUrl.mediaStoreUri)) {
                    return FsxResult.Error(
                        message = "'${request.title}' is already downloaded.",
                        code = ErrorCode.DUPLICATE_DOWNLOAD,
                    )
                }
            }
            if (!request.sourceTrackId.isNullOrBlank()) {
                val existingByTrack = downloadJobDao.findExistingByProviderTrack(
                    request.providerName,
                    request.sourceTrackId,
                )
                if (existingByTrack != null) {
                    val state = DownloadJobState.fromRaw(existingByTrack.status)
                    if (state.isActive || (state == DownloadJobState.COMPLETED && storageManager.isContentUriReadable(existingByTrack.mediaStoreUri))) {
                        return FsxResult.Error(
                            message = "'${request.title}' is already downloaded or queued.",
                            code = ErrorCode.DUPLICATE_DOWNLOAD,
                        )
                    }
                }
            }
            val existingSong = (!request.isrc.isNullOrBlank()).let { hasIsrc ->
                if (hasIsrc) songDao.findByIsrc(request.isrc!!) else null
            } ?: if (!request.sourceTrackId.isNullOrBlank()) {
                songDao.findBySourceTrack(request.providerName, request.sourceTrackId)
            } else null
            if (existingSong != null && storageManager.isContentUriReadable(existingSong.contentUri)) {
                return FsxResult.Error(
                    message = "'${existingSong.title}' already exists in your local FSX library.",
                    code = ErrorCode.DUPLICATE_DOWNLOAD,
                )
            }
        }

        val jobId = UUID.randomUUID().toString()
        val corrId = jobId.take(8)
        val now = System.currentTimeMillis()
        val tempFile = storageManager.createStagedTempFile(jobId)
        val maxSizeMb = request.maxFileSizeMb ?: preferences.maxDownloadSizeMb.first()
        val convertToMp3 = preferences.convertToMp3Enabled.first() && !preferences.preserveOriginalAudioFormat.first()
        val targetBitrate = if (convertToMp3) preferences.mp3BitrateKbps.first() else null
        val prefContainer = preferences.preferredAudioContainer.first().name
        val procMode = when {
            convertToMp3 || prefContainer == "MP3" -> "CONVERT_MP3"
            prefContainer == "M4A_AAC" -> "CONVERT_M4A"
            prefContainer == "OPUS" -> "CONVERT_OPUS"
            else -> "PRESERVE_ORIGINAL"
        }
        val backend = when {
            isTypeTubeRequest -> "HTTP"
            request.executionBackend != null -> request.executionBackend
            ProviderType.fromStoredName(request.providerName) == ProviderType.EXTRACTOR ||
                SpotifyLinkParser.parse(request.downloadUrl) is ExternalTrackIdentifier.SupportedMediaUrl -> "YTDLP_EXTRACTOR"
            else -> "HTTP"
        }

        downloadJobDao.insert(
            DownloadJobEntity(
                id = jobId,
                title = request.title.trim().ifBlank { "Untitled Track" },
                artist = request.artist.trim().ifBlank { "Unknown Artist" },
                album = request.album?.takeIf { it.isNotBlank() },
                artworkUrl = request.artworkUrl,
                sourceUrl = request.downloadUrl,
                outputPath = null,
                tempPath = tempFile.absolutePath,
                status = DownloadJobState.QUEUED.name,
                progress = 0f,
                createdAt = now,
                provider = request.providerName,
                sourceTrackId = request.sourceTrackId,
                fileFormat = request.fileFormatHint,
                attribution = request.attribution,
                updatedAt = now,
                albumArtist = request.albumArtist,
                trackNumber = request.trackNumber,
                discNumber = request.discNumber,
                releaseYear = request.year,
                releaseDate = request.releaseDate,
                genre = request.genre,
                durationMs = request.durationMs,
                isrc = request.isrc,
                recordingVersion = request.recordingVersion,
                correlationId = corrId,
                processingMode = procMode,
                targetMp3BitrateKbps = targetBitrate,
                executionBackend = backend,
                selectedFormatId = request.selectedFormatId,
                preferredContainer = prefContainer,
                sourcePlatform = request.sourcePlatform,
            )
        )

        enqueueIfCapacityAvailable(jobId, maxSizeMb)
        Timber.d("[$corrId] Queued download $jobId: ${request.title} by ${request.artist} [${request.providerName}]")
        return FsxResult.Success(jobId)
    }

    override suspend fun pauseJob(jobId: String): FsxResult<Unit> {
        val job = downloadJobDao.getJobById(jobId)
            ?: return FsxResult.Error("Download job not found", code = ErrorCode.FILE_NOT_FOUND)
        val state = DownloadJobState.fromRaw(job.status)
        if (!state.isActive) {
            return FsxResult.Error("Cannot pause a finished download", code = ErrorCode.INVALID_FORMAT)
        }
        if (state == DownloadJobState.DOWNLOADING && !job.canResume) {
            return FsxResult.Error(
                "This source does not support HTTP range resume; cancel instead.",
                code = ErrorCode.UNSUPPORTED_TRACK,
            )
        }
        extractionAdapter.cancelExtraction(jobId)
        WorkManager.getInstance(context).cancelUniqueWork("fsx_download_$jobId")
        downloadJobDao.updateProgress(
            id = jobId,
            status = DownloadJobState.PAUSED.name,
            progress = job.progress,
            done = job.bytesDone,
            total = job.bytesTotal,
            speedBps = 0L,
            etaSeconds = null,
        )
        promoteNextQueued()
        return FsxResult.Success(Unit)
    }

    override suspend fun resumeJob(jobId: String): FsxResult<String> {
        val job = downloadJobDao.getJobById(jobId)
            ?: return FsxResult.Error("Download job not found", code = ErrorCode.FILE_NOT_FOUND)
        val state = DownloadJobState.fromRaw(job.status)
        if (state != DownloadJobState.PAUSED) {
            return retryJob(jobId)
        }
        downloadJobDao.updateProgress(
            id = jobId,
            status = DownloadJobState.QUEUED.name,
            progress = job.progress,
            done = job.bytesDone,
            total = job.bytesTotal,
            speedBps = 0L,
            etaSeconds = null,
        )
        val maxSizeMb = preferences.maxDownloadSizeMb.first()
        enqueueIfCapacityAvailable(jobId, maxSizeMb)
        return FsxResult.Success(jobId)
    }

    override suspend fun retryJob(jobId: String): FsxResult<String> {
        val job = downloadJobDao.getJobById(jobId)
            ?: return FsxResult.Error("Download job not found", code = ErrorCode.FILE_NOT_FOUND)

        if (job.publicationCheckpoint == "PUBLISHED" && !job.mediaStoreUri.isNullOrBlank()) {
            // Recover interrupted DB association without re-downloading
            reconcilePublishedJob(job)
            return FsxResult.Success(jobId)
        }

        val url = job.sourceUrl
            ?: return FsxResult.Error("No source URL recorded for retry", code = ErrorCode.INVALID_URL)
        val urlCheck = validateDownloadUrlForProvider(job.provider, url)
        if (urlCheck is FsxResult.Error) return urlCheck

        val now = System.currentTimeMillis()
        downloadJobDao.update(
            job.copy(
                status = DownloadJobState.QUEUED.name,
                progress = 0f,
                errorMessage = null,
                errorCode = null,
                attemptCount = 0,
                retryAfterMs = null,
                updatedAt = now,
            )
        )
        val maxSizeMb = preferences.maxDownloadSizeMb.first()
        enqueueIfCapacityAvailable(jobId, maxSizeMb)
        return FsxResult.Success(jobId)
    }

    private suspend fun enqueueIfCapacityAvailable(jobId: String, maxFileSizeMb: Int) {
        val maxConc = preferences.maxConcurrentDownloads.first().coerceIn(1, 4)
        val wifiOnly = preferences.wifiOnlyDownloads.first()
        val running = downloadJobDao.getRunningCount()
        if (running >= maxConc) {
            Timber.d("Concurrency limit ($maxConc) reached; keeping $jobId QUEUED")
            return
        }
        Enqueuer.enqueueWork(context, jobId, maxFileSizeMb, wifiOnly)
    }

    override suspend fun cancelJob(jobId: String) {
        extractionAdapter.cancelExtraction(jobId)
        WorkManager.getInstance(context).cancelUniqueWork("fsx_download_$jobId")
        val job = downloadJobDao.getJobById(jobId)
        job?.tempPath?.let { path ->
            runCatching { File(path).delete() }
        }
        downloadJobDao.updateStatus(
            id = jobId,
            status = DownloadJobState.CANCELLED.name,
            time = System.currentTimeMillis(),
            path = null,
            error = "Cancelled by user",
            errorCode = ErrorCode.CANCELLED.name,
        )
        promoteNextQueued()
    }

    override suspend fun deleteJob(jobId: String) {
        val job = downloadJobDao.getJobById(jobId)
        val state = job?.status?.let(DownloadJobState::fromRaw)
        if (state?.isActive == true) {
            extractionAdapter.cancelExtraction(jobId)
            WorkManager.getInstance(context).cancelUniqueWork("fsx_download_$jobId")
        }
        job?.tempPath?.let { path -> runCatching { File(path).delete() } }
        downloadJobDao.deleteJob(jobId)
    }

    override suspend fun deleteOwnedDownloadFile(jobId: String): FsxResult<Unit> {
        val job = downloadJobDao.getJobById(jobId)
            ?: return FsxResult.Error("Download record not found.", code = ErrorCode.FILE_NOT_FOUND)
        val uriStr = job.mediaStoreUri
        if (!uriStr.isNullOrBlank()) {
            val matchedSong = songDao.findByContentUriSync(uriStr)
            runCatching {
                context.contentResolver.delete(Uri.parse(uriStr), null, null)
            }.onFailure { err ->
                Timber.w(err, "Could not delete MediaStore file $uriStr")
            }
            if (matchedSong != null) {
                songDao.deleteByIds(listOf(matchedSong.id))
            }
        }
        job.tempPath?.let { path -> runCatching { File(path).delete() } }
        downloadJobDao.deleteJob(jobId)
        return FsxResult.Success(Unit)
    }

    override suspend fun clearCompleted() {
        downloadJobDao.clearCompleted()
    }

    override suspend fun reconcileInterruptedJobs() {
        val interrupted = downloadJobDao.getInterruptedRunningJobs()
        for (job in interrupted) {
            if (job.publicationCheckpoint == "PUBLISHED" &&
                !job.mediaStoreUri.isNullOrBlank() &&
                storageManager.isContentUriReadable(job.mediaStoreUri)
            ) {
                runCatching { reconcilePublishedJob(job) }
                continue
            }
            // Re-queue interrupted active jobs if WorkManager is not running them
            val tempExists = job.tempPath?.let { File(it).exists() } == true
            downloadJobDao.updateProgress(
                id = job.id,
                status = DownloadJobState.QUEUED.name,
                progress = if (tempExists) job.progress else 0f,
                done = if (tempExists) File(job.tempPath!!).length() else 0L,
                total = job.bytesTotal,
                speedBps = 0L,
                etaSeconds = null,
            )
            val maxSizeMb = preferences.maxDownloadSizeMb.first()
            enqueueIfCapacityAvailable(job.id, maxSizeMb)
        }
        val activeTempPaths = downloadJobDao.getInterruptedRunningJobs()
            .mapNotNull { it.tempPath }
            .toSet()
        storageManager.cleanupTempFiles(activeTempPaths)
    }

    override suspend fun importLocalAudioUris(uris: List<Uri>): FsxResult<Int> {
        if (uris.isEmpty()) return FsxResult.Success(0)
        var importedCount = 0
        var lastError: FsxResult.Error? = null
        val orgMode = preferences.storageOrganizationMode.first()

        for (uri in uris) {
            val jobId = UUID.randomUUID().toString()
            val tempFile = storageManager.createStagedTempFile(jobId)
            val displayName = queryDisplayName(uri) ?: "Imported Audio"
            val now = System.currentTimeMillis()

            try {
                val copiedBytes = storageManager.copyUriToStagedTemp(uri, tempFile)
                if (copiedBytes < 1024L) {
                    throw IllegalArgumentException("Selected file is empty or too small")
                }
                val formatRes = AudioFormatValidator.inspectFile(tempFile, urlHint = displayName)
                val validated = when (formatRes) {
                    is FsxResult.Success -> formatRes.data
                    is FsxResult.Error -> {
                        lastError = formatRes
                        tempFile.delete()
                        continue
                    }
                    is FsxResult.Loading -> continue
                }

                val inspected = AudioMetadataEngine.inspectFile(tempFile, validated.extension, context)
                if (!inspected.technical.isPlayableStream) {
                    lastError = FsxResult.Error("Selected file '$displayName' is corrupted or unreadable.", code = ErrorCode.CORRUPT_MEDIA)
                    tempFile.delete()
                    continue
                }

                val sha256 = AudioMetadataEngine.computeSha256(tempFile)
                val existingSong = songDao.findByContentSha256Sync(sha256)
                if (existingSong != null && storageManager.isContentUriReadable(existingSong.contentUri)) {
                    lastError = FsxResult.Error("'${existingSong.title}' is already in your library.", code = ErrorCode.DUPLICATE_DOWNLOAD)
                    tempFile.delete()
                    continue
                }

                val fallbackTitle = displayName.substringBeforeLast('.').ifBlank { "Imported Track" }
                val (mergedTags, provenance) = MetadataMerger.merge(
                    existing = inspected.tags,
                    provider = AudioTagData(title = fallbackTitle, artist = "Unknown Artist"),
                    providerLabel = "Local File",
                )

                val finalTitle = mergedTags.title ?: fallbackTitle
                val finalArtist = mergedTags.artist ?: "Unknown Artist"

                val publication = storageManager.publishAudioFile(
                    tempFile = tempFile,
                    title = finalTitle,
                    artist = finalArtist,
                    album = mergedTags.album,
                    albumArtist = mergedTags.albumArtist,
                    trackNumber = mergedTags.trackNumber,
                    year = mergedTags.year,
                    genre = mergedTags.genre,
                    durationMs = inspected.technical.durationMs,
                    extension = validated.extension,
                    mimeType = validated.mimeType,
                    organizationMode = orgMode,
                )

                val cachedArtPath = mergedTags.artwork?.let { art ->
                    AudioMetadataEngine.saveArtworkToBoundedCache(context.cacheDir, sha256, art.bytes)?.absolutePath
                }

                IncrementalLibrarySynchronizer.upsertPublishedTrack(
                    context = context,
                    db = database,
                    publication = publication,
                    inspected = inspected,
                    tags = mergedTags,
                    providerName = "LOCAL_IMPORT",
                    sourceTrackId = sha256.take(16),
                    contentSha256 = sha256,
                    offlineArtworkPath = cachedArtPath,
                )

                downloadJobDao.insert(
                    DownloadJobEntity(
                        id = jobId,
                        title = finalTitle,
                        artist = finalArtist,
                        album = mergedTags.album,
                        artworkUrl = cachedArtPath?.let { Uri.fromFile(File(it)).toString() },
                        sourceUrl = uri.toString(),
                        outputPath = publication.displayPath,
                        tempPath = null,
                        status = DownloadJobState.COMPLETED.name,
                        progress = 1f,
                        bytesDone = copiedBytes,
                        bytesTotal = copiedBytes,
                        createdAt = now,
                        completedAt = System.currentTimeMillis(),
                        provider = "LOCAL_IMPORT",
                        sourceTrackId = sha256.take(16),
                        mimeType = validated.mimeType,
                        fileFormat = validated.extension,
                        mediaStoreUri = publication.mediaStoreUri,
                        contentSha256 = sha256,
                        metadataProvenance = provenance,
                        publicationCheckpoint = "SYNCED",
                        updatedAt = System.currentTimeMillis(),
                    )
                )
                importedCount++
            } catch (e: Exception) {
                runCatching { tempFile.delete() }
                Timber.e(e, "Local SAF import failed for $displayName")
                lastError = FsxResult.Error(e.message ?: "Failed to import '$displayName'", cause = e, code = ErrorCode.CORRUPT_MEDIA)
            }
        }

        return if (importedCount > 0) {
            FsxResult.Success(importedCount)
        } else {
            lastError ?: FsxResult.Error("No valid audio files imported.", code = ErrorCode.INVALID_FORMAT)
        }
    }

    private suspend fun reconcilePublishedJob(job: DownloadJobEntity) {
        val uri = job.mediaStoreUri ?: return
        if (!storageManager.isContentUriReadable(uri)) return
        val publication = dev.renomerx.fsx.core.scanner.storage.PublicationResult(
            mediaStoreUri = uri,
            displayPath = job.outputPath ?: uri,
            relativePath = "Music/FSX/",
            fileName = (job.outputPath ?: "track.${job.fileFormat ?: "mp3"}").substringAfterLast('/'),
            byteSize = job.bytesTotal.coerceAtLeast(job.bytesDone),
        )
        val inspected = dev.renomerx.fsx.core.scanner.metadata.InspectedAudioFile(
            technical = dev.renomerx.fsx.core.scanner.metadata.AudioTechnicalInfo(
                containerFormat = job.fileFormat ?: "mp3",
                mimeType = job.mimeType ?: "audio/mpeg",
                codec = job.fileFormat ?: "mp3",
                durationMs = job.durationMs,
                fileSizeBytes = publication.byteSize,
            ),
            tags = AudioTagData(
                title = job.title,
                artist = job.artist,
                album = job.album,
                albumArtist = job.albumArtist,
                trackNumber = job.trackNumber,
                discNumber = job.discNumber,
                year = job.releaseYear,
                releaseDate = job.releaseDate,
                genre = job.genre,
                isrc = job.isrc,
                recordingVersion = job.recordingVersion,
                provenance = job.metadataProvenance,
            ),
        )
        IncrementalLibrarySynchronizer.upsertPublishedTrack(
            context = context,
            db = database,
            publication = publication,
            inspected = inspected,
            tags = inspected.tags,
            providerName = job.provider,
            sourceTrackId = job.sourceTrackId,
            contentSha256 = job.contentSha256,
            offlineArtworkPath = null,
        )
        downloadJobDao.updateStatus(
            id = job.id,
            status = DownloadJobState.COMPLETED.name,
            time = System.currentTimeMillis(),
            path = publication.displayPath,
            error = null,
            errorCode = null,
            mediaStoreUri = uri,
            mimeType = job.mimeType,
            fileFormat = job.fileFormat,
        )
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    internal suspend fun promoteNextQueued() {
        val maxConc = preferences.maxConcurrentDownloads.first().coerceIn(1, 4)
        val wifiOnly = preferences.wifiOnlyDownloads.first()
        Enqueuer.promoteNextQueued(context, downloadJobDao, maxConc, wifiOnly)
    }

    internal object Enqueuer {
        fun enqueueWork(
            context: Context,
            jobId: String,
            maxFileSizeMb: Int,
            wifiOnly: Boolean = false,
            initialDelaySeconds: Long = 0L,
        ) {
            val netType = if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
            val builder = OneTimeWorkRequestBuilder<DownloadWorker>()
                .addTag(WORK_TAG_DOWNLOAD)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(netType)
                        .setRequiresStorageNotLow(true)
                        .build()
                )
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    15L,
                    TimeUnit.SECONDS,
                )
                .setInputData(
                    Data.Builder()
                        .putString(DownloadWorker.KEY_JOB_ID, jobId)
                        .putInt(DownloadWorker.KEY_MAX_SIZE_MB, maxFileSizeMb)
                        .build()
                )
            if (initialDelaySeconds > 0L) {
                builder.setInitialDelay(initialDelaySeconds, TimeUnit.SECONDS)
            }

            WorkManager.getInstance(context).enqueueUniqueWork(
                "fsx_download_$jobId",
                ExistingWorkPolicy.REPLACE,
                builder.build(),
            )
        }

        suspend fun promoteNextQueued(
            context: Context,
            dao: DownloadJobDao,
            maxConcurrent: Int = DEFAULT_MAX_CONCURRENT_DOWNLOADS,
            wifiOnly: Boolean = false,
            maxFileSizeMb: Int = 150,
        ) {
            val running = dao.getRunningCount()
            if (running >= maxConcurrent) return
            val next = dao.getNextQueuedJob() ?: return
            enqueueWork(context, next.id, maxFileSizeMb, wifiOnly)
        }
    }
}

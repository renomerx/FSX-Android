/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * DownloadWorker — Persistent, hardened WorkManager worker for authorized downloads.
 *
 * Lifecycle:
 *   QUEUED -> RESOLVING_TRACK -> RESOLVING_SOURCE -> FETCHING_METADATA -> DOWNLOADING
 *   -> VERIFYING_AUDIO -> PROCESSING_METADATA -> SAVING -> IMPORTING -> COMPLETED | FAILED | CANCELLED | PAUSED
 */
package dev.renomerx.fsx.core.scanner.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.renomerx.fsx.core.common.extensions.formatFileSize
import dev.renomerx.fsx.core.common.extensions.redactUrlForLogs
import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.database.FsxDatabase
import dev.renomerx.fsx.core.database.dao.DownloadJobDao
import dev.renomerx.fsx.core.database.entity.DownloadJobEntity
import dev.renomerx.fsx.core.datastore.ArtworkQualityPreference
import dev.renomerx.fsx.core.datastore.FsxPreferences
import dev.renomerx.fsx.core.datastore.StorageOrganizationMode
import dev.renomerx.fsx.core.provider.AudioSourceProvider
import dev.renomerx.fsx.core.provider.PermittedExtractionAdapter
import dev.renomerx.fsx.core.provider.ProviderRegistry
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.provider.TypeTubeSourceUrlPolicy
import dev.renomerx.fsx.core.provider.RuntimeInitState
import dev.renomerx.fsx.core.scanner.metadata.AudioMetadataEngine
import dev.renomerx.fsx.core.scanner.metadata.AudioProcessingEngine
import dev.renomerx.fsx.core.scanner.metadata.AudioProcessingMode
import dev.renomerx.fsx.core.scanner.metadata.AudioTagData
import dev.renomerx.fsx.core.scanner.metadata.MetadataMerger
import dev.renomerx.fsx.core.scanner.storage.FsxStorageManager
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream

@EntryPoint
@InstallIn(SingletonComponent::class)
interface DownloadWorkerEntryPoint {
    fun providerRegistry(): ProviderRegistry
    fun extractionAdapter(): PermittedExtractionAdapter
    fun preferences(): FsxPreferences
    fun database(): FsxDatabase
    fun storageManager(): FsxStorageManager
}

class DownloadWorker(
    context: Context,
    params : WorkerParameters,
) : CoroutineWorker(context, params) {

    companion object {
        const val KEY_JOB_ID = "job_id"
        const val KEY_MAX_SIZE_MB = "max_size_mb"
        private const val CHANNEL_ID = "fsx_downloads"
        private const val PROGRESS_THROTTLE_MS = 250L
        private const val PROGRESS_MIN_DELTA = 0.02f
        private const val BUFFER_BYTES = 16_384

        private val sharedClient: HttpClient by lazy {
            HttpClient(OkHttp) {
                followRedirects = false
                install(HttpTimeout) {
                    connectTimeoutMillis = 15_000
                    socketTimeoutMillis = 30_000
                    requestTimeoutMillis = 300_000
                }
            }
        }
    }

    private fun entryPoint(): DownloadWorkerEntryPoint? = runCatching {
        EntryPointAccessors.fromApplication(applicationContext, DownloadWorkerEntryPoint::class.java)
    }.getOrNull()

    override suspend fun doWork(): Result {
        val jobId = inputData.getString(KEY_JOB_ID) ?: return Result.failure()
        val maxSizeMb = inputData.getInt(KEY_MAX_SIZE_MB, 150).coerceIn(10, 2048)
        val maxBytes = maxSizeMb.toLong() * 1024L * 1024L

        val ep = entryPoint()
        val db = ep?.database() ?: FsxDatabase.getDatabase(applicationContext)
        val jobDao = db.downloadJobDao()
        val storageManager = ep?.storageManager() ?: FsxStorageManager(applicationContext)
        val prefs = ep?.preferences()
        val registry = ep?.providerRegistry()
        val extractionAdapter = ep?.extractionAdapter()

        val job = jobDao.getJobById(jobId) ?: run {
            Timber.e("Download job $jobId not found")
            return Result.failure()
        }

        val currentState = DownloadJobState.fromRaw(job.status)
        if (currentState == DownloadJobState.CANCELLED || currentState == DownloadJobState.PAUSED || isStopped) {
            return Result.success()
        }

        // Recover gracefully if file was already published to MediaStore before crash
        if (job.publicationCheckpoint == "PUBLISHED" &&
            !job.mediaStoreUri.isNullOrBlank() &&
            storageManager.isContentUriReadable(job.mediaStoreUri)
        ) {
            val dummyInspected = AudioMetadataEngine.inspectFile(
                file = job.tempPath?.let(::File)?.takeIf { it.exists() } ?: storageManager.createStagedTempFile(jobId),
                formatHint = job.fileFormat,
                androidContext = applicationContext,
            )
            val pub = dev.renomerx.fsx.core.scanner.storage.PublicationResult(
                mediaStoreUri = job.mediaStoreUri,
                displayPath = job.outputPath ?: job.mediaStoreUri!!,
                relativePath = "Music/FSX/",
                fileName = (job.outputPath ?: "track.${job.fileFormat ?: "mp3"}").substringAfterLast('/'),
                byteSize = job.bytesTotal.coerceAtLeast(job.bytesDone),
            )
            IncrementalLibrarySynchronizer.upsertPublishedTrack(
                context = applicationContext,
                db = db,
                publication = pub,
                inspected = dummyInspected,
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
                providerName = job.provider,
                sourceTrackId = job.sourceTrackId,
                contentSha256 = job.contentSha256,
                offlineArtworkPath = null,
            )
            jobDao.updateStatus(
                id = jobId,
                status = DownloadJobState.COMPLETED.name,
                time = System.currentTimeMillis(),
                path = pub.displayPath,
                error = null,
                errorCode = null,
                mediaStoreUri = job.mediaStoreUri,
                mimeType = job.mimeType,
                fileFormat = job.fileFormat,
            )
            return Result.success()
        }

        var initialUrl = job.sourceUrl ?: run {
            jobDao.updateStatus(
                id = jobId,
                status = DownloadJobState.FAILED.name,
                time = System.currentTimeMillis(),
                path = null,
                error = "No download URL provided",
                errorCode = ErrorCode.INVALID_URL.name,
            )
            return Result.failure()
        }

        val isTypeTubeDirectDownload = ProviderType.fromStoredName(job.provider) == ProviderType.TYPE_TUBE
        when (val urlCheck = validateDownloadUrlForProvider(job.provider, initialUrl)) {
            is FsxResult.Error -> {
                jobDao.updateStatus(
                    id = jobId,
                    status = DownloadJobState.FAILED.name,
                    time = System.currentTimeMillis(),
                    path = null,
                    error = urlCheck.userMessage(),
                    errorCode = ErrorCode.INVALID_URL.name,
                )
                return Result.failure()
            }
            else -> Unit
        }

        val corrId = job.correlationId ?: jobId.take(8)
        val tempFile = job.tempPath?.let { File(it) } ?: storageManager.createStagedTempFile(jobId)
        val nextAttempt = job.attemptCount + 1
        jobDao.incrementAttempt(jobId)
        jobDao.updateProgress(jobId, DownloadJobState.RESOLVING_AUDIO.name, 0.02f, job.bytesDone, job.bytesTotal, 0L, null)
        jobDao.updateTempInfo(jobId, job.etag, tempFile.absolutePath, job.canResume)

        val notificationsEnabled = runCatching { prefs?.downloadNotificationsEnabled?.first() }.getOrNull() ?: true
        if (notificationsEnabled) {
            runCatching {
                setForeground(createForegroundInfo(jobId, job.title, job.artist, 0, "Preparing download"))
            }
        }

        val orgMode = runCatching { prefs?.storageOrganizationMode?.first() }.getOrNull()
            ?: StorageOrganizationMode.ARTIST_ALBUM
        val embedTags = runCatching { prefs?.embedArtworkAndTags?.first() }.getOrNull() ?: true
        val autoEnrichMetadata = runCatching { prefs?.autoMetadataEnrichment?.first() }.getOrNull() ?: true
        val artworkQuality = runCatching { prefs?.artworkQualityPreference?.first() }.getOrNull()
            ?: ArtworkQualityPreference.HIGH_RES_600
        val rangeResumeEnabled = runCatching { prefs?.enableHttpRangeResume?.first() }.getOrNull() ?: true
        val autoRetryEnabled = runCatching { prefs?.autoRetryFailedDownloads?.first() }.getOrNull() ?: true
        val autoLibrarySync = runCatching { prefs?.autoLibrarySync?.first() }.getOrNull() ?: true
        val maxConcurrent = runCatching { prefs?.maxConcurrentDownloads?.first() }.getOrNull()
            ?: DownloadManager.DEFAULT_MAX_CONCURRENT_DOWNLOADS
        val wifiOnly = runCatching { prefs?.wifiOnlyDownloads?.first() }.getOrNull() ?: false

        var processedTempFile: File? = null
        var ytdlStageDir: File? = null

        return withContext(Dispatchers.IO) {
            var deleteTempOnExit = true
            var urlRefreshTried = false
            try {
                val useExtractor = shouldUseExtractorForDownload(
                    providerName = job.provider,
                    executionBackend = job.executionBackend,
                    sourceUrl = initialUrl,
                )

                if (useExtractor) {
                    if (extractionAdapter == null) {
                        throw DownloadWorkerException(
                            ErrorCode.RUNTIME_NOT_READY,
                            "Extraction runtime is unavailable in this worker.",
                        )
                    }
                    val stageDir = File(tempFile.parentFile, "ytdl_$jobId").apply { mkdirs() }
                    ytdlStageDir = stageDir
                    return@withContext executeExtractorAcquisition(
                        corrId = corrId,
                        claimedAttempt = nextAttempt,
                        job = job,
                        sourceUrl = initialUrl,
                        stageDir = stageDir,
                        extractionAdapter = extractionAdapter,
                        jobDao = jobDao,
                        storageManager = storageManager,
                        db = db,
                        orgMode = orgMode,
                        embedTags = embedTags && autoEnrichMetadata,
                        artworkQuality = artworkQuality,
                        autoLibrarySync = autoLibrarySync,
                        notificationsEnabled = notificationsEnabled,
                        maxBytes = maxBytes,
                        onProcessedFileCreated = { processedTempFile = it },
                    )
                }

                var targetUrl = initialUrl
                var redirectsRemaining = UrlSecurityValidator.MAX_REDIRECT_HOPS
                var finalResult: Result? = null

                while (finalResult == null) {
                    currentCoroutineContext().ensureActive()
                    val latest = jobDao.getJobById(jobId)
                    if (latest == null || latest.attemptCount != nextAttempt) {
                        Timber.w("[$corrId] Stale worker aborting (claimed attempt=$nextAttempt, active=${latest?.attemptCount})")
                        deleteTempOnExit = false
                        return@withContext Result.success()
                    }

                    val existingBytes = if (rangeResumeEnabled && tempFile.exists()) tempFile.length() else 0L
                    val jobEtag = job.etag
                    val canOfferRange = rangeResumeEnabled && existingBytes > 0L && !jobEtag.isNullOrBlank() && !jobEtag.startsWith("W/")

                    Timber.d("[$corrId] Requesting ${targetUrl.redactUrlForLogs()} (resume=$canOfferRange, offset=$existingBytes)")
                    sharedClient.prepareGet(targetUrl) {
                        if (canOfferRange) {
                            header(HttpHeaders.Range, "bytes=$existingBytes-")
                            header(HttpHeaders.IfRange, jobEtag)
                        }
                    }.execute { response ->
                        val status = response.status

                        if (status.value in 300..399) {
                            if (redirectsRemaining <= 0) {
                                throw DownloadWorkerException(
                                    ErrorCode.INVALID_URL,
                                    "Too many HTTP redirects while resolving media",
                                )
                            }
                            redirectsRemaining--
                            val nextUrlResult = UrlSecurityValidator.resolveAndValidateRedirect(
                                currentUrl = targetUrl,
                                locationHeader = response.headers[HttpHeaders.Location],
                            )
                            when (nextUrlResult) {
                                is FsxResult.Success -> {
                                    val nextUrl = if (isTypeTubeDirectDownload) {
                                        TypeTubeSourceUrlPolicy.validateHttpsPublic(nextUrlResult.data)
                                    } else {
                                        nextUrlResult.data
                                    }
                                    targetUrl = nextUrl ?: throw DownloadWorkerException(
                                        ErrorCode.INVALID_URL,
                                        "TypeTube redirects must remain public HTTPS URLs on port 443.",
                                    )
                                }
                                is FsxResult.Error -> throw DownloadWorkerException(ErrorCode.INVALID_URL, nextUrlResult.message)
                                is FsxResult.Loading -> throw DownloadWorkerException(ErrorCode.INVALID_URL, "Redirect resolution failed")
                            }
                            return@execute
                        }

                        // Handle expired authorized download URL by re-resolving once from source provider
                        if ((status == HttpStatusCode.Unauthorized || status == HttpStatusCode.Forbidden ||
                                status == HttpStatusCode.NotFound || status == HttpStatusCode.Gone) &&
                            !urlRefreshTried &&
                            registry != null &&
                            !job.sourceTrackId.isNullOrBlank()
                        ) {
                            urlRefreshTried = true
                            val freshUrl = tryRefreshSourceUrl(
                                registry = registry,
                                providerName = job.provider,
                                sourceTrackId = job.sourceTrackId!!,
                                refreshQuery = if (isTypeTubeDirectDownload) {
                                    typeTubeDownloadRefreshQuery(job.title, job.artist)
                                } else null,
                            )
                            if (freshUrl != null &&
                                validateDownloadUrlForProvider(job.provider, freshUrl) is FsxResult.Success
                            ) {
                                Timber.i("[$corrId] Re-resolved fresh download URL for ${job.title}")
                                targetUrl = freshUrl
                                redirectsRemaining = UrlSecurityValidator.MAX_REDIRECT_HOPS
                                return@execute
                            }
                        }

                        finalResult = handleMediaResponse(
                            corrId = corrId,
                            claimedAttempt = nextAttempt,
                            job = job,
                            existingBytes = existingBytes,
                            maxBytes = maxBytes,
                            sourceUrl = targetUrl,
                            tempFile = tempFile,
                            response = response,
                            extractionAdapter = extractionAdapter,
                            jobDao = jobDao,
                            storageManager = storageManager,
                            db = db,
                            orgMode = orgMode,
                            embedTags = embedTags && autoEnrichMetadata,
                            artworkQuality = artworkQuality,
                            rangeResumeEnabled = rangeResumeEnabled,
                            autoLibrarySync = autoLibrarySync,
                            notificationsEnabled = notificationsEnabled,
                            onProcessedFileCreated = { processedTempFile = it },
                            setKeepTemp = { keepTemp -> deleteTempOnExit = !keepTemp },
                        )
                    }
                }

                finalResult ?: Result.failure()
            } catch (ce: CancellationException) {
                extractionAdapter?.cancelExtraction(jobId)
                if (isStopped) {
                    val refreshed = jobDao.getJobById(jobId)
                    val st = refreshed?.status?.let(DownloadJobState::fromRaw)
                    when (st) {
                        DownloadJobState.CANCELLED -> deleteTempOnExit = true
                        DownloadJobState.PAUSED -> deleteTempOnExit = false
                        else -> {
                            deleteTempOnExit = false
                            jobDao.updateProgress(
                                jobId,
                                DownloadJobState.QUEUED.name,
                                refreshed?.progress ?: 0f,
                                if (tempFile.exists()) tempFile.length() else 0L,
                                job.bytesTotal,
                                0L,
                                null,
                            )
                        }
                    }
                }
                throw ce
            } catch (dwe: DownloadWorkerException) {
                val retry = autoRetryEnabled && DownloadStateMachine.shouldRetry(dwe.code, nextAttempt)
                deleteTempOnExit = !retry
                if (retry) {
                    if (dwe.retryAfterSeconds != null) {
                        jobDao.updateRetryAfter(jobId, System.currentTimeMillis() + dwe.retryAfterSeconds * 1000L)
                    }
                    jobDao.updateProgress(
                        jobId,
                        DownloadJobState.QUEUED.name,
                        0f,
                        if (tempFile.exists()) tempFile.length() else 0L,
                        job.bytesTotal,
                        0L,
                        null,
                    )
                    Timber.w(dwe, "[$corrId] Transient download failure (attempt $nextAttempt); scheduling retry")
                    Result.retry()
                } else {
                    jobDao.updateStatus(
                        id = jobId,
                        status = DownloadJobState.FAILED.name,
                        time = System.currentTimeMillis(),
                        path = null,
                        error = dwe.code.toUserMessage(dwe.message),
                        errorCode = dwe.code.name,
                    )
                    Timber.e(dwe, "[$corrId] Permanent download failure")
                    Result.failure()
                }
            } catch (e: Exception) {
                val mapped = ErrorCode.NETWORK_ERROR
                val retry = autoRetryEnabled && DownloadStateMachine.shouldRetry(mapped, nextAttempt)
                deleteTempOnExit = !retry
                if (retry) {
                    Timber.w(e, "[$corrId] Unexpected network error (attempt $nextAttempt); scheduling retry")
                    Result.retry()
                } else {
                    jobDao.updateStatus(
                        id = jobId,
                        status = DownloadJobState.FAILED.name,
                        time = System.currentTimeMillis(),
                        path = null,
                        error = mapped.toUserMessage(e.message),
                        errorCode = mapped.name,
                    )
                    Timber.e(e, "[$corrId] Download failed permanently")
                    Result.failure()
                }
            } finally {
                if (deleteTempOnExit && tempFile.exists()) {
                    runCatching { tempFile.delete() }
                }
                if (deleteTempOnExit) {
                    ytdlStageDir?.let { dir -> runCatching { dir.deleteRecursively() } }
                }
                processedTempFile?.takeIf { it.exists() }?.let { pf ->
                    runCatching { pf.delete() }
                }
                runCatching {
                    DownloadManager.Enqueuer.promoteNextQueued(
                        context = applicationContext,
                        dao = jobDao,
                        maxConcurrent = maxConcurrent,
                        wifiOnly = wifiOnly,
                        maxFileSizeMb = maxSizeMb,
                    )
                }
            }
        }
    }

    private suspend fun tryRefreshSourceUrl(
        registry: ProviderRegistry,
        providerName: String,
        sourceTrackId: String,
        refreshQuery: String?,
    ): String? {
        val type = ProviderType.fromStoredName(providerName).takeIf { it != ProviderType.UNKNOWN } ?: return null
        val provider = registry.getProvider(type) ?: return null
        val res = if (provider is AudioSourceProvider) {
            provider.fetchFreshDownloadUrl(sourceTrackId, refreshQuery)
        } else {
            provider.getDownloadUrl(sourceTrackId)
        }
        return (res as? FsxResult.Success)?.data
    }

    private suspend fun executeExtractorAcquisition(
        corrId: String,
        claimedAttempt: Int,
        job: DownloadJobEntity,
        sourceUrl: String,
        stageDir: File,
        extractionAdapter: PermittedExtractionAdapter,
        jobDao: DownloadJobDao,
        storageManager: FsxStorageManager,
        db: FsxDatabase,
        orgMode: StorageOrganizationMode,
        embedTags: Boolean,
        artworkQuality: ArtworkQualityPreference,
        autoLibrarySync: Boolean,
        notificationsEnabled: Boolean,
        maxBytes: Long,
        onProcessedFileCreated: (File) -> Unit,
    ): Result {
        val jobId = job.id
        jobDao.updateProgress(
            id = jobId,
            status = DownloadJobState.RESOLVING_AUDIO.name,
            progress = 0.05f,
            done = 0L,
            total = 0L,
            speedBps = 0L,
            etaSeconds = null,
        )
        val diag = extractionAdapter.ensureInitialized()
        if (diag.initState != RuntimeInitState.READY) {
            throw DownloadWorkerException(
                ErrorCode.RUNTIME_NOT_READY,
                diag.statusMessage.ifBlank { "Extraction runtime is unavailable." },
            )
        }

        if (!storageManager.hasSufficientSpace(requiredBytes = 8L * 1024L * 1024L)) {
            throw DownloadWorkerException(
                ErrorCode.INSUFFICIENT_STORAGE,
                "Insufficient storage space to extract '${job.title}'.",
            )
        }

        val startTimeMs = System.currentTimeMillis()
        var lastUpdateMs = 0L
        var lastProgress = -1f
        val targetContainer = job.preferredContainer ?: "ORIGINAL_BEST"
        val progressScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val extResult = try {
            extractionAdapter.downloadExtractedAudio(
                jobId = jobId,
                targetUrl = sourceUrl,
                stagingDirPath = stageDir.absolutePath,
                preferredFormatId = job.selectedFormatId,
                convertToMp3 = false, // Conversion & bitrate upscaling rules handled uniformly by AudioProcessingEngine
                targetMp3BitrateKbps = job.targetMp3BitrateKbps ?: 192,
                preferredContainer = targetContainer,
            ) { frac, dlBytes, totBytes, speedBps, etaSec, statusLine ->
                val now = System.currentTimeMillis()
                val mappedProgress = (frac * 0.86f).coerceIn(0.05f, 0.88f)
                if (now - lastUpdateMs >= PROGRESS_THROTTLE_MS || (mappedProgress - lastProgress) >= PROGRESS_MIN_DELTA) {
                    lastUpdateMs = now
                    lastProgress = mappedProgress
                    val estDone = dlBytes ?: 0L
                    val estTotal = totBytes ?: 0L
                    val calcSpeed = speedBps ?: DownloadStateMachine.computeMetrics(
                        bytesDownloaded = estDone,
                        totalBytes = estTotal,
                        elapsedMs = now - startTimeMs,
                    ).speedBytesPerSec
                    progressScope.launch {
                        runCatching {
                            jobDao.updateProgress(
                                id = jobId,
                                status = DownloadJobState.DOWNLOADING.name,
                                progress = mappedProgress,
                                done = estDone,
                                total = estTotal,
                                speedBps = calcSpeed,
                                etaSeconds = etaSec,
                                updatedAt = now,
                            )
                        }
                    }
                    if (notificationsEnabled) {
                        val pct = (frac * 100f).toInt().coerceIn(0, 100)
                        runCatching {
                            setForegroundAsync(
                                createForegroundInfo(
                                    jobId = jobId,
                                    title = job.title,
                                    artist = job.artist,
                                    progressPct = pct,
                                    subtitle = statusLine.lineSequence().firstOrNull()?.take(48)
                                        ?: "${job.sourcePlatform ?: "Extractor"} $pct%",
                                )
                            )
                        }
                    }
                }
            }
        } finally {
            progressScope.cancel()
        }

        val downloaded = when (extResult) {
            is FsxResult.Success -> extResult.data
            is FsxResult.Error -> {
                extractionAdapter.recordAcquisitionOutcome(false, extResult.message)
                throw DownloadWorkerException(extResult.code, extResult.message, extResult.retryAfterSeconds)
            }
            is FsxResult.Loading -> {
                extractionAdapter.recordAcquisitionOutcome(false, "Extraction incomplete")
                throw DownloadWorkerException(ErrorCode.EXTRACTION_FAILED, "Extraction incomplete")
            }
        }

        val extractedFile = File(downloaded.outputFilePath)
        if (!extractedFile.exists() || extractedFile.length() > maxBytes) {
            throw DownloadWorkerException(
                ErrorCode.INVALID_FORMAT,
                "Extracted file is missing or exceeds configured size limit.",
            )
        }

        return verifyProcessTagPublishAndSync(
            corrId = corrId,
            claimedAttempt = claimedAttempt,
            job = job,
            sourceUrl = sourceUrl,
            audioFile = extractedFile,
            reportedMime = downloaded.mimeType,
            bytesWrittenTotal = extractedFile.length(),
            extractionAdapter = extractionAdapter,
            jobDao = jobDao,
            storageManager = storageManager,
            db = db,
            orgMode = orgMode,
            embedTags = embedTags,
            artworkQuality = artworkQuality,
            autoLibrarySync = autoLibrarySync,
            onProcessedFileCreated = onProcessedFileCreated,
        )
    }

    private suspend fun handleMediaResponse(
        corrId: String,
        claimedAttempt: Int,
        job: DownloadJobEntity,
        existingBytes: Long,
        maxBytes: Long,
        sourceUrl: String,
        tempFile: File,
        response: HttpResponse,
        extractionAdapter: PermittedExtractionAdapter?,
        jobDao: DownloadJobDao,
        storageManager: FsxStorageManager,
        db: FsxDatabase,
        orgMode: StorageOrganizationMode,
        embedTags: Boolean,
        artworkQuality: ArtworkQualityPreference,
        rangeResumeEnabled: Boolean,
        autoLibrarySync: Boolean,
        notificationsEnabled: Boolean,
        onProcessedFileCreated: (File) -> Unit,
        setKeepTemp: (Boolean) -> Unit,
    ): Result {
        val jobId = job.id
        val status = response.status
        if (status == HttpStatusCode.TooManyRequests) {
            val retryAfter = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()?.coerceIn(1L, 3600L)
            throw DownloadWorkerException(
                ErrorCode.RATE_LIMITED,
                "Provider rate limit (HTTP 429)",
                retryAfterSeconds = retryAfter,
            )
        }
        if (status == HttpStatusCode.Unauthorized || status == HttpStatusCode.Forbidden) {
            throw DownloadWorkerException(ErrorCode.UNAUTHORIZED, "Server rejected request (HTTP ${status.value})")
        }
        if (status == HttpStatusCode.NotFound || status == HttpStatusCode.Gone) {
            throw DownloadWorkerException(ErrorCode.EXPIRED_URL, "Media URL expired or missing (HTTP ${status.value})")
        }
        if (status.value >= 500) {
            throw DownloadWorkerException(ErrorCode.PROVIDER_UNAVAILABLE, "Server error (HTTP ${status.value})")
        }
        if (status.value !in 200..299) {
            throw DownloadWorkerException(ErrorCode.NETWORK_ERROR, "Unexpected HTTP status ${status.value}")
        }

        val reportedMime = response.headers[HttpHeaders.ContentType]
        val cleanMime = reportedMime?.substringBefore(';')?.trim()?.lowercase()
        if (cleanMime != null && (cleanMime.startsWith("text/") || cleanMime.contains("html") || cleanMime.contains("json"))) {
            throw DownloadWorkerException(ErrorCode.INVALID_FORMAT, "Server returned non-audio MIME type ($cleanMime)")
        }

        val contentLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: -1L
        val etag = response.headers[HttpHeaders.ETag]
        val acceptRanges = response.headers[HttpHeaders.AcceptRanges]
        val contentRange = response.headers[HttpHeaders.ContentRange]

        val isResuming = rangeResumeEnabled && status == HttpStatusCode.PartialContent &&
            DownloadStateMachine.canResumeDownload(
                existingTempBytes = existingBytes,
                acceptRangesHeader = acceptRanges,
                previousEtag = job.etag,
                currentEtag = etag,
                contentRangeHeader = contentRange,
            )
        val serverSupportsRange = rangeResumeEnabled &&
            (acceptRanges?.contains("bytes", ignoreCase = true) == true) &&
            !etag.isNullOrBlank() && !etag.startsWith("W/")

        val baseOffset = if (isResuming) existingBytes else 0L
        val totalExpectedBytes = if (contentLength > 0L) baseOffset + contentLength else -1L

        if (totalExpectedBytes > maxBytes) {
            throw DownloadWorkerException(
                ErrorCode.INVALID_FORMAT,
                "File exceeds configured download size limit (${maxBytes / (1024 * 1024)} MB)",
            )
        }

        if (totalExpectedBytes > 0L && !storageManager.hasSufficientSpace(totalExpectedBytes - baseOffset)) {
            throw DownloadWorkerException(ErrorCode.INSUFFICIENT_STORAGE, "Not enough free device storage")
        }

        jobDao.updateTempInfo(jobId, etag ?: job.etag, tempFile.absolutePath, serverSupportsRange)

        val startTimeMs = System.currentTimeMillis()
        var lastUpdateMs = 0L
        var lastProgress = -1f
        var smoothedSpeed = 0L
        var bytesWrittenTotal = baseOffset

        jobDao.updateProgress(
            id = jobId,
            status = DownloadJobState.DOWNLOADING.name,
            progress = if (totalExpectedBytes > 0) (baseOffset.toFloat() / totalExpectedBytes).coerceAtMost(0.88f) else 0f,
            done = baseOffset,
            total = totalExpectedBytes.coerceAtLeast(0L),
            speedBps = 0L,
            etaSeconds = null,
        )

        val channel = response.bodyAsChannel()
        val buffer = ByteArray(BUFFER_BYTES)

        FileOutputStream(tempFile, isResuming).use { fos ->
            while (!channel.isClosedForRead) {
                currentCoroutineContext().ensureActive()
                val read = channel.readAvailable(buffer)
                if (read <= 0) break

                bytesWrittenTotal += read
                if (bytesWrittenTotal > maxBytes) {
                    throw DownloadWorkerException(
                        ErrorCode.INVALID_FORMAT,
                        "Stream exceeded maximum allowed download size",
                    )
                }

                fos.write(buffer, 0, read)

                val now = System.currentTimeMillis()
                val metrics = DownloadStateMachine.computeMetrics(
                    bytesDownloaded = bytesWrittenTotal - baseOffset,
                    totalBytes = if (totalExpectedBytes > 0) totalExpectedBytes - baseOffset else 0L,
                    elapsedMs = now - startTimeMs,
                    previousSmoothedSpeedBps = smoothedSpeed,
                )
                smoothedSpeed = metrics.speedBytesPerSec

                val overallProgress = if (totalExpectedBytes > 0L) {
                    ((bytesWrittenTotal.toFloat() / totalExpectedBytes.toFloat()) * 0.88f).coerceIn(0f, 0.88f)
                } else 0f

                if (now - lastUpdateMs >= PROGRESS_THROTTLE_MS ||
                    (overallProgress - lastProgress) >= PROGRESS_MIN_DELTA
                ) {
                    lastUpdateMs = now
                    lastProgress = overallProgress
                    jobDao.updateProgress(
                        id = jobId,
                        status = DownloadJobState.DOWNLOADING.name,
                        progress = overallProgress,
                        done = bytesWrittenTotal,
                        total = totalExpectedBytes.coerceAtLeast(0L),
                        speedBps = metrics.speedBytesPerSec,
                        etaSeconds = metrics.etaSeconds,
                        updatedAt = now,
                    )
                    val pct = if (totalExpectedBytes > 0L) ((bytesWrittenTotal * 100L) / totalExpectedBytes).toInt() else -1
                    if (notificationsEnabled) {
                        runCatching {
                            setForeground(
                                createForegroundInfo(
                                    jobId = jobId,
                                    title = job.title,
                                    artist = job.artist,
                                    progressPct = pct,
                                    subtitle = if (totalExpectedBytes > 0L) {
                                        "${bytesWrittenTotal.formatFileSize()} / ${totalExpectedBytes.formatFileSize()}"
                                    } else {
                                        "${bytesWrittenTotal.formatFileSize()} downloaded"
                                    },
                                )
                            )
                        }
                    }
                }
            }
            fos.flush()
        }

        if (totalExpectedBytes > 0L && bytesWrittenTotal < totalExpectedBytes) {
            setKeepTemp(true)
            throw DownloadWorkerException(
                ErrorCode.NETWORK_ERROR,
                "Transfer ended early ($bytesWrittenTotal / $totalExpectedBytes bytes)",
            )
        }

        return verifyProcessTagPublishAndSync(
            corrId = corrId,
            claimedAttempt = claimedAttempt,
            job = job,
            sourceUrl = sourceUrl,
            audioFile = tempFile,
            reportedMime = reportedMime,
            bytesWrittenTotal = bytesWrittenTotal,
            extractionAdapter = extractionAdapter,
            jobDao = jobDao,
            storageManager = storageManager,
            db = db,
            orgMode = orgMode,
            embedTags = embedTags,
            artworkQuality = artworkQuality,
            autoLibrarySync = autoLibrarySync,
            onProcessedFileCreated = onProcessedFileCreated,
        )
    }

    private suspend fun verifyProcessTagPublishAndSync(
        corrId: String,
        claimedAttempt: Int,
        job: DownloadJobEntity,
        sourceUrl: String,
        audioFile: File,
        reportedMime: String?,
        bytesWrittenTotal: Long,
        extractionAdapter: PermittedExtractionAdapter?,
        jobDao: DownloadJobDao,
        storageManager: FsxStorageManager,
        db: FsxDatabase,
        orgMode: StorageOrganizationMode,
        embedTags: Boolean,
        artworkQuality: ArtworkQualityPreference,
        autoLibrarySync: Boolean,
        onProcessedFileCreated: (File) -> Unit,
    ): Result {
        val jobId = job.id
        // Guard against stale superseded worker
        if (jobDao.getJobById(jobId)?.attemptCount != claimedAttempt) {
            Timber.w("[$corrId] Stale worker stopping before verification")
            return Result.success()
        }

        // VERIFYING_AUDIO stage
        jobDao.updateProgress(
            id = jobId,
            status = DownloadJobState.VERIFYING_AUDIO.name,
            progress = 0.88f,
            done = bytesWrittenTotal,
            total = bytesWrittenTotal,
            speedBps = 0L,
            etaSeconds = 0,
        )

        val validatedFormat = when (val inspection = AudioFormatValidator.inspectFile(audioFile, reportedMime, sourceUrl)) {
            is FsxResult.Success -> inspection.data
            is FsxResult.Error -> throw DownloadWorkerException(inspection.code, inspection.message)
            is FsxResult.Loading -> throw DownloadWorkerException(ErrorCode.CORRUPT_MEDIA, "Verification incomplete")
        }

        val inspectedBeforeProcess = AudioMetadataEngine.inspectFile(
            file = audioFile,
            formatHint = validatedFormat.extension,
            androidContext = applicationContext,
        )
        if (!inspectedBeforeProcess.technical.isPlayableStream) {
            if (job.provider == "EXTRACTOR") {
                extractionAdapter?.recordAcquisitionOutcome(false, "Downloaded file has no valid decodable audio stream")
            }
            throw DownloadWorkerException(ErrorCode.CORRUPT_MEDIA, "Downloaded file has no valid decodable audio stream.")
        }
        val preProbe = extractionAdapter?.probeAudioFile(audioFile.absolutePath)
        val preHasAudio = preProbe?.audioCodec?.isNotBlank() ?: true
        if (preProbe != null && !preHasAudio) {
            if (job.provider == "EXTRACTOR") {
                extractionAdapter.recordAcquisitionOutcome(false, "FFprobe found no audio stream in downloaded file")
            }
            throw DownloadWorkerException(ErrorCode.CORRUPT_MEDIA, "FFprobe verification found no valid audio stream.")
        }
        if (job.provider == "EXTRACTOR") {
            extractionAdapter?.recordAcquisitionOutcome(
                verified = true,
                detail = "Verified ${validatedFormat.extension.uppercase()} stream (${audioFile.length() / 1024L} KB, ${preProbe?.audioCodec ?: inspectedBeforeProcess.technical.codec ?: "audio"})",
            )
        }

        val rawSha256 = AudioMetadataEngine.computeSha256(audioFile)

        // PROCESSING_AUDIO stage (preserves original stream by default or converts cleanly)
        jobDao.updateProgress(
            id = jobId,
            status = DownloadJobState.PROCESSING_AUDIO.name,
            progress = 0.90f,
            done = audioFile.length(),
            total = audioFile.length(),
            speedBps = 0L,
            etaSeconds = 0,
        )

        val procMode = when (job.processingMode) {
            "CONVERT_MP3" -> AudioProcessingMode.ConvertToMp3(job.targetMp3BitrateKbps ?: 192)
            "CONVERT_M4A" -> AudioProcessingMode.ConvertContainer("m4a", job.targetMp3BitrateKbps ?: 192)
            "CONVERT_OPUS" -> AudioProcessingMode.ConvertContainer("opus", 160)
            else -> AudioProcessingMode.PreserveOriginal
        }

        val ffmpegBridge: (suspend (File, File, String, Int) -> FsxResult<Unit>)? =
            extractionAdapter?.let { adapter ->
                { input, output, ext, br ->
                    adapter.transcodeAudioWithFfmpeg(jobId, input.absolutePath, output.absolutePath, ext, br)
                }
            }
        val ffmpegRemuxBridge: (suspend (File, File, String) -> FsxResult<Unit>)? =
            extractionAdapter?.let { adapter ->
                { input, output, _ ->
                    adapter.remuxAudioWithFfmpeg(jobId, input.absolutePath, output.absolutePath)
                }
            }

        val processedOutcome = when (
            val procRes = AudioProcessingEngine.processAudio(
                jobId = jobId,
                inputFile = audioFile,
                inputExtension = validatedFormat.extension,
                inputMimeType = validatedFormat.mimeType,
                mode = procMode,
                androidContext = applicationContext,
                ffmpegTranscoder = ffmpegBridge,
                ffmpegRemuxer = ffmpegRemuxBridge,
            )
        ) {
            is FsxResult.Success -> procRes.data
            is FsxResult.Error -> throw DownloadWorkerException(procRes.code, procRes.message)
            is FsxResult.Loading -> throw DownloadWorkerException(ErrorCode.PROCESSING_FAILED, "Audio processing incomplete")
        }

        val workAudioFile = processedOutcome.outputFile
        if (workAudioFile.absolutePath != audioFile.absolutePath) {
            onProcessedFileCreated(workAudioFile)
        }
        val finalExtension = processedOutcome.outputExtension
        val finalMimeType = processedOutcome.outputMimeType
        val postProbe = extractionAdapter?.probeAudioFile(workAudioFile.absolutePath)
        val postHasAudio = postProbe?.audioCodec?.isNotBlank() ?: true
        if (postProbe != null && (!postHasAudio || (finalExtension in setOf("mp3", "m4a", "opus", "ogg", "flac") && postProbe.hasVideoStream))) {
            throw DownloadWorkerException(
                ErrorCode.CORRUPT_MEDIA,
                "Processed audio failed FFprobe validation (audio=$postHasAudio, video=${postProbe.hasVideoStream}).",
            )
        }
        jobDao.updateProcessingResult(jobId, processedOutcome.processingSummary, finalExtension, finalMimeType)

        // EMBEDDING_METADATA stage
        jobDao.updateProgress(
            id = jobId,
            status = DownloadJobState.EMBEDDING_METADATA.name,
            progress = 0.93f,
            done = workAudioFile.length(),
            total = workAudioFile.length(),
            speedBps = 0L,
            etaSeconds = 0,
        )

        val fetchedArtwork = if (embedTags && artworkQuality != ArtworkQualityPreference.NONE) {
            AudioMetadataEngine.fetchAndValidateArtwork(
                client = sharedClient,
                artworkUrl = job.artworkUrl,
                cacheDir = applicationContext.cacheDir,
                androidContext = applicationContext,
            )
        } else null

        val providerTags = AudioTagData(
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
            artwork = fetchedArtwork,
        )

        val (mergedTags, provenance) = MetadataMerger.merge(
            existing = inspectedBeforeProcess.tags,
            provider = providerTags,
            providerLabel = job.provider,
        )

        var metadataIncomplete = false
        if (embedTags) {
            val tagOk = AudioMetadataEngine.writeTagsAndVerify(workAudioFile, finalExtension, mergedTags)
            if (!tagOk) {
                metadataIncomplete = true
                Timber.w("[$corrId] Tag embedding/re-verify skipped for $finalExtension; preserving verified audio stream")
            }
        }

        val finalInspected = AudioMetadataEngine.inspectFile(
            file = workAudioFile,
            formatHint = finalExtension,
            androidContext = applicationContext,
        )
        if (embedTags) {
            extractionAdapter?.recordMetadataOutcome(
                verified = !metadataIncomplete,
                detail = if (metadataIncomplete) {
                    "Preserved $finalExtension audio; tag/artwork round-trip incomplete"
                } else {
                    "Verified ${finalExtension.uppercase()} tags${if (mergedTags.artwork != null) " + artwork" else ""} round-trip"
                },
            )
        }
        val finalSha256 = AudioMetadataEngine.computeSha256(workAudioFile)
        val offlineArtFile = (mergedTags.artwork ?: finalInspected.tags.artwork)?.let { art ->
            AudioMetadataEngine.saveArtworkToBoundedCache(
                cacheDir = applicationContext.cacheDir,
                key = job.artworkUrl ?: finalSha256,
                bytes = art.bytes,
            )
        }

        val finalTitle = mergedTags.title ?: job.title
        val finalArtist = mergedTags.artist ?: job.artist
        val finalAlbum = mergedTags.album ?: job.album

        jobDao.updateEnrichedMetadata(
            id = jobId,
            title = finalTitle,
            artist = finalArtist,
            album = finalAlbum,
            albumArtist = mergedTags.albumArtist,
            trackNumber = mergedTags.trackNumber,
            discNumber = mergedTags.discNumber,
            releaseYear = mergedTags.year,
            releaseDate = mergedTags.releaseDate,
            genre = mergedTags.genre,
            durationMs = finalInspected.technical.durationMs ?: job.durationMs,
            isrc = mergedTags.isrc,
            artworkUrl = offlineArtFile?.let { Uri.fromFile(it).toString() } ?: job.artworkUrl,
            metadataIncomplete = metadataIncomplete,
            provenance = provenance,
        )

        // SAVING_TO_STORAGE stage: Scoped Storage atomic publication into Music/FSX/...
        jobDao.updateProgress(
            id = jobId,
            status = DownloadJobState.SAVING_TO_STORAGE.name,
            progress = 0.96f,
            done = workAudioFile.length(),
            total = workAudioFile.length(),
            speedBps = 0L,
            etaSeconds = 0,
        )

        val publication = storageManager.publishAudioFile(
            tempFile = workAudioFile,
            title = finalTitle,
            artist = finalArtist,
            album = finalAlbum,
            albumArtist = mergedTags.albumArtist,
            trackNumber = mergedTags.trackNumber,
            year = mergedTags.year,
            genre = mergedTags.genre,
            durationMs = finalInspected.technical.durationMs ?: job.durationMs,
            extension = finalExtension,
            mimeType = finalMimeType,
            organizationMode = orgMode,
        )

        jobDao.updatePublicationCheckpoint(
            id = jobId,
            checkpoint = "PUBLISHED",
            mediaStoreUri = publication.mediaStoreUri,
            outputPath = publication.displayPath,
            sha256 = finalSha256.ifBlank { rawSha256 },
        )

        // SYNCHRONIZING_LIBRARY stage: Immediate incremental Room/MediaStore reconciliation
        jobDao.updateProgress(
            id = jobId,
            status = DownloadJobState.SYNCHRONIZING_LIBRARY.name,
            progress = 0.99f,
            done = publication.byteSize,
            total = publication.byteSize,
            speedBps = 0L,
            etaSeconds = 0,
        )

        if (autoLibrarySync) {
            IncrementalLibrarySynchronizer.upsertPublishedTrack(
                context = applicationContext,
                db = db,
                publication = publication,
                inspected = finalInspected,
                tags = mergedTags,
                providerName = job.provider,
                sourceTrackId = job.sourceTrackId,
                contentSha256 = finalSha256,
                offlineArtworkPath = offlineArtFile?.absolutePath,
            )
            jobDao.updatePublicationCheckpoint(
                id = jobId,
                checkpoint = "SYNCED",
                mediaStoreUri = publication.mediaStoreUri,
                outputPath = publication.displayPath,
                sha256 = finalSha256,
            )
        }
        extractionAdapter?.recordLibraryPublicationOutcome(
            verified = true,
            detail = "Published ${publication.displayPath} (${publication.byteSize / 1024L} KB)" +
                if (autoLibrarySync) " & synced offline library" else "",
        )

        jobDao.updateStatus(
            id = jobId,
            status = DownloadJobState.COMPLETED.name,
            time = System.currentTimeMillis(),
            path = publication.displayPath,
            error = if (metadataIncomplete) "Saved audio; optional tag embedding incomplete" else null,
            errorCode = if (metadataIncomplete) ErrorCode.METADATA_FAILED.name else null,
            mediaStoreUri = publication.mediaStoreUri,
            mimeType = finalMimeType,
            fileFormat = finalExtension,
        )
        Timber.i("[$corrId] Download COMPLETED [$jobId]: ${publication.displayPath} (${processedOutcome.processingSummary})")
        return Result.success()
    }

    private fun createForegroundInfo(
        jobId: String,
        title: String,
        artist: String,
        progressPct: Int,
        subtitle: String,
    ): ForegroundInfo {
        ensureNotificationChannel()
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("$title — $artist")
            .setContentText(subtitle)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, progressPct.coerceIn(0, 100), progressPct < 0)
            .build()

        val notifId = (jobId.hashCode() and 0x7FFFFFFF).coerceAtLeast(1000)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notifId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notifId, notification)
        }
    }

    private fun ensureNotificationChannel() {
        val mgr = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            mgr.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "FSX Music Downloads",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Shows progress for active FSX music downloads"
                }
            )
        }
    }
}

private class DownloadWorkerException(
    val code: ErrorCode,
    message: String,
    val retryAfterSeconds: Long? = null,
) : Exception(message)

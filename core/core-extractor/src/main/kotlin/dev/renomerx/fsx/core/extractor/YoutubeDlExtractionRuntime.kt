/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.extractor

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.renomerx.fsx.core.common.extensions.redactUrlForLogs
import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.provider.CanonicalRecording
import dev.renomerx.fsx.core.provider.ExtractedDownloadResult
import dev.renomerx.fsx.core.provider.ExtractedStreamResult
import dev.renomerx.fsx.core.provider.ExtractionCapabilityStatus
import dev.renomerx.fsx.core.provider.ExtractionInvocationMetric
import dev.renomerx.fsx.core.provider.ExtractionRuntimeDiagnostics
import dev.renomerx.fsx.core.provider.PermittedExtractionAdapter
import dev.renomerx.fsx.core.provider.RemoteTrack
import dev.renomerx.fsx.core.provider.RuntimeHealthState
import dev.renomerx.fsx.core.provider.RuntimeInitState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.File
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random

/**
 * Production Android extraction adapter powered by `youtubedl-android` binaries (`libpython.so`,
 * `yt-dlp`, `libqjs.so`, `libffmpeg.so`, `libffprobe.so`) executed via [ManagedSubprocessRunner].
 *
 * - Separates concurrency pools for search, URL inspection, stream resolution, download, and FFmpeg.
 * - Releases concurrency permits strictly after subprocess termination and stream draining complete.
 * - Preserves real warnings/errors (never hides failures behind `--no-warnings` or `--ignore-errors`).
 * - Emits full per-invocation telemetry without logging sensitive URLs or credentials.
 */
@Singleton
class YoutubeDlExtractionRuntime internal constructor(
    private val context: Context,
    private val runtimeManager: ExtractionRuntimeManager,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : PermittedExtractionAdapter {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        runtimeManager: ExtractionRuntimeManager,
    ) : this(
        context = context,
        runtimeManager = runtimeManager,
        ioDispatcher = Dispatchers.IO,
    )

    private val searchSemaphore = Semaphore(permits = 2)
    private val inspectSemaphore = Semaphore(permits = 2)
    private val streamSemaphore = Semaphore(permits = 2)
    private val downloadSemaphore = Semaphore(permits = 2)
    private val ffmpegSemaphore = Semaphore(permits = 2)

    private val sharedOpScope = CoroutineScope(SupervisorJob() + ioDispatcher)

    private class InFlightShared<T>(
        val deferred: CompletableDeferred<FsxResult<T>>,
        val refCount: AtomicInteger = AtomicInteger(0),
        val runnerJob: kotlinx.coroutines.Job,
    )

    private val inFlightSearches = ConcurrentHashMap<String, InFlightShared<List<RemoteTrack>>>()
    private val inFlightInspects = ConcurrentHashMap<String, InFlightShared<RemoteTrack>>()
    private val inFlightStreams = ConcurrentHashMap<String, InFlightShared<ExtractedStreamResult>>()

    private data class CacheEntry<T>(val expiresAtMs: Long, val value: T)

    private val searchCache = object : LinkedHashMap<String, CacheEntry<List<RemoteTrack>>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry<List<RemoteTrack>>>?): Boolean =
            size > 24
    }
    private val inspectCache = object : LinkedHashMap<String, CacheEntry<RemoteTrack>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry<RemoteTrack>>?): Boolean =
            size > 24
    }
    private val streamCache = object : LinkedHashMap<String, CacheEntry<ExtractedStreamResult>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry<ExtractedStreamResult>>?): Boolean =
            size > 24
    }

    override fun capabilityStatus(): ExtractionCapabilityStatus {
        val st = runtimeManager.state.value
        return when {
            st.initState.canAttemptExtraction -> ExtractionCapabilityStatus.Available(
                engineName = "yt-dlp Android Runtime",
                version = st.ytdlpVersion ?: "bundled",
                isOperationalVerified = st.healthState == RuntimeHealthState.OPERATIONAL,
                isDegraded = st.healthState == RuntimeHealthState.DEGRADED,
            )
            else -> ExtractionCapabilityStatus.Unavailable(
                componentName = "yt-dlp Android Runtime",
                reason = st.statusMessage,
                details = st.recoveryHint ?: "Tap Re-initialize in Settings > Extraction Runtime.",
            )
        }
    }

    override fun runtimeDiagnostics(): ExtractionRuntimeDiagnostics = runtimeManager.state.value

    override fun observeRuntimeState(): Flow<ExtractionRuntimeDiagnostics> = runtimeManager.state

    override suspend fun ensureInitialized(): ExtractionRuntimeDiagnostics =
        runtimeManager.ensureInitialized()

    override suspend fun runDiagnostics(includeNetworkProbe: Boolean): ExtractionRuntimeDiagnostics =
        runtimeManager.runDiagnostics(includeNetworkProbe)

    override fun exportSanitizedDiagnosticsReport(): String =
        runtimeManager.exportSanitizedDiagnosticsReport()

    override fun recentInvocationMetrics(): List<ExtractionInvocationMetric> =
        runtimeManager.recentMetricsSnapshot()

    override suspend fun updateRuntime(): FsxResult<String> =
        runtimeManager.updateRuntime()

    override suspend fun rollbackRuntime(): FsxResult<String> =
        runtimeManager.rollbackRuntime()

    override suspend fun searchPermittedMedia(query: String, limit: Int): FsxResult<List<RemoteTrack>> {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return FsxResult.Success(emptyList())
        val boundedLimit = limit.coerceIn(1, 10)
        val cacheKey = "${cleanQuery.lowercase()}|$boundedLimit"

        synchronized(searchCache) {
            val hit = searchCache[cacheKey]
            if (hit != null && clockMs() < hit.expiresAtMs) {
                return FsxResult.Success(hit.value)
            }
        }

        return runDeduplicated(inFlightSearches, cacheKey) {
            retryTransientRead {
                executeSearchInternal(cleanQuery, boundedLimit, cacheKey)
            }
        }
    }

    private suspend fun executeSearchInternal(
        cleanQuery: String,
        boundedLimit: Int,
        cacheKey: String,
    ): FsxResult<List<RemoteTrack>> {
        val paths = when (val ready = prepareVerifiedPaths()) {
            is FsxResult.Success -> ready.data
            is FsxResult.Error -> return ready
            is FsxResult.Loading -> return FsxResult.Error("Runtime initializing.", code = ErrorCode.RUNTIME_NOT_READY)
        }

        if (!runtimeManager.tryEnterActiveOperation()) {
            return FsxResult.Error("Runtime update in progress; retry momentarily.", code = ErrorCode.RUNTIME_NOT_READY)
        }
        try {
            val corrId = newCorrId("srch")
            val isCold = !runtimeManager.hasWarmPython.get()
            val budget = SubprocessTimeoutBudget(
                queueWaitTimeoutMs = 8_000L,
                coldStartupGraceMs = if (isCold) 18_000L else 8_000L,
                inactivityTimeoutMs = 18_000L,
                overallDeadlineMs = if (isCold) 42_000L else 28_000L,
                inactivityPolicy = SubprocessInactivityPolicy.OVERALL_DEADLINE_ONLY,
            )

            return withPermitBounded(searchSemaphore, budget.queueWaitTimeoutMs, "search_queue") { queueWaitMs ->
                val cmd = buildList {
                    add(paths.pythonBin.absolutePath)
                    add(paths.ytdlpBin.absolutePath)
                    add("--dump-single-json")
                    add("--flat-playlist")
                    add("--no-playlist")
                    add("--skip-download")
                    add("--no-update")
                    add("--cache-dir"); add(paths.ytdlpCacheDir.absolutePath)
                    addYtDlpRuntimeOptions(paths)
                    add("--socket-timeout"); add("12")
                    add("ytsearch$boundedLimit:$cleanQuery")
                }
                val spec = SubprocessSpec(
                    correlationId = corrId,
                    operationType = ExtractionOperationType.SEARCH,
                    command = cmd,
                    environment = paths.ytdlpEnvironment,
                    budget = budget,
                )
                val outcome = runtimeManager.subprocessExecutor().run(spec, queueWaitMs)
                evaluateTrackListOutcome(
                    outcome = outcome,
                    fallbackPlatform = "YouTube",
                    allowEmptyPlaylistSuccess = true,
                    onSuccessTracks = { tracks ->
                        synchronized(searchCache) {
                            searchCache[cacheKey] = CacheEntry(clockMs() + SEARCH_CACHE_TTL_MS, tracks)
                        }
                    },
                )
            }
        } finally {
            runtimeManager.exitActiveOperation()
        }
    }

    override suspend fun resolveMediaUrl(url: String): FsxResult<RemoteTrack> {
        val validUrl = YtDlpOutputParser.validateSafeHttpsUrl(url)
            ?: return FsxResult.Error("Only valid HTTPS media URLs are allowed.", code = ErrorCode.INVALID_URL)

        synchronized(inspectCache) {
            val hit = inspectCache[validUrl]
            if (hit != null && clockMs() < hit.expiresAtMs) {
                return FsxResult.Success(hit.value)
            }
        }

        return runDeduplicated(inFlightInspects, validUrl) {
            retryTransientRead {
                executeInspectUrlInternal(validUrl)
            }
        }
    }

    private suspend fun executeInspectUrlInternal(validUrl: String): FsxResult<RemoteTrack> {
        val paths = when (val ready = prepareVerifiedPaths()) {
            is FsxResult.Success -> ready.data
            is FsxResult.Error -> return ready
            is FsxResult.Loading -> return FsxResult.Error("Runtime initializing.", code = ErrorCode.RUNTIME_NOT_READY)
        }

        if (!runtimeManager.tryEnterActiveOperation()) {
            return FsxResult.Error("Runtime update in progress; retry momentarily.", code = ErrorCode.RUNTIME_NOT_READY)
        }
        try {
            val corrId = newCorrId("insp")
            val isCold = !runtimeManager.hasWarmPython.get()
            val budget = SubprocessTimeoutBudget(
                queueWaitTimeoutMs = 10_000L,
                coldStartupGraceMs = if (isCold) 20_000L else 9_000L,
                inactivityTimeoutMs = 20_000L,
                overallDeadlineMs = if (isCold) 45_000L else 30_000L,
                inactivityPolicy = SubprocessInactivityPolicy.OVERALL_DEADLINE_ONLY,
            )

            return withPermitBounded(inspectSemaphore, budget.queueWaitTimeoutMs, "inspect_queue") { queueWaitMs ->
                val cmd = buildList {
                    add(paths.pythonBin.absolutePath)
                    add(paths.ytdlpBin.absolutePath)
                    add("--dump-single-json")
                    add("--no-playlist")
                    add("--skip-download")
                    add("--no-update")
                    add("--cache-dir"); add(paths.ytdlpCacheDir.absolutePath)
                    addYtDlpRuntimeOptions(paths)
                    add("--socket-timeout"); add("12")
                    add(validUrl)
                }
                val spec = SubprocessSpec(
                    correlationId = corrId,
                    operationType = ExtractionOperationType.INSPECT_URL,
                    command = cmd,
                    environment = paths.ytdlpEnvironment,
                    diagnosticHostHint = runCatching { java.net.URI(validUrl).host }.getOrNull(),
                    budget = budget,
                )
                val outcome = runtimeManager.subprocessExecutor().run(spec, queueWaitMs)
                when (
                    val listRes = evaluateTrackListOutcome(
                        outcome = outcome,
                        fallbackPlatform = null,
                        allowEmptyPlaylistSuccess = false,
                    )
                ) {
                    is FsxResult.Success -> {
                        val first = listRes.data.firstOrNull()
                            ?: return@withPermitBounded FsxResult.Error(
                                message = "Could not extract media information from this link.",
                                code = ErrorCode.NO_AUDIO_AVAILABLE,
                                correlationId = corrId,
                            )
                        synchronized(inspectCache) {
                            inspectCache[validUrl] = CacheEntry(clockMs() + INSPECT_CACHE_TTL_MS, first)
                        }
                        FsxResult.Success(first)
                    }
                    is FsxResult.Error -> listRes
                    is FsxResult.Loading -> FsxResult.Error("Inspection incomplete.", code = ErrorCode.EXTRACTION_FAILED, correlationId = corrId)
                }
            }
        } finally {
            runtimeManager.exitActiveOperation()
        }
    }

    override suspend fun resolvePermittedTrack(canonical: CanonicalRecording): FsxResult<List<RemoteTrack>> {
        val term = listOfNotNull(
            canonical.title.takeIf { it.isNotBlank() },
            canonical.artist.takeIf { it.isNotBlank() && !it.equals("Unknown Artist", true) },
        ).joinToString(" ").trim()
        if (term.isBlank()) return FsxResult.Success(emptyList())
        return searchPermittedMedia(term, limit = 6)
    }

    override suspend fun resolvePlayableStream(
        targetUrl: String,
        canonicalId: String,
        preferredFormatId: String?,
        preferLowBitrate: Boolean,
    ): FsxResult<ExtractedStreamResult> {
        val validUrl = YtDlpOutputParser.validateSafeHttpsUrl(targetUrl)
            ?: return FsxResult.Error("Blocked invalid or insecure media URL.", code = ErrorCode.INVALID_URL)

        val cacheKey = "$validUrl|${preferredFormatId.orEmpty()}|$preferLowBitrate"
        synchronized(streamCache) {
            val hit = streamCache[cacheKey]
            if (hit != null && clockMs() < hit.expiresAtMs) {
                return FsxResult.Success(hit.value.copy(canonicalId = canonicalId))
            }
        }

        return runDeduplicated(inFlightStreams, cacheKey) {
            retryTransientRead {
                executeResolveStreamInternal(validUrl, canonicalId, preferredFormatId, preferLowBitrate, cacheKey)
            }
        }
    }

    private suspend fun executeResolveStreamInternal(
        validUrl: String,
        canonicalId: String,
        preferredFormatId: String?,
        preferLowBitrate: Boolean,
        cacheKey: String,
    ): FsxResult<ExtractedStreamResult> {
        val paths = when (val ready = prepareVerifiedPaths()) {
            is FsxResult.Success -> ready.data
            is FsxResult.Error -> return ready
            is FsxResult.Loading -> return FsxResult.Error("Runtime initializing.", code = ErrorCode.RUNTIME_NOT_READY)
        }

        if (!runtimeManager.tryEnterActiveOperation()) {
            return FsxResult.Error("Runtime update in progress; retry momentarily.", code = ErrorCode.RUNTIME_NOT_READY)
        }
        try {
            val corrId = newCorrId("strm")
            val isCold = !runtimeManager.hasWarmPython.get()
            val budget = SubprocessTimeoutBudget(
                queueWaitTimeoutMs = 10_000L,
                coldStartupGraceMs = if (isCold) 18_000L else 8_000L,
                inactivityTimeoutMs = 18_000L,
                overallDeadlineMs = if (isCold) 40_000L else 28_000L,
                inactivityPolicy = SubprocessInactivityPolicy.OVERALL_DEADLINE_ONLY,
            )

            return withPermitBounded(streamSemaphore, budget.queueWaitTimeoutMs, "stream_queue") { queueWaitMs ->
                val cmd = buildList {
                    add(paths.pythonBin.absolutePath)
                    add(paths.ytdlpBin.absolutePath)
                    add("--dump-single-json")
                    add("--no-playlist")
                    add("--skip-download")
                    add("--no-update")
                    add("--cache-dir"); add(paths.ytdlpCacheDir.absolutePath)
                    addYtDlpRuntimeOptions(paths)
                    add("--socket-timeout"); add("12")
                    add(validUrl)
                }
                val spec = SubprocessSpec(
                    correlationId = corrId,
                    operationType = ExtractionOperationType.RESOLVE_STREAM,
                    command = cmd,
                    environment = paths.ytdlpEnvironment,
                    diagnosticHostHint = runCatching { java.net.URI(validUrl).host }.getOrNull(),
                    budget = budget,
                )
                val outcome = runtimeManager.subprocessExecutor().run(spec, queueWaitMs)
                when (outcome) {
                    is SubprocessOutcome.Cancelled -> {
                        recordMetric(outcome.telemetry, "cancelled", 0, 0, ErrorCode.CANCELLED, outcome.cancellationOrigin)
                        currentCoroutineContext().ensureActive()
                        FsxResult.Error("Playback resolution cancelled.", code = ErrorCode.CANCELLED, correlationId = corrId)
                    }
                    is SubprocessOutcome.TimedOut -> {
                        recordMetric(outcome.telemetry, "timeout", 0, 0, ErrorCode.TIMEOUT, outcome.timeoutOrigin)
                        FsxResult.Error(
                            message = "Stream resolution timed out (${outcome.timeoutOrigin}).",
                            code = ErrorCode.TIMEOUT,
                            correlationId = corrId,
                        )
                    }
                    is SubprocessOutcome.OutputLimitExceeded -> FsxResult.Error(
                        "Stream resolver output exceeded its safe size limit.", code = ErrorCode.PARSE_ERROR, correlationId = corrId,
                    )
                    is SubprocessOutcome.OutputReadFailed -> FsxResult.Error(
                        "Stream resolver output was interrupted before completion.", code = ErrorCode.PARSE_ERROR, correlationId = corrId,
                    )
                    is SubprocessOutcome.SpawnFailed -> {
                        recordMetric(outcome.telemetry, "spawn_failed", 0, 0, ErrorCode.RUNTIME_NOT_READY, outcome.cause.message.orEmpty())
                        FsxResult.Error(
                            message = "Extraction runtime failed to start: ${outcome.cause.message ?: "spawn error"}",
                            cause = outcome.cause,
                            code = ErrorCode.RUNTIME_NOT_READY,
                            correlationId = corrId,
                        )
                    }
                    is SubprocessOutcome.Completed -> {
                        if (outcome.exitCode == 0) runtimeManager.hasWarmPython.set(true)
                        if (outcome.exitCode != 0 && outcome.stdout.isBlank()) {
                            val (code, msg) = YtDlpOutputParser.classifyYtDlpError(outcome.stderr, outcome.exitCode)
                            recordMetric(outcome.telemetry, "nonzero_exit", 0, 0, code, msg)
                            return@withPermitBounded FsxResult.Error(msg, code = code, correlationId = corrId)
                        }
                        val stream = YtDlpOutputParser.selectBestStreamFromJson(
                            rawJson = outcome.stdout,
                            canonicalId = canonicalId,
                            preferredFormatId = preferredFormatId,
                            preferLowBitrate = preferLowBitrate,
                        )
                        if (stream == null) {
                            val parseCheck = YtDlpOutputParser.parseStructuredOutput(outcome.stdout)
                            val (code, msg) = when {
                                outcome.exitCode != 0 -> YtDlpOutputParser.classifyYtDlpError(outcome.stderr, outcome.exitCode)
                                parseCheck is YtDlpParseOutcome.MalformedOutput -> ErrorCode.PARSE_ERROR to parseCheck.reason
                                parseCheck is YtDlpParseOutcome.EmptyOutput -> ErrorCode.PARSE_ERROR to parseCheck.reason
                                else -> ErrorCode.NO_AUDIO_AVAILABLE to "No playable audio stream was offered for this recording."
                            }
                            recordMetric(outcome.telemetry, "no_stream", 0, 0, code, msg)
                            return@withPermitBounded FsxResult.Error(msg, code = code, correlationId = corrId)
                        }
                        synchronized(streamCache) {
                            streamCache[cacheKey] = CacheEntry(clockMs() + STREAM_CACHE_TTL_MS, stream)
                        }
                        recordMetric(outcome.telemetry, "stream_selected", 1, 1, null, "OK (${stream.formatExt ?: "audio"})")
                        FsxResult.Success(stream)
                    }
                }
            }
        } finally {
            runtimeManager.exitActiveOperation()
        }
    }

    override suspend fun downloadExtractedAudio(
        jobId: String,
        targetUrl: String,
        stagingDirPath: String,
        preferredFormatId: String?,
        convertToMp3: Boolean,
        targetMp3BitrateKbps: Int,
        preferredContainer: String,
        onProgress: (
            progressFraction: Float,
            downloadedBytes: Long?,
            totalBytes: Long?,
            speedBps: Long?,
            etaSeconds: Int?,
            statusLine: String,
        ) -> Unit,
    ): FsxResult<ExtractedDownloadResult> {
        val validUrl = YtDlpOutputParser.validateSafeHttpsUrl(targetUrl)
            ?: return FsxResult.Error("Blocked invalid or insecure source URL.", code = ErrorCode.INVALID_URL)

        val paths = when (val ready = prepareVerifiedPaths()) {
            is FsxResult.Success -> ready.data
            is FsxResult.Error -> return ready
            is FsxResult.Loading -> return FsxResult.Error("Runtime initializing.", code = ErrorCode.RUNTIME_NOT_READY)
        }

        if (!runtimeManager.tryEnterActiveOperation()) {
            return FsxResult.Error("Runtime update in progress; retry download shortly.", code = ErrorCode.RUNTIME_NOT_READY)
        }

        val stagingDir = File(stagingDirPath)
        if (!stagingDir.exists()) stagingDir.mkdirs()

        try {
            val corrId = "dl_${jobId.take(8)}"
            val budget = SubprocessTimeoutBudget(
                queueWaitTimeoutMs = 30_000L,
                coldStartupGraceMs = 25_000L,
                inactivityTimeoutMs = 45_000L,
                overallDeadlineMs = 10 * 60_000L,
                inactivityPolicy = SubprocessInactivityPolicy.PROGRESS_ACTIVITY,
            )

            return withPermitBounded(downloadSemaphore, budget.queueWaitTimeoutMs, "download_queue") { queueWaitMs ->
                currentCoroutineContext().ensureActive()

                val formatSelector = when {
                    !preferredFormatId.isNullOrBlank() -> "$preferredFormatId/bestaudio/best"
                    preferredContainer == "M4A_AAC" -> "bestaudio[ext=m4a]/bestaudio/best"
                    preferredContainer == "OPUS" -> "bestaudio[acodec*=opus]/bestaudio/best"
                    else -> "bestaudio[ext=m4a]/bestaudio[ext=mp3]/bestaudio/best"
                }

                val cmd = buildList {
                    add(paths.pythonBin.absolutePath)
                    add(paths.ytdlpBin.absolutePath)
                    add("--no-playlist")
                    add("--no-overwrites")
                    add("--continue")
                    add("--newline")
                    add("--no-update")
                    add("--cache-dir"); add(paths.ytdlpCacheDir.absolutePath)
                    addYtDlpRuntimeOptions(paths)
                    add("--socket-timeout"); add("20")
                    add("--retries"); add("2")
                    add("--fragment-retries"); add("2")
                    add("--write-info-json")
                    add("--print"); add("after_move:FSX_OUTPUT_PATH:%(filepath)s")
                    add("-P"); add(stagingDir.absolutePath)
                    add("-o"); add("%(id)s.%(ext)s")
                    add("-f"); add(formatSelector)
                    if (convertToMp3 && paths.ffmpegBin != null) {
                        val validBr = when (targetMp3BitrateKbps) {
                            128, 192, 256, 320 -> targetMp3BitrateKbps
                            else -> 192
                        }
                        add("--extract-audio")
                        add("--audio-format"); add("mp3")
                        add("--audio-quality"); add("${validBr}K")
                    }
                    add(validUrl)
                }

                val reportedFilePaths = mutableListOf<String>()
                val lineHandler: (String) -> Unit = { line ->
                    if (line.startsWith(OUTPUT_PATH_MARKER)) {
                        val rawPath = line.removePrefix(OUTPUT_PATH_MARKER).trim()
                        if (rawPath.isNotBlank() && rawPath != "NA") {
                            synchronized(reportedFilePaths) { reportedFilePaths += rawPath }
                        }
                    } else {
                        val parsed = YtDlpOutputParser.parseProgressLine(line, -1f, -1L)
                        if (parsed != null) {
                            onProgress(
                                parsed.fraction,
                                parsed.downloadedBytes,
                                parsed.totalBytes,
                                parsed.speedBps,
                                parsed.etaSeconds,
                                line,
                            )
                        }
                    }
                }

                val spec = SubprocessSpec(
                    correlationId = corrId,
                    operationType = ExtractionOperationType.DOWNLOAD,
                    command = cmd,
                    environment = paths.ytdlpEnvironment,
                    operationKey = jobId,
                    budget = budget,
                    redirectErrorStream = false,
                    onStdoutLine = lineHandler,
                    progressLinePredicate = { line -> line.startsWith("[download]") &&
                        YtDlpOutputParser.parseProgressLine(line, -1f, -1L) != null },
                    onStderrLine = { errLine ->
                        if (errLine.startsWith("[download]")) {
                            lineHandler(errLine)
                        }
                    },
                )

                val outcome = runtimeManager.subprocessExecutor().run(spec, queueWaitMs)
                when (outcome) {
                    is SubprocessOutcome.Cancelled -> {
                        recordMetric(outcome.telemetry, "cancelled", 0, 0, ErrorCode.CANCELLED, outcome.cancellationOrigin)
                        currentCoroutineContext().ensureActive()
                        FsxResult.Error("Download cancelled.", code = ErrorCode.CANCELLED, correlationId = corrId)
                    }
                    is SubprocessOutcome.TimedOut -> {
                        recordMetric(outcome.telemetry, "timeout", 0, 0, ErrorCode.TIMEOUT, outcome.timeoutOrigin)
                        FsxResult.Error(
                            message = "Download timed out (${outcome.timeoutOrigin}).",
                            code = ErrorCode.TIMEOUT,
                            correlationId = corrId,
                        )
                    }
                    is SubprocessOutcome.OutputLimitExceeded -> FsxResult.Error(
                        "Download log output exceeded its safe size limit.", code = ErrorCode.EXTRACTION_FAILED, correlationId = corrId,
                    )
                    is SubprocessOutcome.OutputReadFailed -> FsxResult.Error(
                        "Download output was interrupted before completion.", code = ErrorCode.EXTRACTION_FAILED, correlationId = corrId,
                    )
                    is SubprocessOutcome.SpawnFailed -> {
                        recordMetric(outcome.telemetry, "spawn_failed", 0, 0, ErrorCode.RUNTIME_NOT_READY, outcome.cause.message.orEmpty())
                        FsxResult.Error(
                            message = "Extractor process failed to start: ${outcome.cause.message}",
                            cause = outcome.cause,
                            code = ErrorCode.RUNTIME_NOT_READY,
                            correlationId = corrId,
                        )
                    }
                    is SubprocessOutcome.Completed -> {
                        if (outcome.exitCode == 0) runtimeManager.hasWarmPython.set(true)
                        if (outcome.exitCode != 0) {
                            val (code, msg) = YtDlpOutputParser.classifyYtDlpError(outcome.stderr, outcome.exitCode)
                            recordMetric(outcome.telemetry, "nonzero_exit", 0, 0, code, msg)
                            return@withPermitBounded FsxResult.Error(msg, code = code, correlationId = corrId)
                        }

                        val infoFiles = stagingDir.listFiles()?.filter { it.isFile && it.name.endsWith(".info.json") }.orEmpty()
                        val infoFile = infoFiles.firstOrNull()
                        val parsedMeta = infoFile?.takeIf { it.exists() }?.let { f ->
                            runCatching { YtDlpOutputParser.parseSingleOrPlaylistJson(f.readText()).firstOrNull() }.getOrNull()
                        }
                        infoFiles.forEach { runCatching { it.delete() } }

                        val outputAudio = resolveVerifiedOutputFile(
                            stagingDir = stagingDir,
                            reportedPaths = synchronized(reportedFilePaths) { reportedFilePaths.toList() },
                        ) ?: return@withPermitBounded FsxResult.Error(
                            message = "Extractor completed without producing a verified audio file.",
                            code = ErrorCode.CORRUPT_MEDIA,
                            correlationId = corrId,
                        ).also {
                            recordMetric(outcome.telemetry, "missing_output", 0, 0, ErrorCode.CORRUPT_MEDIA, "No output audio file")
                        }

                        val ext = outputAudio.extension.lowercase().ifBlank { "m4a" }
                        recordMetric(outcome.telemetry, "download_ok", 1, 1, null, "${ext.uppercase()} ${outputAudio.length()}B")
                        FsxResult.Success(
                            ExtractedDownloadResult(
                                outputFilePath = outputAudio.absolutePath,
                                extension = ext,
                                mimeType = YtDlpOutputParser.extensionToMimeType(ext),
                                fileSizeBytes = outputAudio.length(),
                                durationMs = parsedMeta?.duration,
                                formatId = preferredFormatId ?: parsedMeta?.preferredFormatId,
                                bitrateKbps = parsedMeta?.bitrateKbps ?: if (convertToMp3) targetMp3BitrateKbps else null,
                                codec = parsedMeta?.availableFormats?.firstOrNull()?.codec ?: ext,
                                title = parsedMeta?.title,
                                artist = parsedMeta?.artist,
                                album = parsedMeta?.album,
                            )
                        )
                    }
                }
            }
        } finally {
            runtimeManager.exitActiveOperation()
        }
    }

    override fun cancelExtraction(jobId: String): Boolean =
        runtimeManager.subprocessExecutor().cancelByOperationKey(jobId, "user_or_worker_cancelled")

    override suspend fun transcodeAudioWithFfmpeg(
        jobId: String,
        inputPath: String,
        outputPath: String,
        targetExtension: String,
        targetBitrateKbps: Int,
    ): FsxResult<Unit> {
        val paths = when (val ready = prepareVerifiedPaths()) {
            is FsxResult.Success -> ready.data
            is FsxResult.Error -> return ready
            is FsxResult.Loading -> return FsxResult.Error("Runtime initializing.", code = ErrorCode.RUNTIME_NOT_READY)
        }
        val ffmpegBin = paths.ffmpegBin ?: return FsxResult.Error(
            message = "FFmpeg binary is not available on this device.",
            code = ErrorCode.PROCESSING_FAILED,
        )

        val corrId = "ff_${jobId.take(8)}"
        val budget = SubprocessTimeoutBudget(
            queueWaitTimeoutMs = 20_000L,
            coldStartupGraceMs = 15_000L,
            inactivityTimeoutMs = 45_000L,
            overallDeadlineMs = 180_000L,
            inactivityPolicy = SubprocessInactivityPolicy.FILE_GROWTH,
        )

        return withPermitBounded(ffmpegSemaphore, budget.queueWaitTimeoutMs, "ffmpeg_queue") { queueWaitMs ->
            val args = buildList {
                add(ffmpegBin.absolutePath)
                add("-nostdin")
                add("-y")
                add("-i"); add(inputPath)
                add("-vn")
                add("-sn")
                add("-dn")
                when (targetExtension.lowercase()) {
                    "mp3" -> {
                        add("-c:a"); add("libmp3lame")
                        add("-b:a"); add("${targetBitrateKbps}k")
                    }
                    "m4a", "aac" -> {
                        add("-c:a"); add("aac")
                        add("-b:a"); add("${targetBitrateKbps}k")
                        add("-movflags"); add("+faststart")
                    }
                    "opus" -> {
                        add("-c:a"); add("libopus")
                        add("-b:a"); add("${targetBitrateKbps}k")
                    }
                    else -> {
                        add("-c:a"); add("copy")
                    }
                }
                add("-map_metadata"); add("0")
                add(outputPath)
            }

            val outFile = File(outputPath)
            val spec = SubprocessSpec(
                correlationId = corrId,
                operationType = ExtractionOperationType.FFMPEG_TRANSCODE,
                command = args,
                environment = paths.ffmpegEnvironment,
                operationKey = jobId,
                budget = budget,
                redirectErrorStream = true,
                progressFile = outFile,
            )

            val outcome = runtimeManager.subprocessExecutor().run(spec, queueWaitMs)
            when (outcome) {
                is SubprocessOutcome.Completed -> {
                    if (outcome.exitCode == 0 && outFile.exists() && outFile.length() > 512L) {
                        recordMetric(outcome.telemetry, "ffmpeg_ok", 1, 1, null, "Transcoded -> $targetExtension")
                        FsxResult.Success(Unit)
                    } else {
                        outFile.delete()
                        val msg = "FFmpeg exited with code ${outcome.exitCode}: ${outcome.telemetry.sanitizedStdoutTail.takeLast(180)}"
                        recordMetric(outcome.telemetry, "ffmpeg_fail", 0, 0, ErrorCode.PROCESSING_FAILED, msg)
                        FsxResult.Error(msg, code = ErrorCode.PROCESSING_FAILED, correlationId = corrId)
                    }
                }
                is SubprocessOutcome.TimedOut -> {
                    outFile.delete()
                    recordMetric(outcome.telemetry, "ffmpeg_timeout", 0, 0, ErrorCode.TIMEOUT, outcome.timeoutOrigin)
                    FsxResult.Error("FFmpeg transcode timed out (${outcome.timeoutOrigin}).", code = ErrorCode.TIMEOUT, correlationId = corrId)
                }
                is SubprocessOutcome.Cancelled -> {
                    outFile.delete()
                    recordMetric(outcome.telemetry, "ffmpeg_cancel", 0, 0, ErrorCode.CANCELLED, outcome.cancellationOrigin)
                    currentCoroutineContext().ensureActive()
                    FsxResult.Error("FFmpeg transcode cancelled.", code = ErrorCode.CANCELLED, correlationId = corrId)
                }
                is SubprocessOutcome.SpawnFailed -> {
                    outFile.delete()
                    FsxResult.Error("FFmpeg spawn failed: ${outcome.cause.message}", cause = outcome.cause, code = ErrorCode.PROCESSING_FAILED, correlationId = corrId)
                }
                is SubprocessOutcome.OutputLimitExceeded, is SubprocessOutcome.OutputReadFailed -> {
                    outFile.delete()
                    FsxResult.Error("FFmpeg output could not be completely captured.", code = ErrorCode.PROCESSING_FAILED, correlationId = corrId)
                }
            }
        }
    }

    private suspend fun prepareVerifiedPaths(): FsxResult<VerifiedRuntimePaths> {
        val diag = ensureInitialized()
        if (!diag.initState.canAttemptExtraction) {
            return FsxResult.Error(
                message = diag.statusMessage,
                code = if (diag.initState == RuntimeInitState.UNAVAILABLE) ErrorCode.UNSUPPORTED_ABI else ErrorCode.RUNTIME_NOT_READY,
            )
        }
        val paths = runtimeManager.verifiedPaths()
            ?: return FsxResult.Error("Extraction runtime paths are not verified.", code = ErrorCode.RUNTIME_NOT_READY)
        return FsxResult.Success(paths)
    }

    private suspend fun <T> withPermitBounded(
        semaphore: Semaphore,
        queueTimeoutMs: Long,
        queueOrigin: String,
        block: suspend (queueWaitMs: Long) -> FsxResult<T>,
    ): FsxResult<T> {
        val waitStartNano = System.nanoTime()
        val acquired = withTimeoutOrNull(queueTimeoutMs) {
            semaphore.acquire()
            true
        } ?: false
        if (!acquired) {
            return FsxResult.Error(
                message = "Extractor queue busy ($queueOrigin timeout after ${queueTimeoutMs}ms).",
                code = ErrorCode.TIMEOUT,
            )
        }
        val queueWaitMs = ((System.nanoTime() - waitStartNano) / 1_000_000L).coerceAtLeast(0L)
        return try {
            block(queueWaitMs)
        } finally {
            semaphore.release()
        }
    }

    private suspend fun <T> runDeduplicated(
        map: ConcurrentHashMap<String, InFlightShared<T>>,
        key: String,
        block: suspend () -> FsxResult<T>,
    ): FsxResult<T> {
        var created: InFlightShared<T>? = null
        val entry = map.compute(key) { _, existing ->
            if (existing != null && !existing.deferred.isCompleted && existing.runnerJob.isActive) {
                existing.refCount.incrementAndGet()
                existing
            } else {
                val deferred = CompletableDeferred<FsxResult<T>>()
                val job = sharedOpScope.launch {
                    try {
                        deferred.complete(block())
                    } catch (ce: CancellationException) {
                        deferred.cancel(ce)
                    } catch (t: Throwable) {
                        deferred.complete(FsxResult.Error(t.message ?: "Unexpected extraction error", cause = t, code = ErrorCode.EXTRACTION_FAILED))
                    } finally {
                        map.remove(key)
                    }
                }
                InFlightShared(deferred, AtomicInteger(1), job).also { created = it }
            }
        }!!

        return try {
            entry.deferred.await()
        } catch (ce: CancellationException) {
            if (entry.refCount.decrementAndGet() <= 0) {
                entry.runnerJob.cancel(ce)
                map.remove(key, entry)
            }
            throw ce
        }
    }

    private suspend fun <T> retryTransientRead(
        maxRetries: Int = 1,
        block: suspend () -> FsxResult<T>,
    ): FsxResult<T> {
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val res = block()
            if (res !is FsxResult.Error || attempt >= maxRetries) return res
            // Only retry positively identified transient resolver/connection failures. Do not
            // turn queue exhaustion, overall deadlines, TLS validation, authorization, or
            // unsupported media into a longer second attempt.
            val retryable = res.code == ErrorCode.NETWORK_ERROR &&
                YtDlpOutputParser.isTransientNetworkFailure(res.message)
            if (!retryable) return res
            attempt++
            val jitterMs = Random.nextLong(100L, 350L)
            val backoffMs = (350L * (1 shl (attempt - 1))) + jitterMs
            Timber.d("Retrying transient extraction error (${res.code}) after ${backoffMs}ms (attempt $attempt)")
            delay(backoffMs)
        }
    }

    private fun evaluateTrackListOutcome(
        outcome: SubprocessOutcome,
        fallbackPlatform: String?,
        allowEmptyPlaylistSuccess: Boolean,
        onSuccessTracks: ((List<RemoteTrack>) -> Unit)? = null,
    ): FsxResult<List<RemoteTrack>> {
        val corrId = outcome.telemetry.correlationId
        return when (outcome) {
            is SubprocessOutcome.Cancelled -> {
                recordMetric(outcome.telemetry, "cancelled", 0, 0, ErrorCode.CANCELLED, outcome.cancellationOrigin)
                FsxResult.Error("Extraction cancelled.", code = ErrorCode.CANCELLED, correlationId = corrId)
            }
            is SubprocessOutcome.TimedOut -> {
                recordMetric(outcome.telemetry, "timeout", 0, 0, ErrorCode.TIMEOUT, outcome.timeoutOrigin)
                FsxResult.Error(
                    message = "Extractor timed out (${outcome.timeoutOrigin}).",
                    code = ErrorCode.TIMEOUT,
                    correlationId = corrId,
                )
            }
            is SubprocessOutcome.OutputLimitExceeded -> FsxResult.Error(
                "Extractor JSON output exceeded its safe size limit.", code = ErrorCode.PARSE_ERROR, correlationId = corrId,
            )
            is SubprocessOutcome.OutputReadFailed -> FsxResult.Error(
                "Extractor output was interrupted before it could be parsed.", code = ErrorCode.PARSE_ERROR, correlationId = corrId,
            )
            is SubprocessOutcome.SpawnFailed -> {
                recordMetric(outcome.telemetry, "spawn_failed", 0, 0, ErrorCode.RUNTIME_NOT_READY, outcome.cause.message.orEmpty())
                FsxResult.Error(
                    message = "Failed to start extractor runtime: ${outcome.cause.message}",
                    cause = outcome.cause,
                    code = ErrorCode.RUNTIME_NOT_READY,
                    correlationId = corrId,
                )
            }
            is SubprocessOutcome.Completed -> {
                if (outcome.exitCode == 0) runtimeManager.hasWarmPython.set(true)
                val parsed = YtDlpOutputParser.parseStructuredOutput(outcome.stdout, fallbackPlatform)
                when (parsed) {
                    is YtDlpParseOutcome.Parsed -> {
                        if (parsed.tracks.isNotEmpty()) {
                            onSuccessTracks?.invoke(parsed.tracks)
                            recordMetric(
                                outcome.telemetry,
                                if (outcome.exitCode == 0) "parsed_ok" else "partial_ok_nonzero_exit",
                                parsed.rawEntryCount,
                                parsed.tracks.size,
                                null,
                                "${parsed.tracks.size} candidate(s)",
                            )
                            FsxResult.Success(parsed.tracks)
                        } else {
                            val (code, msg) = YtDlpOutputParser.classifyYtDlpError(outcome.stderr, outcome.exitCode)
                            recordMetric(outcome.telemetry, "parsed_empty", parsed.rawEntryCount, 0, code, msg)
                            FsxResult.Error(msg, code = code, correlationId = corrId)
                        }
                    }
                    is YtDlpParseOutcome.EmptySearch -> {
                        if (outcome.exitCode != 0) {
                            val (code, msg) = YtDlpOutputParser.classifyYtDlpError(outcome.stderr, outcome.exitCode)
                            recordMetric(outcome.telemetry, "nonzero_empty", parsed.rawEntryCount, 0, code, msg)
                            FsxResult.Error(msg, code = code, correlationId = corrId)
                        } else if (parsed.skippedNullEntries > 0 && parsed.rawEntryCount == parsed.skippedNullEntries) {
                            val msg = "Extractor returned only empty/unavailable entries."
                            recordMetric(outcome.telemetry, "all_null_entries", parsed.rawEntryCount, 0, ErrorCode.NO_AUDIO_AVAILABLE, msg)
                            FsxResult.Error(msg, code = ErrorCode.NO_AUDIO_AVAILABLE, correlationId = corrId)
                        } else if (allowEmptyPlaylistSuccess) {
                            recordMetric(outcome.telemetry, "zero_results", 0, 0, null, "Genuine empty search")
                            FsxResult.Success(emptyList())
                        } else {
                            val msg = "No playable entries found for this URL."
                            recordMetric(outcome.telemetry, "empty_playlist", 0, 0, ErrorCode.NO_AUDIO_AVAILABLE, msg)
                            FsxResult.Error(msg, code = ErrorCode.NO_AUDIO_AVAILABLE, correlationId = corrId)
                        }
                    }
                    is YtDlpParseOutcome.EmptyOutput -> {
                        val (code, msg) = if (outcome.exitCode != 0) {
                            YtDlpOutputParser.classifyYtDlpError(outcome.stderr, outcome.exitCode)
                        } else {
                            ErrorCode.PARSE_ERROR to parsed.reason
                        }
                        recordMetric(outcome.telemetry, "empty_stdout", 0, 0, code, msg)
                        FsxResult.Error(msg, code = code, correlationId = corrId)
                    }
                    is YtDlpParseOutcome.MalformedOutput -> {
                        val (code, msg) = if (outcome.exitCode != 0 && outcome.stderr.isNotBlank()) {
                            YtDlpOutputParser.classifyYtDlpError(outcome.stderr, outcome.exitCode)
                        } else {
                            ErrorCode.PARSE_ERROR to parsed.reason
                        }
                        recordMetric(outcome.telemetry, "malformed_json", 0, 0, code, msg)
                        FsxResult.Error(msg, code = code, correlationId = corrId)
                    }
                }
            }
        }
    }

    private fun resolveVerifiedOutputFile(
        stagingDir: File,
        reportedPaths: List<String>,
    ): File? {
        val canonicalRoot = stagingDir.canonicalPath
        val audioExts = setOf("mp3", "m4a", "opus", "ogg", "webm", "flac", "wav", "aac", "mp4")

        for (rawPath in reportedPaths.asReversed()) {
            val candidate = File(rawPath)
            val resolved = if (candidate.isAbsolute) candidate else File(stagingDir, rawPath)
            val canonicalPath = runCatching { resolved.canonicalPath }.getOrNull() ?: continue
            if (!canonicalPath.startsWith(canonicalRoot)) continue
            if (resolved.isFile && resolved.length() > 512L && resolved.extension.lowercase() in audioExts) {
                return resolved
            }
        }

        // Verified fallback inside the job-isolated staging directory only (excluding partial/meta files)
        return stagingDir.listFiles()
            ?.filter { f ->
                f.isFile &&
                    !f.name.endsWith(".part") &&
                    !f.name.endsWith(".ytdl") &&
                    !f.name.endsWith(".temp") &&
                    !f.name.endsWith(".json") &&
                    f.extension.lowercase() in audioExts &&
                    f.length() > 512L
            }
            ?.maxByOrNull { it.lastModified() }
    }

    private fun recordMetric(
        telemetry: SubprocessTelemetry,
        parserOutcome: String,
        rawCount: Int,
        filteredCount: Int,
        outcomeCode: ErrorCode?,
        summary: String,
    ) {
        val metric = ExtractionInvocationMetric(
            correlationId = telemetry.correlationId,
            processId = telemetry.processId,
            operationType = telemetry.operationType.name,
            startedAtMs = telemetry.startedAtWallMs,
            queueWaitMs = telemetry.queueWaitMs,
            startupDurationMs = telemetry.processSpawnMs,
            executionDurationMs = telemetry.executionDurationMs,
            totalDurationMs = telemetry.queueWaitMs + telemetry.processSpawnMs + telemetry.executionDurationMs,
            exitCode = telemetry.exitCode,
            stdoutBytes = telemetry.stdoutBytes,
            stderrBytes = telemetry.stderrBytes,
            parserOutcome = parserOutcome,
            rawCandidateCount = rawCount,
            filteredCandidateCount = filteredCount,
            cancellationOrigin = telemetry.cancellationOrigin,
            timeoutOrigin = telemetry.timeoutOrigin,
            outcomeCode = outcomeCode,
            summary = ManagedSubprocessRunner.sanitizeForLogs(summary),
            stdoutComplete = telemetry.stdoutComplete,
            stderrComplete = telemetry.stderrComplete,
            stdoutTruncated = telemetry.stdoutTruncated,
            stderrTruncated = telemetry.stderrTruncated,
            boundedStderrTail = ManagedSubprocessRunner.sanitizeForLogs(telemetry.sanitizedStderrTail),
            failingHostname = YtDlpOutputParser.extractHostname(telemetry.sanitizedStderrTail)
                ?.let(ManagedSubprocessRunner::sanitizeHostname),
            requestedHostname = telemetry.requestedHostname,
            networkFailureKind = YtDlpOutputParser.networkFailureKind(telemetry.sanitizedStderrTail),
            networkContext = if (outcomeCode == ErrorCode.NETWORK_ERROR || outcomeCode == ErrorCode.TIMEOUT) {
                networkContextSnapshot()
            } else null,
        )
        runtimeManager.recordInvocationMetric(metric)
        Timber.d(
            "[${metric.correlationId}/${metric.processId}] ${metric.operationType} " +
                "q=${metric.queueWaitMs}ms exec=${metric.executionDurationMs}ms exit=${metric.exitCode} " +
                "parser=$parserOutcome cand=$filteredCount/$rawCount code=${metric.outcomeCode ?: "OK"}"
        )
    }

    /** Matches youtubedl-android 0.18.1 execute() defaults while retaining the managed process lifecycle. */
    private fun MutableList<String>.addYtDlpRuntimeOptions(paths: VerifiedRuntimePaths) {
        paths.quickJsBin?.let { add("--js-runtimes"); add("quickjs:${it.absolutePath}") }
        paths.ffmpegBin?.let { add("--ffmpeg-location"); add(it.absolutePath) }
    }

    private fun networkContextSnapshot(): String = runCatching {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_NETWORK_STATE) != PackageManager.PERMISSION_GRANTED) {
            return@runCatching "accessNetworkStatePermission=missing"
        }
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
            ?: return@runCatching "connectivityManager=unavailable"
        val network = connectivity.activeNetwork
        val processProxyEnv = listOf("http_proxy", "https_proxy", "HTTP_PROXY", "HTTPS_PROXY")
            .any { !System.getenv(it).isNullOrBlank() }
        if (network == null) {
            return@runCatching "activeNetwork=none processProxyEnv=$processProxyEnv"
        }
        val capabilities = connectivity.getNetworkCapabilities(network)
        val links = connectivity.getLinkProperties(network)
        val transports = buildList {
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("wifi")
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("cellular")
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) add("ethernet")
            if (capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) add("vpn")
        }.ifEmpty { listOf("other_or_unknown") }
        val privateDns = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            links?.isPrivateDnsActive?.toString() ?: "unknown"
        } else {
            "unsupported_api"
        }
        "activeNetwork=present internet=${capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true} " +
            "validated=${capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true} " +
            "transports=${transports.joinToString("+")} privateDnsActive=$privateDns " +
            "dnsServerCount=${links?.dnsServers?.size ?: 0} androidProxyConfigured=${links?.httpProxy != null} " +
            "processProxyEnvConfigured=$processProxyEnv"
    }.getOrElse { "networkSnapshot=failed(${it.javaClass.simpleName})" }

    private fun newCorrId(prefix: String): String =
        "${prefix}_${UUID.randomUUID().toString().take(8)}"

    companion object {
        private const val OUTPUT_PATH_MARKER = "FSX_OUTPUT_PATH:"
        private const val SEARCH_CACHE_TTL_MS = 2 * 60 * 1000L
        private const val INSPECT_CACHE_TTL_MS = 3 * 60 * 1000L
        private const val STREAM_CACHE_TTL_MS = 2 * 60 * 1000L
    }
}

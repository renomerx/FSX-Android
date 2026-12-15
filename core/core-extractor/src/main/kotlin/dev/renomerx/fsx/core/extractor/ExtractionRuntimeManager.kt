/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.extractor

import android.content.Context
import android.os.Build
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.datastore.FsxPreferences
import dev.renomerx.fsx.core.provider.ComponentCheckStatus
import dev.renomerx.fsx.core.provider.DiagnosticCheckResult
import dev.renomerx.fsx.core.provider.DiagnosticComponent
import dev.renomerx.fsx.core.provider.ExtractionInvocationMetric
import dev.renomerx.fsx.core.provider.ExtractionRuntimeDiagnostics
import dev.renomerx.fsx.core.provider.RuntimeHealthState
import dev.renomerx.fsx.core.provider.RuntimeInitState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

data class VerifiedRuntimePaths(
    val nativeDir: File,
    val pythonBin: File,
    val quickJsBin: File?,
    val ffmpegBin: File?,
    val ffprobeBin: File?,
    val ytdlpBin: File,
    val sslCertFile: File,
    val ytdlpCacheDir: File,
    val ytdlpEnvironment: Map<String, String>,
    val ffmpegEnvironment: Map<String, String>,
)

/**
 * Application-scoped manager owning asynchronous initialization, native binary verification,
 * controlled OTA updates with rollback protection, bounded telemetry ring buffer, and
 * operation-specific operational diagnostics for Python, yt-dlp, FFmpeg, FFprobe, and Media3.
 */
@Singleton
class ExtractionRuntimeManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferences: FsxPreferences,
) {
    private val subprocessRunner: SubprocessExecutor = ManagedSubprocessRunner()
    private val lifecycleMutex = Mutex()
    private val activeOperations = AtomicInteger(0)
    private val updateInProgress = AtomicBoolean(false)
    internal val hasWarmPython = AtomicBoolean(false)

    private val metricsLock = Any()
    private val recentMetricsBuffer = ArrayDeque<ExtractionInvocationMetric>(MAX_RECENT_METRICS)

    private val _state = MutableStateFlow(initialSnapshot())
    val state: StateFlow<ExtractionRuntimeDiagnostics> = _state.asStateFlow()

    @Volatile
    private var lastVerifiedPaths: VerifiedRuntimePaths? = null

    private fun initialSnapshot(): ExtractionRuntimeDiagnostics {
        val abis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        return ExtractionRuntimeDiagnostics(
            initState = RuntimeInitState.UNINITIALIZED,
            healthState = RuntimeHealthState.NOT_INITIALIZED,
            ytdlpVersion = runCatching { YoutubeDL.getInstance().version(context) }.getOrNull(),
            ffmpegAvailable = false,
            supportedAbis = abis,
            statusMessage = "Extraction runtime not initialized.",
            componentChecks = defaultUncheckedComponents(),
        )
    }

    fun tryEnterActiveOperation(): Boolean {
        if (updateInProgress.get()) return false
        activeOperations.incrementAndGet()
        if (updateInProgress.get()) {
            activeOperations.decrementAndGet()
            return false
        }
        return true
    }

    fun exitActiveOperation() {
        val cur = activeOperations.decrementAndGet()
        if (cur < 0) activeOperations.set(0)
    }

    fun recordInvocationMetric(metric: ExtractionInvocationMetric) {
        synchronized(metricsLock) {
            while (recentMetricsBuffer.size >= MAX_RECENT_METRICS) {
                recentMetricsBuffer.removeFirst()
            }
            recentMetricsBuffer.addLast(metric)
            val snapshotList = recentMetricsBuffer.toList()
            val cur = _state.value
            val isFailure = metric.outcomeCode != null && metric.outcomeCode != ErrorCode.CANCELLED
            val affectedComponent = if (isFailure) when (metric.operationType) {
                "SEARCH" -> DiagnosticComponent.LIVE_CANDIDATE_DISCOVERY
                "INSPECT_URL" -> DiagnosticComponent.DETAILED_MEDIA_INSPECTION
                "RESOLVE_STREAM" -> DiagnosticComponent.MEDIA3_PLAYBACK
                "DOWNLOAD" -> DiagnosticComponent.AUTHORIZED_AUDIO_ACQUISITION
                "FFMPEG_PROBE", "FFMPEG_TRANSCODE" -> DiagnosticComponent.FFMPEG_PROCESSING
                else -> null
            } else null
            val affectedLabel = when (affectedComponent) {
                DiagnosticComponent.LIVE_CANDIDATE_DISCOVERY -> "Live Candidate Discovery"
                DiagnosticComponent.DETAILED_MEDIA_INSPECTION -> "Detailed Media Inspection"
                DiagnosticComponent.MEDIA3_PLAYBACK -> "Media3 Playback & Stream Resolution"
                DiagnosticComponent.AUTHORIZED_AUDIO_ACQUISITION -> "Authorized Audio Acquisition"
                DiagnosticComponent.FFMPEG_PROCESSING -> "FFmpeg Processing"
                else -> ""
            }
            val checks = if (affectedComponent == null) cur.componentChecks else {
                val failureSummary = "Recent ${metric.operationType} failed (${metric.outcomeCode}); ${metric.summary}"
                val matching = cur.componentChecks.any { it.component == affectedComponent }
                val updated = cur.componentChecks.map { check ->
                    if (check.component == affectedComponent) check.copy(
                        label = affectedLabel,
                        status = ComponentCheckStatus.DEGRADED,
                        summary = failureSummary,
                        checkedAtMs = metric.startedAtMs,
                    ) else check
                }
                if (matching) updated else updated + DiagnosticCheckResult(
                    component = affectedComponent,
                    label = affectedLabel,
                    status = ComponentCheckStatus.DEGRADED,
                    summary = failureSummary,
                    checkedAtMs = metric.startedAtMs,
                )
            }
            _state.value = cur.copy(
                initState = if (affectedComponent != null && cur.initState == RuntimeInitState.READY) RuntimeInitState.DEGRADED else cur.initState,
                healthState = if (affectedComponent != null && cur.healthState == RuntimeHealthState.OPERATIONAL) RuntimeHealthState.DEGRADED else cur.healthState,
                statusMessage = if (affectedComponent != null) "$affectedLabel has a recent failed operation (${metric.outcomeCode})" else cur.statusMessage,
                componentChecks = checks,
                recentMetrics = snapshotList,
                lastFailureReason = if (isFailure) "${metric.operationType}: ${metric.summary}" else cur.lastFailureReason,
                lastFailureAtMs = if (isFailure) metric.startedAtMs else cur.lastFailureAtMs,
            )
        }
    }

    fun recentMetricsSnapshot(): List<ExtractionInvocationMetric> = synchronized(metricsLock) {
        recentMetricsBuffer.toList()
    }

    suspend fun ensureInitialized(forceRetry: Boolean = false): ExtractionRuntimeDiagnostics =
        lifecycleMutex.withLock {
            val current = _state.value
            if (!forceRetry && current.initState.canAttemptExtraction && lastVerifiedPaths != null) {
                return current
            }
            if (!forceRetry && current.initState == RuntimeInitState.UNAVAILABLE) {
                return current
            }

            return withContext(Dispatchers.IO) {
                val abis = Build.SUPPORTED_ABIS?.toList().orEmpty()
                if (abis.none { it in SUPPORTED_ABIS }) {
                    val unavail = ExtractionRuntimeDiagnostics(
                        initState = RuntimeInitState.UNAVAILABLE,
                        healthState = RuntimeHealthState.FAILED,
                        supportedAbis = abis,
                        statusMessage = "Unsupported device CPU architecture: ${abis.joinToString()}",
                        recoveryHint = "Bundled binaries require arm64-v8a, armeabi-v7a, x86_64, or x86.",
                        componentChecks = defaultUncheckedComponents(),
                    )
                    _state.value = unavail
                    return@withContext unavail
                }

                val nativeDir = File(context.applicationInfo.nativeLibraryDir)
                val pythonBin = File(nativeDir, "libpython.so")
                val pythonZip = File(nativeDir, "libpython.zip.so")
                if (!pythonBin.exists() || !pythonZip.exists()) {
                    val missing = ExtractionRuntimeDiagnostics(
                        initState = RuntimeInitState.FAILED,
                        healthState = RuntimeHealthState.FAILED,
                        supportedAbis = abis,
                        statusMessage = "Missing bundled native extractor libraries in nativeLibraryDir.",
                        recoveryHint = "Ensure extractNativeLibs=true is intact and reinstall the APK.",
                        componentChecks = defaultUncheckedComponents(),
                    )
                    _state.value = missing
                    return@withContext missing
                }

                _state.value = _state.value.copy(
                    initState = RuntimeInitState.INITIALIZING,
                    healthState = RuntimeHealthState.INITIALIZING,
                    statusMessage = "Unpacking Python, yt-dlp, and FFmpeg runtimes…",
                    recoveryHint = null,
                )

                try {
                    YoutubeDL.getInstance().init(context)
                    var ffmpegInitOk = false
                    runCatching {
                        FFmpeg.getInstance().init(context)
                        ffmpegInitOk = true
                    }.onFailure { err ->
                        Timber.w(err, "FFmpeg initialization failed; continuing with core yt-dlp runtime")
                    }

                    val paths = buildVerifiedPaths(nativeDir)
                    if (!paths.ytdlpBin.exists() || !paths.sslCertFile.exists()) {
                        val failed = ExtractionRuntimeDiagnostics(
                            initState = RuntimeInitState.FAILED,
                            healthState = RuntimeHealthState.FAILED,
                            supportedAbis = abis,
                            statusMessage = "Runtime unpacked incompletely (yt-dlp or TLS certificate bundle missing).",
                            recoveryHint = "Check internal storage free space and tap Re-initialize.",
                            componentChecks = defaultUncheckedComponents(),
                        )
                        _state.value = failed
                        return@withContext failed
                    }
                    lastVerifiedPaths = paths

                    val ver = runCatching { YoutubeDL.getInstance().version(context) }
                        .getOrNull()
                        ?.takeIf { it.isNotBlank() }
                        ?: "bundled"
                    val lastUpdMs = runCatching { preferences.lastRuntimeUpdateAtMs.first() }
                        .getOrNull()
                        ?.takeIf { it > 0L }

                    val ffmpegReady = ffmpegInitOk && paths.ffmpegBin != null
                    val ffprobeReady = ffmpegInitOk && paths.ffprobeBin != null
                    val initialized = _state.value.copy(
                        initState = RuntimeInitState.INITIALIZED,
                        healthState = RuntimeHealthState.INITIALIZED,
                        ytdlpVersion = ver,
                        ffmpegAvailable = ffmpegReady,
                        ffprobeAvailable = ffprobeReady,
                        supportedAbis = abis,
                        lastUpdatedAtMs = lastUpdMs,
                        statusMessage = "Runtime unpacked (yt-dlp $ver; tap Run Diagnostics to verify live execution).",
                        recoveryHint = null,
                        componentChecks = buildInitializedComponentChecks(paths),
                    )
                    _state.value = initialized
                    Timber.i("FSX Extractor INITIALIZED: yt-dlp=$ver, ffmpeg=$ffmpegReady, ffprobe=$ffprobeReady, abis=$abis")
                    initialized
                } catch (e: Exception) {
                    Timber.e(e, "Failed to initialize youtubedl-android")
                    val failed = ExtractionRuntimeDiagnostics(
                        initState = RuntimeInitState.FAILED,
                        healthState = RuntimeHealthState.FAILED,
                        supportedAbis = abis,
                        statusMessage = "Runtime initialization failed: ${e.message ?: "unknown error"}",
                        recoveryHint = "Check available internal storage (>=100 MB free) and tap Retry Initialization.",
                        lastFailureReason = e.message,
                        lastFailureAtMs = System.currentTimeMillis(),
                        componentChecks = defaultUncheckedComponents(),
                    )
                    _state.value = failed
                    failed
                }
            }
        }

    /**
     * Executes independent checks; unexercised end-to-end capabilities remain explicitly NOT_CHECKED.
     * Binary unpacking alone never yields [RuntimeHealthState.OPERATIONAL].
     */
    suspend fun runDiagnostics(
        includeNetworkProbe: Boolean = true,
        runner: SubprocessExecutor = subprocessRunner,
    ): ExtractionRuntimeDiagnostics {
        val initSnap = ensureInitialized()
        if (!initSnap.initState.canAttemptExtraction) return initSnap
        val paths = lastVerifiedPaths ?: return initSnap

        return lifecycleMutex.withLock {
            withContext(Dispatchers.IO) {
                val now = System.currentTimeMillis()
                _state.value = _state.value.copy(
                    initState = RuntimeInitState.CHECKING,
                    healthState = RuntimeHealthState.CHECKING,
                    statusMessage = "Running independent extraction & media diagnostics…",
                )

                val checks = mutableListOf<DiagnosticCheckResult>()
                val corrId = "diag_${UUID.randomUUID().toString().take(8)}"

                // 1. Python execution check
                val pyCheck = checkPythonExecution(corrId, paths, runner)
                checks += pyCheck
                val detectedPyVer = pyCheck.detail

                // 2. yt-dlp execution check
                val ytdlpCheck = checkYtDlpExecution(corrId, paths, runner)
                checks += ytdlpCheck
                val detectedYtdlpVer = ytdlpCheck.detail ?: initSnap.ytdlpVersion

                // 3. Structured JSON parser check (controlled fixture)
                val parserCheck = checkStructuredOutputParser()
                checks += parserCheck

                // 4. FFmpeg / FFprobe processing capability check
                val (ffmpegCheck, detectedFfmpegVer) = checkFfmpegProcessing(corrId, paths, runner)
                checks += ffmpegCheck

                // 5. Live candidate discovery (network probe only when explicitly requested)
                val candidateDiscoveryCheck = if (includeNetworkProbe && ytdlpCheck.status == ComponentCheckStatus.PASSED) {
                    checkLiveCandidateDiscovery(corrId, paths, runner)
                } else {
                    DiagnosticCheckResult(
                        component = DiagnosticComponent.LIVE_CANDIDATE_DISCOVERY,
                        label = "Live Candidate Discovery",
                        status = if (ytdlpCheck.status == ComponentCheckStatus.PASSED) ComponentCheckStatus.NOT_CHECKED else ComponentCheckStatus.FAILED,
                        summary = if (ytdlpCheck.status == ComponentCheckStatus.PASSED) {
                            "Network probe skipped (offline or local check mode)."
                        } else {
                            "Skipped because yt-dlp execution check failed."
                        },
                        checkedAtMs = System.currentTimeMillis(),
                    )
                }
                checks += candidateDiscoveryCheck
                checks += untestedCapability(
                    DiagnosticComponent.DETAILED_MEDIA_INSPECTION,
                    "Detailed Media Inspection",
                    "No selected, known-permitted media fixture was inspected in this diagnostic run",
                )

                // 6. Full-length authorized acquisition is deliberately not inferred from search.

                val acquisitionCheck = checkAuthorizedAcquisitionCapability(paths, candidateDiscoveryCheck)
                checks += acquisitionCheck
                checks += untestedCapability(
                    DiagnosticComponent.FFPROBE_VERIFICATION,
                    "FFprobe Verification",
                    if (paths.ffprobeBin != null) "FFprobe binary present; real media verification has not run" else "FFprobe binary unavailable",
                    status = if (paths.ffprobeBin != null) ComponentCheckStatus.NOT_CHECKED else ComponentCheckStatus.DEGRADED,
                )
                checks += untestedCapability(
                    DiagnosticComponent.METADATA_INJECTION,
                    "Embedded Metadata & Artwork",
                    "No completed audio file was available for metadata/artwork round-trip verification",
                )

                // Media3 cache readiness is not audible playback verification.
                val playbackCheck = checkMedia3PlaybackReadiness()
                checks += playbackCheck
                checks += untestedCapability(
                    DiagnosticComponent.OFFLINE_LIBRARY_PUBLICATION,
                    "Offline Library Publication",
                    "No acquisition was published and reopened for offline playback",
                )

                val coreFailed = pyCheck.status == ComponentCheckStatus.FAILED ||
                    ytdlpCheck.status == ComponentCheckStatus.FAILED ||
                    parserCheck.status == ComponentCheckStatus.FAILED
                val anyDegradedOrFailed = checks.any {
                    it.status == ComponentCheckStatus.FAILED || it.status == ComponentCheckStatus.DEGRADED
                }
                val anyCriticalNotTested = checks.any { it.status == ComponentCheckStatus.NOT_CHECKED }

                val (finalInitState, finalHealthState, summaryMsg) = when {
                    coreFailed -> Triple(
                        RuntimeInitState.FAILED,
                        RuntimeHealthState.FAILED,
                        checks.firstOrNull { it.status == ComponentCheckStatus.FAILED }?.summary
                            ?: "Core runtime checks failed.",
                    )
                    anyDegradedOrFailed -> Triple(
                        RuntimeInitState.DEGRADED,
                        RuntimeHealthState.DEGRADED,
                        checks.firstOrNull { it.status == ComponentCheckStatus.FAILED || it.status == ComponentCheckStatus.DEGRADED }?.summary
                            ?: "Runtime operational with degraded component(s).",
                    )
                    anyCriticalNotTested -> Triple(
                        RuntimeInitState.INITIALIZED,
                        RuntimeHealthState.INITIALIZED,
                        "Runtime components initialized; one or more end-to-end capabilities remain untested.",
                    )
                    else -> Triple(
                        RuntimeInitState.READY,
                        RuntimeHealthState.OPERATIONAL,
                        "All required runtime and media capability checks passed (yt-dlp ${detectedYtdlpVer ?: "ready"}, FFmpeg ${detectedFfmpegVer ?: "ready"}).",
                    )
                }

                val firstFailure = checks.firstOrNull { it.status == ComponentCheckStatus.FAILED }?.summary
                val updated = _state.value.copy(
                    initState = finalInitState,
                    healthState = finalHealthState,
                    ytdlpVersion = detectedYtdlpVer,
                    pythonVersion = detectedPyVer,
                    ffmpegAvailable = ffmpegCheck.status != ComponentCheckStatus.FAILED && paths.ffmpegBin != null,
                    ffmpegVersion = detectedFfmpegVer ?: _state.value.ffmpegVersion,
                    ffprobeAvailable = paths.ffprobeBin != null,
                    statusMessage = summaryMsg,
                    recoveryHint = if (finalHealthState == RuntimeHealthState.FAILED || finalHealthState == RuntimeHealthState.DEGRADED) {
                        "Check network/TLS connectivity or tap Re-initialize / Update yt-dlp."
                    } else null,
                    componentChecks = checks,
                    lastSuccessfulTestAtMs = if (finalHealthState == RuntimeHealthState.OPERATIONAL) System.currentTimeMillis() else _state.value.lastSuccessfulTestAtMs,
                    lastFailureReason = firstFailure ?: _state.value.lastFailureReason,
                    lastFailureAtMs = if (firstFailure != null) now else _state.value.lastFailureAtMs,
                    recentMetrics = recentMetricsSnapshot(),
                )
                _state.value = updated
                updated
            }
        }
    }

    suspend fun updateRuntime(): FsxResult<String> = lifecycleMutex.withLock {
        val prev = _state.value
        if (!prev.initState.canAttemptExtraction) {
            val initRes = withContext(Dispatchers.IO) {
                runCatching {
                    YoutubeDL.getInstance().init(context)
                    runCatching { FFmpeg.getInstance().init(context) }
                }
            }
            if (initRes.isFailure) {
                return FsxResult.Error(
                    message = "Initialize the runtime before updating.",
                    code = ErrorCode.RUNTIME_NOT_READY,
                )
            }
        }

        updateInProgress.set(true)
        try {
            // Wait briefly for in-flight extraction subprocesses to finish cleanly
            var waitedMs = 0L
            while (activeOperations.get() > 0 && waitedMs < 5_000L) {
                delay(100L)
                waitedMs += 100L
            }
            if (activeOperations.get() > 0) {
                return FsxResult.Error(
                    message = "Cannot update extraction runtime while ${activeOperations.get()} extraction(s) are active.",
                    code = ErrorCode.RUNTIME_UPDATE_FAILED,
                )
            }

            return withContext(Dispatchers.IO) {
                val nativeDir = File(context.applicationInfo.nativeLibraryDir)
                val pathsBefore = buildVerifiedPaths(nativeDir)
                val backupFile = File(pathsBefore.ytdlpBin.parentFile, "yt-dlp.rollback.bak")
                if (pathsBefore.ytdlpBin.exists()) {
                    runCatching { pathsBefore.ytdlpBin.copyTo(backupFile, overwrite = true) }
                }

                _state.value = prev.copy(
                    initState = RuntimeInitState.UPDATING,
                    healthState = RuntimeHealthState.INITIALIZING,
                    statusMessage = "Updating official yt-dlp stable release…",
                    recoveryHint = null,
                )
                try {
                    val status = YoutubeDL.getInstance().updateYoutubeDL(
                        context,
                        YoutubeDL.UpdateChannel.STABLE,
                    )
                    val pathsAfter = buildVerifiedPaths(nativeDir)
                    lastVerifiedPaths = pathsAfter

                    // Post-update execution verification before accepting update
                    val pyVerCheck = checkYtDlpExecution("upd_${UUID.randomUUID().toString().take(6)}", pathsAfter, subprocessRunner)
                    if (pyVerCheck.status == ComponentCheckStatus.FAILED) {
                        // Automatic rollback
                        if (backupFile.exists()) {
                            runCatching { backupFile.copyTo(pathsAfter.ytdlpBin, overwrite = true) }
                        }
                        _state.value = prev.copy(
                            statusMessage = "Updated yt-dlp failed verification; rolled back to previous working binary.",
                            lastFailureReason = pyVerCheck.summary,
                            lastFailureAtMs = System.currentTimeMillis(),
                        )
                        return@withContext FsxResult.Error(
                            message = "Updated runtime failed self-check (${pyVerCheck.summary}); rolled back safely.",
                            code = ErrorCode.RUNTIME_UPDATE_FAILED,
                        )
                    }

                    val ver = pyVerCheck.detail
                        ?: runCatching { YoutubeDL.getInstance().version(context) }.getOrNull()
                        ?: "updated"
                    val now = System.currentTimeMillis()
                    runCatching { preferences.setLastRuntimeUpdate(ver, now) }

                    val summary = when (status) {
                        YoutubeDL.UpdateStatus.DONE -> "Updated & verified yt-dlp $ver"
                        YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "yt-dlp is already up to date ($ver)"
                        null -> "Runtime verified ($ver)"
                    }

                    _state.value = _state.value.copy(
                        initState = RuntimeInitState.INITIALIZED,
                        healthState = RuntimeHealthState.INITIALIZED,
                        ytdlpVersion = ver,
                        ffmpegAvailable = pathsAfter.ffmpegBin != null,
                        ffprobeAvailable = pathsAfter.ffprobeBin != null,
                        lastUpdatedAtMs = now,
                        statusMessage = summary,
                        recoveryHint = null,
                    )
                    FsxResult.Success(summary)
                } catch (e: Exception) {
                    Timber.e(e, "yt-dlp runtime update failed")
                    if (backupFile.exists() && !pathsBefore.ytdlpBin.exists()) {
                        runCatching { backupFile.copyTo(pathsBefore.ytdlpBin, overwrite = true) }
                    }
                    _state.value = prev.copy(
                        statusMessage = "Update check failed (${e.message?.take(80) ?: "network"}); previous runtime retained.",
                        recoveryHint = "Check network connectivity and retry update.",
                        lastFailureReason = e.message,
                        lastFailureAtMs = System.currentTimeMillis(),
                    )
                    FsxResult.Error(
                        message = "Runtime update failed: ${e.message ?: "Unable to download update"}",
                        cause = e,
                        code = ErrorCode.RUNTIME_UPDATE_FAILED,
                    )
                }
            }
        } finally {
            updateInProgress.set(false)
        }
    }

    suspend fun rollbackRuntime(): FsxResult<String> = lifecycleMutex.withLock {
        if (activeOperations.get() > 0) {
            return FsxResult.Error("Stop active extractions before rolling back runtime.", code = ErrorCode.RUNTIME_UPDATE_FAILED)
        }
        return withContext(Dispatchers.IO) {
            val nativeDir = File(context.applicationInfo.nativeLibraryDir)
            val paths = buildVerifiedPaths(nativeDir)
            val backupFile = File(paths.ytdlpBin.parentFile, "yt-dlp.rollback.bak")
            if (!backupFile.exists() || backupFile.length() < 1024L) {
                return@withContext FsxResult.Error(
                    message = "No previous runtime backup is available for rollback.",
                    code = ErrorCode.FILE_NOT_FOUND,
                )
            }
            backupFile.copyTo(paths.ytdlpBin, overwrite = true)
            lastVerifiedPaths = buildVerifiedPaths(nativeDir)
            val check = checkYtDlpExecution("rb_${UUID.randomUUID().toString().take(6)}", paths, subprocessRunner)
            if (check.status == ComponentCheckStatus.PASSED) {
                val ver = check.detail ?: "restored"
                _state.value = _state.value.copy(
                    initState = RuntimeInitState.INITIALIZED,
                    healthState = RuntimeHealthState.INITIALIZED,
                    ytdlpVersion = ver,
                    statusMessage = "Rolled back yt-dlp to $ver",
                )
                FsxResult.Success("Rolled back yt-dlp to $ver")
            } else {
                FsxResult.Error("Rollback binary failed verification: ${check.summary}", code = ErrorCode.RUNTIME_UPDATE_FAILED)
            }
        }
    }

    fun hasRollbackBackup(): Boolean {
        val baseDir = File(context.noBackupFilesDir, YoutubeDL.baseName)
        val backup = File(baseDir, "yt-dlp/yt-dlp.rollback.bak")
        return backup.exists() && backup.length() > 1024L
    }

    fun verifiedPaths(): VerifiedRuntimePaths? = lastVerifiedPaths

    fun ffmpegBinary(): File? = lastVerifiedPaths?.ffmpegBin
        ?: File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so").takeIf { it.exists() }

    fun ffprobeBinary(): File? = lastVerifiedPaths?.ffprobeBin
        ?: File(context.applicationInfo.nativeLibraryDir, "libffprobe.so").takeIf { it.exists() }

    fun ffmpegLdLibraryPath(): String {
        val baseDir = File(context.noBackupFilesDir, YoutubeDL.baseName)
        val packagesDir = File(baseDir, "packages")
        return listOf(
            File(packagesDir, "ffmpeg/usr/lib").absolutePath,
            File(packagesDir, "python/usr/lib").absolutePath,
            context.applicationInfo.nativeLibraryDir,
        ).joinToString(":")
    }

    fun subprocessExecutor(): SubprocessExecutor = subprocessRunner

    fun exportSanitizedDiagnosticsReport(): String {
        val st = _state.value
        return buildString {
            appendLine("=== FSX Extraction Runtime Diagnostics ===")
            appendLine("Health State: ${st.healthState.name} (Init: ${st.initState.name})")
            appendLine("ABIs: ${st.supportedAbis.joinToString(", ")}")
            appendLine("Python: ${st.pythonVersion ?: "unverified"}")
            appendLine("yt-dlp: ${st.ytdlpVersion ?: "unverified"}")
            appendLine("FFmpeg: ${if (st.ffmpegAvailable) st.ffmpegVersion ?: "available" else "unavailable"} (ffprobe=${st.ffprobeAvailable})")
            appendLine("Status: ${st.statusMessage}")
            st.lastSuccessfulTestAtMs?.let { appendLine("Last Successful Test (epochMs): $it") }
            st.lastFailureReason?.let { appendLine("Last Failure: ${ManagedSubprocessRunner.sanitizeForLogs(it)}") }
            appendLine()
            appendLine("--- Component Checks ---")
            st.componentChecks.forEach { chk ->
                appendLine("- [${chk.status.name}] ${chk.label}: ${chk.summary}${chk.durationMs?.let { " (${it}ms)" }.orEmpty()}")
            }
            if (st.recentMetrics.isNotEmpty()) {
                appendLine()
                appendLine("--- Recent Invocations (${st.recentMetrics.size}) ---")
                st.recentMetrics.takeLast(10).forEach { m ->
                    appendLine(
                        "- ${m.correlationId}/${m.processId} [${m.operationType}] " +
                            "qWait=${m.queueWaitMs}ms spawn=${m.processSpawnMsCheck()} exec=${m.executionDurationMs}ms " +
                            "exit=${m.exitCode} out=${m.stdoutBytes}B err=${m.stderrBytes}B " +
                            "parser=${m.parserOutcome} raw=${m.rawCandidateCount} filtered=${m.filteredCandidateCount} " +
                            "stdoutComplete=${m.stdoutComplete} stderrComplete=${m.stderrComplete} " +
                            "truncated=${m.stdoutTruncated}/${m.stderrTruncated} " +
                            "code=${m.outcomeCode ?: "OK"} ${m.cancelOrTimeoutSuffix()} " +
                            "requestedHost=${m.requestedHostname ?: "unknown"} failingHost=${m.failingHostname ?: "not-emitted"} " +
                            "networkFailure=${m.networkFailureKind ?: "unclassified"} network=${m.networkContext ?: "not-captured"} " +
                            "stderr=${ManagedSubprocessRunner.sanitizeForLogs(m.boundedStderrTail)}"
                    )
                }
            }
        }
    }

    private fun ExtractionInvocationMetric.processSpawnMsCheck(): String = "${startupDurationMs}ms"
    private fun ExtractionInvocationMetric.cancelOrTimeoutSuffix(): String = listOfNotNull(
        cancellationOrigin?.let { "cancel=$it" },
        timeoutOrigin?.let { "timeout=$it" },
    ).joinToString(" ")

    private fun buildVerifiedPaths(nativeDir: File): VerifiedRuntimePaths {
        val baseDir = File(context.noBackupFilesDir, YoutubeDL.baseName)
        val packagesDir = File(baseDir, "packages")
        val pythonDir = File(packagesDir, "python")
        val ffmpegDir = File(packagesDir, "ffmpeg")
        val aria2cDir = File(packagesDir, "aria2c")

        val pythonBin = File(nativeDir, "libpython.so")
        val quickJsBin = File(nativeDir, "libqjs.so").takeIf { it.exists() }
        val ffmpegBin = File(nativeDir, "libffmpeg.so").takeIf { it.exists() }
        val ffprobeBin = File(nativeDir, "libffprobe.so").takeIf { it.exists() }
        val ytdlpBin = File(baseDir, "yt-dlp/yt-dlp")
        val sslCertFile = File(pythonDir, "usr/etc/tls/cert.pem")
        val ytdlpCacheDir = File(context.cacheDir, "ytdlp_cache").apply { if (!exists()) mkdirs() }

        val ldLibPath = listOf(
            File(pythonDir, "usr/lib").absolutePath,
            File(ffmpegDir, "usr/lib").absolutePath,
            File(aria2cDir, "usr/lib").absolutePath,
            nativeDir.absolutePath,
        ).joinToString(":")

        val pythonHome = File(pythonDir, "usr").absolutePath
        val pathEnv = "${System.getenv("PATH").orEmpty()}:${nativeDir.absolutePath}"

        val ytdlpEnv = mapOf(
            "LD_LIBRARY_PATH" to ldLibPath,
            "SSL_CERT_FILE" to sslCertFile.absolutePath,
            "PATH" to pathEnv,
            "PYTHONHOME" to pythonHome,
            "HOME" to pythonHome,
            "TMPDIR" to context.cacheDir.absolutePath,
        )

        val ffmpegEnv = mapOf(
            "LD_LIBRARY_PATH" to ldLibPath,
            "PATH" to pathEnv,
            "TMPDIR" to context.cacheDir.absolutePath,
        )

        return VerifiedRuntimePaths(
            nativeDir = nativeDir,
            pythonBin = pythonBin,
            quickJsBin = quickJsBin,
            ffmpegBin = ffmpegBin,
            ffprobeBin = ffprobeBin,
            ytdlpBin = ytdlpBin,
            sslCertFile = sslCertFile,
            ytdlpCacheDir = ytdlpCacheDir,
            ytdlpEnvironment = ytdlpEnv,
            ffmpegEnvironment = ffmpegEnv,
        )
    }

    private suspend fun checkPythonExecution(
        corrId: String,
        paths: VerifiedRuntimePaths,
        runner: SubprocessExecutor,
    ): DiagnosticCheckResult {
        val spec = SubprocessSpec(
            correlationId = corrId,
            operationType = ExtractionOperationType.HEALTH_CHECK,
            command = listOf(paths.pythonBin.absolutePath, "--version"),
            environment = paths.ytdlpEnvironment,
            budget = SubprocessTimeoutBudget(5_000L, 12_000L, 10_000L, 15_000L),
        )
        return when (val out = runner.run(spec)) {
            is SubprocessOutcome.Completed -> {
                val txt = (out.stdout + "\n" + out.stderr).trim()
                if (out.exitCode == 0 && txt.contains("Python", ignoreCase = true)) {
                    hasWarmPython.set(true)
                    val ver = txt.lineSequence().firstOrNull { "Python" in it }?.trim()
                    DiagnosticCheckResult(
                        component = DiagnosticComponent.PYTHON_EXECUTION,
                        label = "Python Execution",
                        status = ComponentCheckStatus.PASSED,
                        summary = ver ?: "Python runtime executed successfully",
                        durationMs = out.telemetry.executionDurationMs,
                        checkedAtMs = System.currentTimeMillis(),
                        detail = ver,
                    )
                } else {
                    DiagnosticCheckResult(
                        component = DiagnosticComponent.PYTHON_EXECUTION,
                        label = "Python Execution",
                        status = ComponentCheckStatus.FAILED,
                        summary = "Python exited with code ${out.exitCode}: ${out.telemetry.sanitizedStderrTail}",
                        durationMs = out.telemetry.executionDurationMs,
                        checkedAtMs = System.currentTimeMillis(),
                    )
                }
            }
            is SubprocessOutcome.TimedOut -> DiagnosticCheckResult(
                component = DiagnosticComponent.PYTHON_EXECUTION,
                label = "Python Execution",
                status = ComponentCheckStatus.FAILED,
                summary = "Python execution timed out (${out.timeoutOrigin})",
                durationMs = out.telemetry.executionDurationMs,
                checkedAtMs = System.currentTimeMillis(),
            )
            is SubprocessOutcome.Cancelled -> DiagnosticCheckResult(
                component = DiagnosticComponent.PYTHON_EXECUTION,
                label = "Python Execution",
                status = ComponentCheckStatus.FAILED,
                summary = "Python check cancelled (${out.cancellationOrigin})",
                checkedAtMs = System.currentTimeMillis(),
            )
            is SubprocessOutcome.OutputLimitExceeded, is SubprocessOutcome.OutputReadFailed -> DiagnosticCheckResult(
                component = DiagnosticComponent.PYTHON_EXECUTION,
                label = "Python Execution",
                status = ComponentCheckStatus.FAILED,
                summary = "Python Execution output was incomplete or exceeded its limit",
                checkedAtMs = System.currentTimeMillis(),
            )
            is SubprocessOutcome.SpawnFailed -> DiagnosticCheckResult(
                component = DiagnosticComponent.PYTHON_EXECUTION,
                label = "Python Execution",
                status = ComponentCheckStatus.FAILED,
                summary = "Failed to spawn libpython.so: ${out.cause.message}",
                checkedAtMs = System.currentTimeMillis(),
            )
        }
    }

    private suspend fun checkYtDlpExecution(
        corrId: String,
        paths: VerifiedRuntimePaths,
        runner: SubprocessExecutor,
    ): DiagnosticCheckResult {
        val spec = SubprocessSpec(
            correlationId = corrId,
            operationType = ExtractionOperationType.VERSION_CHECK,
            command = listOf(paths.pythonBin.absolutePath, paths.ytdlpBin.absolutePath, "--version", "--no-update"),
            environment = paths.ytdlpEnvironment,
            budget = SubprocessTimeoutBudget(5_000L, 18_000L, 12_000L, 25_000L),
        )
        return when (val out = runner.run(spec)) {
            is SubprocessOutcome.Completed -> {
                val ver = out.stdout.trim().lineSequence().firstOrNull()?.trim()
                if (out.exitCode == 0 && !ver.isNullOrBlank()) {
                    hasWarmPython.set(true)
                    DiagnosticCheckResult(
                        component = DiagnosticComponent.YTDLP_EXECUTION,
                        label = "yt-dlp Execution",
                        status = ComponentCheckStatus.PASSED,
                        summary = "yt-dlp $ver executed (${out.telemetry.executionDurationMs}ms)",
                        durationMs = out.telemetry.executionDurationMs,
                        checkedAtMs = System.currentTimeMillis(),
                        detail = ver,
                    )
                } else {
                    DiagnosticCheckResult(
                        component = DiagnosticComponent.YTDLP_EXECUTION,
                        label = "yt-dlp Execution",
                        status = ComponentCheckStatus.FAILED,
                        summary = "yt-dlp exited ${out.exitCode}: ${out.telemetry.sanitizedStderrTail.ifBlank { "no output" }}",
                        durationMs = out.telemetry.executionDurationMs,
                        checkedAtMs = System.currentTimeMillis(),
                    )
                }
            }
            is SubprocessOutcome.TimedOut -> DiagnosticCheckResult(
                component = DiagnosticComponent.YTDLP_EXECUTION,
                label = "yt-dlp Execution",
                status = ComponentCheckStatus.FAILED,
                summary = "yt-dlp timed out (${out.timeoutOrigin})",
                durationMs = out.telemetry.executionDurationMs,
                checkedAtMs = System.currentTimeMillis(),
            )
            is SubprocessOutcome.Cancelled -> DiagnosticCheckResult(
                component = DiagnosticComponent.YTDLP_EXECUTION,
                label = "yt-dlp Execution",
                status = ComponentCheckStatus.FAILED,
                summary = "yt-dlp check cancelled (${out.cancellationOrigin})",
                checkedAtMs = System.currentTimeMillis(),
            )
            is SubprocessOutcome.OutputLimitExceeded, is SubprocessOutcome.OutputReadFailed -> DiagnosticCheckResult(
                component = DiagnosticComponent.YTDLP_EXECUTION,
                label = "yt-dlp Execution",
                status = ComponentCheckStatus.FAILED,
                summary = "yt-dlp Execution output was incomplete or exceeded its limit",
                checkedAtMs = System.currentTimeMillis(),
            )
            is SubprocessOutcome.SpawnFailed -> DiagnosticCheckResult(
                component = DiagnosticComponent.YTDLP_EXECUTION,
                label = "yt-dlp Execution",
                status = ComponentCheckStatus.FAILED,
                summary = "Failed to execute yt-dlp: ${out.cause.message}",
                checkedAtMs = System.currentTimeMillis(),
            )
        }
    }

    private fun checkStructuredOutputParser(): DiagnosticCheckResult {
        val t0 = System.nanoTime()
        val fixture = """
            {"_type":"playlist","entries":[null,{"id":"fix1","title":"Diagnostic Fixture","artist":"FSX","duration":180.0,"extractor_key":"Youtube","webpage_url":"https://www.youtube.com/watch?v=fix1","formats":[{"format_id":"140","ext":"m4a","acodec":"mp4a.40.2","vcodec":"none","abr":128.0,"url":"https://cdn.example.com/audio.m4a"}]}]}
        """.trimIndent()
        val outcome = YtDlpOutputParser.parseStructuredOutput(fixture)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        return if (outcome is YtDlpParseOutcome.Parsed && outcome.tracks.size == 1 && outcome.skippedNullEntries == 1) {
            DiagnosticCheckResult(
                component = DiagnosticComponent.STRUCTURED_OUTPUT_PARSING,
                label = "Structured Output Parsing",
                status = ComponentCheckStatus.PASSED,
                summary = "Parsed single/playlist/null-entry fixture cleanly",
                durationMs = elapsedMs,
                checkedAtMs = System.currentTimeMillis(),
            )
        } else {
            DiagnosticCheckResult(
                component = DiagnosticComponent.STRUCTURED_OUTPUT_PARSING,
                label = "Structured Output Parsing",
                status = ComponentCheckStatus.FAILED,
                summary = "Parser fixture self-check failed ($outcome)",
                durationMs = elapsedMs,
                checkedAtMs = System.currentTimeMillis(),
            )
        }
    }

    private suspend fun checkFfmpegProcessing(
        corrId: String,
        paths: VerifiedRuntimePaths,
        runner: SubprocessExecutor,
    ): Pair<DiagnosticCheckResult, String?> {
        val ffmpegBin = paths.ffmpegBin ?: return DiagnosticCheckResult(
            component = DiagnosticComponent.FFMPEG_PROCESSING,
            label = "FFmpeg Processing",
            status = ComponentCheckStatus.DEGRADED,
            summary = "libffmpeg.so unavailable; MediaCodec + Jump3r LAME fallback active",
            checkedAtMs = System.currentTimeMillis(),
        ) to null

        val spec = SubprocessSpec(
            correlationId = corrId,
            operationType = ExtractionOperationType.FFMPEG_PROBE,
            command = listOf(ffmpegBin.absolutePath, "-version"),
            environment = paths.ffmpegEnvironment,
            budget = SubprocessTimeoutBudget(5_000L, 5_000L, 8_000L, 10_000L),
        )
        return when (val out = runner.run(spec)) {
            is SubprocessOutcome.Completed -> {
                val line = out.stdout.lineSequence().firstOrNull()?.trim().orEmpty()
                val ver = line.substringAfter("ffmpeg version ", "").substringBefore(" Copyright").trim().ifBlank { null }
                if (out.exitCode == 0 && ver != null) {
                    val encSpec = SubprocessSpec(
                        correlationId = corrId,
                        operationType = ExtractionOperationType.FFMPEG_PROBE,
                        command = listOf(ffmpegBin.absolutePath, "-encoders"),
                        environment = paths.ffmpegEnvironment,
                        budget = SubprocessTimeoutBudget(5_000L, 5_000L, 8_000L, 10_000L),
                    )
                    val encOut = runner.run(encSpec)
                    val hasMp3 = encOut is SubprocessOutcome.Completed && encOut.stdout.contains("libmp3lame")
                    val hasAac = encOut is SubprocessOutcome.Completed && encOut.stdout.contains("aac")
                    val detail = "v$ver (mp3=$hasMp3, aac=$hasAac, ffprobe=${paths.ffprobeBin != null})"
                    DiagnosticCheckResult(
                        component = DiagnosticComponent.FFMPEG_PROCESSING,
                        label = "FFmpeg Processing",
                        status = if (encOut is SubprocessOutcome.Completed && encOut.exitCode == 0) {
                            ComponentCheckStatus.NOT_CHECKED
                        } else {
                            ComponentCheckStatus.DEGRADED
                        },
                        summary = if (encOut is SubprocessOutcome.Completed && encOut.exitCode == 0) {
                            "FFmpeg $detail; actual conversion and FFprobe verification have not been tested"
                        } else {
                            "FFmpeg binary runs, but encoder capability enumeration failed; audio conversion remains unverified"
                        },
                        durationMs = out.telemetry.executionDurationMs,
                        checkedAtMs = System.currentTimeMillis(),
                        detail = ver,
                    ) to ver
                } else {
                    DiagnosticCheckResult(
                        component = DiagnosticComponent.FFMPEG_PROCESSING,
                        label = "FFmpeg Processing",
                        status = ComponentCheckStatus.DEGRADED,
                        summary = "FFmpeg exited ${out.exitCode}; Jump3r LAME fallback remains usable",
                        durationMs = out.telemetry.executionDurationMs,
                        checkedAtMs = System.currentTimeMillis(),
                    ) to null
                }
            }
            else -> DiagnosticCheckResult(
                component = DiagnosticComponent.FFMPEG_PROCESSING,
                label = "FFmpeg Processing",
                status = ComponentCheckStatus.DEGRADED,
                summary = "FFmpeg probe failed; Jump3r LAME fallback active",
                checkedAtMs = System.currentTimeMillis(),
            ) to null
        }
    }

    private suspend fun checkLiveCandidateDiscovery(
        corrId: String,
        paths: VerifiedRuntimePaths,
        runner: SubprocessExecutor,
    ): DiagnosticCheckResult {
        val cmd = buildList {
            add(paths.pythonBin.absolutePath)
            add(paths.ytdlpBin.absolutePath)
            add("--dump-single-json")
            add("--flat-playlist")
            add("--no-playlist")
            add("--skip-download")
            add("--no-update")
            add("--cache-dir"); add(paths.ytdlpCacheDir.absolutePath)
            paths.quickJsBin?.let { add("--js-runtimes"); add("quickjs:${it.absolutePath}") }
            paths.ffmpegBin?.let { add("--ffmpeg-location"); add(it.absolutePath) }
            add("--socket-timeout"); add("10")
            add("ytsearch1:kevin macleod")
        }
        val spec = SubprocessSpec(
            correlationId = corrId,
            operationType = ExtractionOperationType.HEALTH_CHECK,
            command = cmd,
            environment = paths.ytdlpEnvironment,
            budget = SubprocessTimeoutBudget(
                queueWaitTimeoutMs = 5_000L,
                coldStartupGraceMs = 14_000L,
                inactivityTimeoutMs = 15_000L,
                overallDeadlineMs = 26_000L,
                inactivityPolicy = SubprocessInactivityPolicy.OVERALL_DEADLINE_ONLY,
            ),
        )
        return when (val out = runner.run(spec)) {
            is SubprocessOutcome.Completed -> {
                val parsed = YtDlpOutputParser.parseStructuredOutput(out.stdout, "YouTube")
                if (out.exitCode == 0 && parsed is YtDlpParseOutcome.Parsed && parsed.tracks.isNotEmpty()) {
                    DiagnosticCheckResult(
                        component = DiagnosticComponent.LIVE_CANDIDATE_DISCOVERY,
                        label = "Live Candidate Discovery",
                        status = ComponentCheckStatus.PASSED,
                        summary = "Live search probe retrieved ${parsed.tracks.size} candidate(s) in ${out.telemetry.executionDurationMs}ms",
                        durationMs = out.telemetry.executionDurationMs,
                        checkedAtMs = System.currentTimeMillis(),
                    )
                } else {
                    val (_, msg) = YtDlpOutputParser.classifyYtDlpError(out.stderr, out.exitCode)
                    DiagnosticCheckResult(
                        component = DiagnosticComponent.LIVE_CANDIDATE_DISCOVERY,
                        label = "Live Candidate Discovery",
                        status = ComponentCheckStatus.DEGRADED,
                        summary = "Live search probe returned no verified candidates: $msg",
                        durationMs = out.telemetry.executionDurationMs,
                        checkedAtMs = System.currentTimeMillis(),
                    )
                }
            }
            is SubprocessOutcome.TimedOut -> DiagnosticCheckResult(
                component = DiagnosticComponent.LIVE_CANDIDATE_DISCOVERY,
                label = "Live Candidate Discovery",
                status = ComponentCheckStatus.DEGRADED,
                summary = "Live search probe timed out (${out.timeoutOrigin})",
                durationMs = out.telemetry.executionDurationMs,
                checkedAtMs = System.currentTimeMillis(),
            )
            else -> DiagnosticCheckResult(
                component = DiagnosticComponent.LIVE_CANDIDATE_DISCOVERY,
                label = "Live Candidate Discovery",
                status = ComponentCheckStatus.DEGRADED,
                summary = "Live search probe did not complete cleanly",
                checkedAtMs = System.currentTimeMillis(),
            )
        }
    }

    private fun checkAuthorizedAcquisitionCapability(
        paths: VerifiedRuntimePaths,
        candidateDiscoveryCheck: DiagnosticCheckResult,
    ): DiagnosticCheckResult {
        val stagingProbeDir = File(context.cacheDir, "fsx_download_staging").apply { if (!exists()) mkdirs() }
        val writable = stagingProbeDir.exists() && stagingProbeDir.canWrite()
        val certReady = paths.sslCertFile.exists() && paths.sslCertFile.length() > 1024L
        val status = when {
            !writable || !certReady -> ComponentCheckStatus.FAILED
            candidateDiscoveryCheck.status == ComponentCheckStatus.FAILED ||
                candidateDiscoveryCheck.status == ComponentCheckStatus.DEGRADED -> ComponentCheckStatus.DEGRADED
            else -> ComponentCheckStatus.NOT_CHECKED
        }
        val summary = when {
            !writable -> "Staging directory is not writable"
            !certReady -> "TLS CA bundle missing or corrupted"
            status == ComponentCheckStatus.DEGRADED -> "Network media inspection is degraded; full acquisition was not attempted"
            else -> "Staging and TLS prerequisites ready; a full-length permitted acquisition has not been tested"
        }
        return DiagnosticCheckResult(
            component = DiagnosticComponent.AUTHORIZED_AUDIO_ACQUISITION,
            label = "Authorized Audio Acquisition",
            status = status,
            summary = summary,
            checkedAtMs = System.currentTimeMillis(),
        )
    }

    private fun checkMedia3PlaybackReadiness(): DiagnosticCheckResult {
        val cacheDir = File(context.cacheDir, "fsx_media_cache").apply { if (!exists()) mkdirs() }
        val writable = cacheDir.exists() && cacheDir.canWrite()
        return DiagnosticCheckResult(
            component = DiagnosticComponent.MEDIA3_PLAYBACK,
            label = "Media3 Playback & Cache",
            status = if (writable) ComponentCheckStatus.NOT_CHECKED else ComponentCheckStatus.FAILED,
            summary = if (writable) "Cache writable; audible Media3 decode/playback has not been verified" else "Media3 cache directory unavailable",
            checkedAtMs = System.currentTimeMillis(),
        )
    }

    private fun untestedCapability(
        component: DiagnosticComponent,
        label: String,
        summary: String,
        status: ComponentCheckStatus = ComponentCheckStatus.NOT_CHECKED,
    ) = DiagnosticCheckResult(
        component = component,
        label = label,
        status = status,
        summary = summary,
        checkedAtMs = System.currentTimeMillis(),
    )

    private fun defaultUncheckedComponents(): List<DiagnosticCheckResult> = listOf(
        DiagnosticComponent.PYTHON_EXECUTION to "Python Execution",
        DiagnosticComponent.YTDLP_EXECUTION to "yt-dlp Execution",
        DiagnosticComponent.LIVE_CANDIDATE_DISCOVERY to "Live Candidate Discovery",
        DiagnosticComponent.DETAILED_MEDIA_INSPECTION to "Detailed Media Inspection",
        DiagnosticComponent.STRUCTURED_OUTPUT_PARSING to "Structured Output Parsing",
        DiagnosticComponent.AUTHORIZED_AUDIO_ACQUISITION to "Authorized Audio Acquisition",
        DiagnosticComponent.FFMPEG_PROCESSING to "FFmpeg Processing",
        DiagnosticComponent.FFPROBE_VERIFICATION to "FFprobe Verification",
        DiagnosticComponent.METADATA_INJECTION to "Embedded Metadata & Artwork",
        DiagnosticComponent.MEDIA3_PLAYBACK to "Media3 Playback & Cache",
        DiagnosticComponent.OFFLINE_LIBRARY_PUBLICATION to "Offline Library Publication",
    ).map { (comp, label) ->
        DiagnosticCheckResult(
            component = comp,
            label = label,
            status = ComponentCheckStatus.NOT_CHECKED,
            summary = "Not verified yet",
        )
    }

    private fun buildInitializedComponentChecks(paths: VerifiedRuntimePaths): List<DiagnosticCheckResult> = listOf(
        DiagnosticCheckResult(
            component = DiagnosticComponent.PYTHON_EXECUTION,
            label = "Python Execution",
            status = ComponentCheckStatus.NOT_CHECKED,
            summary = if (paths.pythonBin.exists()) "Binary unpacked; execution not yet verified" else "Missing libpython.so",
        ),
        DiagnosticCheckResult(
            component = DiagnosticComponent.YTDLP_EXECUTION,
            label = "yt-dlp Execution",
            status = ComponentCheckStatus.NOT_CHECKED,
            summary = if (paths.ytdlpBin.exists()) "Zipapp unpacked; execution not yet verified" else "Missing yt-dlp",
        ),
        DiagnosticCheckResult(
            component = DiagnosticComponent.LIVE_CANDIDATE_DISCOVERY,
            label = "Live Candidate Discovery",
            status = ComponentCheckStatus.NOT_CHECKED,
            summary = "Tap Run Diagnostics to probe live retrieval",
        ),
        DiagnosticCheckResult(
            component = DiagnosticComponent.DETAILED_MEDIA_INSPECTION,
            label = "Detailed Media Inspection",
            status = ComponentCheckStatus.NOT_CHECKED,
            summary = "No known-permitted recording inspection fixture has been selected",
        ),
        DiagnosticCheckResult(
            component = DiagnosticComponent.STRUCTURED_OUTPUT_PARSING,
            label = "Structured Output Parsing",
            status = ComponentCheckStatus.NOT_CHECKED,
            summary = "Parser self-check pending",
        ),
        DiagnosticCheckResult(
            component = DiagnosticComponent.AUTHORIZED_AUDIO_ACQUISITION,
            label = "Authorized Audio Acquisition",
            status = ComponentCheckStatus.NOT_CHECKED,
            summary = "Tap Run Diagnostics to verify acquisition readiness",
        ),
        DiagnosticCheckResult(
            component = DiagnosticComponent.FFMPEG_PROCESSING,
            label = "FFmpeg Processing",
            status = if (paths.ffmpegBin != null) ComponentCheckStatus.NOT_CHECKED else ComponentCheckStatus.DEGRADED,
            summary = if (paths.ffmpegBin != null) "FFmpeg unpacked; encoding capability not yet verified" else "FFmpeg missing; Jump3r LAME fallback active",
        ),
        DiagnosticCheckResult(
            component = DiagnosticComponent.FFPROBE_VERIFICATION,
            label = "FFprobe Verification",
            status = ComponentCheckStatus.NOT_CHECKED,
            summary = if (paths.ffprobeBin != null) "Binary unpacked; actual media inspection not run" else "FFprobe unavailable",
        ),
        DiagnosticCheckResult(
            component = DiagnosticComponent.METADATA_INJECTION,
            label = "Embedded Metadata & Artwork",
            status = ComponentCheckStatus.NOT_CHECKED,
            summary = "No media file available for metadata round-trip verification",
        ),
        DiagnosticCheckResult(
            component = DiagnosticComponent.MEDIA3_PLAYBACK,
            label = "Media3 Playback & Cache",
            status = ComponentCheckStatus.NOT_CHECKED,
            summary = "Playback readiness check pending",
        ),
        DiagnosticCheckResult(
            component = DiagnosticComponent.OFFLINE_LIBRARY_PUBLICATION,
            label = "Offline Library Publication",
            status = ComponentCheckStatus.NOT_CHECKED,
            summary = "No output is available for publication verification",
        ),
    )

    companion object {
        private const val MAX_RECENT_METRICS = 30
        private val SUPPORTED_ABIS = setOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
    }
}

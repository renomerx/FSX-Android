/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.extractor

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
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
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.PI
import kotlin.math.sin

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
 * 7-component operational diagnostics for Python, yt-dlp, FFmpeg, FFprobe, and Media3.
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
    private val liveComponentEvidence = ConcurrentHashMap<DiagnosticComponent, DiagnosticCheckResult>()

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
            _state.value = cur.copy(
                recentMetrics = snapshotList,
                lastFailureReason = if (isFailure) "${metric.operationType}: ${metric.summary}" else cur.lastFailureReason,
                lastFailureAtMs = if (isFailure) metric.startedAtMs else cur.lastFailureAtMs,
            )
        }
    }

    fun recentMetricsSnapshot(): List<ExtractionInvocationMetric> = synchronized(metricsLock) {
        recentMetricsBuffer.toList()
    }

    fun recordComponentEvidence(
        component: DiagnosticComponent,
        label: String,
        status: ComponentCheckStatus,
        summary: String,
        detail: String? = null,
    ) {
        val now = System.currentTimeMillis()
        val updatedEntry = DiagnosticCheckResult(
            component = component,
            label = label,
            status = status,
            summary = ManagedSubprocessRunner.sanitizeForLogs(summary),
            checkedAtMs = now,
            detail = detail,
        )
        liveComponentEvidence[component] = updatedEntry
        synchronized(metricsLock) {
            val cur = _state.value
            val currentList = cur.componentChecks.toMutableList()
            val idx = currentList.indexOfFirst { it.component == component }
            if (idx >= 0) currentList[idx] = updatedEntry else currentList += updatedEntry
            val hasOperationalCore = currentList.any { it.component == DiagnosticComponent.PYTHON_EXECUTION && it.status == ComponentCheckStatus.PASSED } &&
                currentList.any { it.component == DiagnosticComponent.YTDLP_EXECUTION && it.status == ComponentCheckStatus.PASSED }
            val nextHealth = when {
                !cur.initState.canAttemptExtraction -> cur.healthState
                currentList.any { it.status == ComponentCheckStatus.FAILED } -> RuntimeHealthState.DEGRADED
                hasOperationalCore && currentList.any {
                    (it.component == DiagnosticComponent.DETAILED_MEDIA_INSPECTION ||
                        it.component == DiagnosticComponent.AUTHORIZED_AUDIO_ACQUISITION) &&
                        it.status == ComponentCheckStatus.PASSED
                } -> RuntimeHealthState.OPERATIONAL
                else -> cur.healthState
            }
            _state.value = cur.copy(
                componentChecks = currentList,
                healthState = nextHealth,
                lastSuccessfulTestAtMs = if (status == ComponentCheckStatus.PASSED) now else cur.lastSuccessfulTestAtMs,
            )
        }
    }

    fun isNetworkValidated(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    suspend fun collectNetworkAndDnsDiagnostics(
        targetHost: String = "www.youtube.com",
        runner: SubprocessExecutor? = subprocessRunner,
    ): String = withContext(Dispatchers.IO) {
        val parts = mutableListOf<String>()
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            parts += "Network: ConnectivityManager unavailable"
        } else {
            val net = cm.activeNetwork
            val caps = net?.let { cm.getNetworkCapabilities(it) }
            val lp = net?.let { cm.getLinkProperties(it) }
            val transports = buildList {
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("WIFI")
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("CELLULAR")
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) add("VPN")
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) add("ETHERNET")
            }.ifEmpty { listOf("NONE") }
            val hasNet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            val privateDns = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && lp != null) {
                if (lp.isPrivateDnsActive) "PrivateDNS=active(${lp.privateDnsServerName ?: "opportunistic"})"
                else "PrivateDNS=off"
            } else "PrivateDNS=n/a"
            val dnsCount = lp?.dnsServers?.size ?: 0
            val proxyNote = lp?.httpProxy?.let { p ->
                if (!p.host.isNullOrBlank()) "Proxy=${p.host}:${p.port}" else null
            } ?: "Proxy=none"
            parts += "Transports=${transports.joinToString("+")} internet=$hasNet validated=$validated dnsCount=$dnsCount $privateDns $proxyNote"
        }

        val javaDnsStart = System.nanoTime()
        val javaDnsResult = runCatching {
            val addrs = InetAddress.getAllByName(targetHost)
            val v4 = addrs.count { it is Inet4Address }
            val v6 = addrs.count { it is Inet6Address }
            "JavaDNS($targetHost)=OK(v4=$v4,v6=$v6,${(System.nanoTime() - javaDnsStart) / 1_000_000L}ms)"
        }.getOrElse { err ->
            "JavaDNS($targetHost)=FAIL(${err.javaClass.simpleName}:${err.message?.take(60)})"
        }
        parts += javaDnsResult

        val paths = lastVerifiedPaths
        if (runner != null && paths != null && paths.pythonBin.exists()) {
            val pyScript = "import socket; " +
                "u=socket.getaddrinfo('$targetHost',443); " +
                "v4=socket.getaddrinfo('$targetHost',443,socket.AF_INET); " +
                "print(f'UNSPEC={len(u)} INET={len(v4)}')"
            val spec = SubprocessSpec(
                correlationId = "dns_${UUID.randomUUID().toString().take(6)}",
                operationType = ExtractionOperationType.HEALTH_CHECK,
                command = listOf(paths.pythonBin.absolutePath, "-c", pyScript),
                environment = paths.ytdlpEnvironment,
                workingDir = paths.ytdlpCacheDir,
                budget = SubprocessTimeoutBudget(4_000L, 12_000L, 0L, 14_000L, SubprocessInactivityPolicy.DISABLED),
            )
            val out = runner.run(spec)
            parts += when (out) {
                is SubprocessOutcome.Completed -> if (out.exitCode == 0) {
                    "PythonDNS=${out.stdout.trim()}"
                } else {
                    "PythonDNS=FAIL(${ManagedSubprocessRunner.sanitizeForLogs(out.stderr.trim().take(120))})"
                }
                is SubprocessOutcome.TimedOut -> "PythonDNS=TIMEOUT(${out.timeoutOrigin})"
                else -> "PythonDNS=ERR"
            }
        }
        parts.joinToString(" | ")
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

    suspend fun runDiagnostics(
        includeNetworkProbe: Boolean = true,
        runner: SubprocessExecutor = subprocessRunner,
    ): ExtractionRuntimeDiagnostics = runDiagnosticsInternal(
        includeNetworkProbe = includeNetworkProbe,
        runAudioFixtureSelfTest = true,
        permittedTestUrl = null,
        runner = runner,
    )

    suspend fun runFullEndToEndDiagnostics(
        permittedTestUrl: String? = null,
        runner: SubprocessExecutor = subprocessRunner,
    ): ExtractionRuntimeDiagnostics = runDiagnosticsInternal(
        includeNetworkProbe = true,
        runAudioFixtureSelfTest = true,
        permittedTestUrl = permittedTestUrl ?: DEFAULT_PERMITTED_PROBE_URL,
        runner = runner,
    )

    private suspend fun runDiagnosticsInternal(
        includeNetworkProbe: Boolean,
        runAudioFixtureSelfTest: Boolean,
        permittedTestUrl: String?,
        runner: SubprocessExecutor,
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
                    statusMessage = if (permittedTestUrl != null) {
                        "Running full end-to-end extraction, FFmpeg, FFprobe & network diagnostics…"
                    } else {
                        "Running component health & audio processing self-checks…"
                    },
                )

                val checks = mutableListOf<DiagnosticCheckResult>()
                val corrId = "diag_${UUID.randomUUID().toString().take(8)}"

                val pyCheck = checkPythonExecution(corrId, paths, runner)
                checks += pyCheck
                val detectedPyVer = pyCheck.detail

                val ytdlpCheck = checkYtDlpExecution(corrId, paths, runner)
                checks += ytdlpCheck
                val detectedYtdlpVer = ytdlpCheck.detail ?: initSnap.ytdlpVersion

                val parserCheck = checkStructuredOutputParser()
                checks += parserCheck

                val (ffmpegCheck, ffprobeCheck, detectedFfmpegVer) = checkFfmpegAndFfprobeSelfTest(
                    corrId = corrId,
                    paths = paths,
                    runner = runner,
                    executeConversionFixture = runAudioFixtureSelfTest,
                )
                checks += ffmpegCheck
                checks += ffprobeCheck

                val netSummary = if (includeNetworkProbe) {
                    collectNetworkAndDnsDiagnostics("www.youtube.com", runner)
                } else {
                    "Offline mode (network & DNS probe skipped)"
                }

                val mediaInfoCheck = if (includeNetworkProbe && ytdlpCheck.status == ComponentCheckStatus.PASSED) {
                    checkMediaInfoRetrieval(corrId, paths, runner)
                } else {
                    DiagnosticCheckResult(
                        component = DiagnosticComponent.MEDIA_INFO_RETRIEVAL,
                        label = "Candidate Search Discovery",
                        status = if (ytdlpCheck.status == ComponentCheckStatus.PASSED) ComponentCheckStatus.NOT_CHECKED else ComponentCheckStatus.FAILED,
                        summary = if (ytdlpCheck.status == ComponentCheckStatus.PASSED) {
                            "Network search probe skipped."
                        } else {
                            "Skipped because yt-dlp execution check failed."
                        },
                        checkedAtMs = System.currentTimeMillis(),
                    )
                }
                checks += mediaInfoCheck

                val inspectCheck = if (permittedTestUrl != null && ytdlpCheck.status == ComponentCheckStatus.PASSED) {
                    checkDetailedMediaInspection(corrId, paths, permittedTestUrl, runner)
                } else {
                    liveComponentEvidence[DiagnosticComponent.DETAILED_MEDIA_INSPECTION] ?: DiagnosticCheckResult(
                        component = DiagnosticComponent.DETAILED_MEDIA_INSPECTION,
                        label = "Detailed Media Inspection",
                        status = ComponentCheckStatus.NOT_CHECKED,
                        summary = "Not tested yet (tap Run Full E2E Test or open a track to verify).",
                    )
                }
                checks += inspectCheck

                val acqCheck = checkAuthorizedAcquisitionCapability(
                    paths = paths,
                    permittedTestUrl = if (permittedTestUrl != null && inspectCheck.status == ComponentCheckStatus.PASSED) permittedTestUrl else null,
                    runner = runner,
                    corrId = corrId,
                )
                checks += acqCheck

                checks += liveComponentEvidence[DiagnosticComponent.METADATA_EMBEDDING] ?: DiagnosticCheckResult(
                    component = DiagnosticComponent.METADATA_EMBEDDING,
                    label = "Metadata & Artwork Embedding",
                    status = ComponentCheckStatus.NOT_CHECKED,
                    summary = "Pending actual track tag write/reopen verification.",
                )

                checks += liveComponentEvidence[DiagnosticComponent.MEDIA3_PLAYBACK] ?: DiagnosticCheckResult(
                    component = DiagnosticComponent.MEDIA3_PLAYBACK,
                    label = "Media3 Audio Playback",
                    status = ComponentCheckStatus.NOT_CHECKED,
                    summary = "Not verified yet; becomes PASSED when audible playback advances.",
                )

                checks += liveComponentEvidence[DiagnosticComponent.OFFLINE_LIBRARY_PUBLICATION] ?: DiagnosticCheckResult(
                    component = DiagnosticComponent.OFFLINE_LIBRARY_PUBLICATION,
                    label = "Music/FSX & Offline Library Sync",
                    status = ComponentCheckStatus.NOT_CHECKED,
                    summary = "Not verified yet; updates after MediaStore publication & Room sync.",
                )

                val (finalInitState, finalHealthState, summaryMsg) = synthesizeHealth(
                    checks = checks,
                    detectedYtdlpVer = detectedYtdlpVer,
                    detectedFfmpegVer = detectedFfmpegVer,
                )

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
                        "Inspect Network/DNS summary or run Full E2E Test in Settings > Extraction Runtime."
                    } else null,
                    componentChecks = checks,
                    lastSuccessfulTestAtMs = if (finalHealthState == RuntimeHealthState.OPERATIONAL) System.currentTimeMillis() else _state.value.lastSuccessfulTestAtMs,
                    lastFailureReason = firstFailure ?: _state.value.lastFailureReason,
                    lastFailureAtMs = if (firstFailure != null) now else _state.value.lastFailureAtMs,
                    networkDiagnosticSummary = netSummary,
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
            st.networkDiagnosticSummary?.let { appendLine("Network & DNS: $it") }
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
                            "code=${m.outcomeCode ?: "OK"} ${m.cancelOrTimeoutSuffix()}"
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
        val writableHome = File(context.filesDir, "ytdlp_home").apply { if (!exists()) mkdirs() }.absolutePath
        val pathEnv = "${System.getenv("PATH").orEmpty()}:${nativeDir.absolutePath}"

        val ytdlpEnv = mapOf(
            "LD_LIBRARY_PATH" to ldLibPath,
            "SSL_CERT_FILE" to sslCertFile.absolutePath,
            "PATH" to pathEnv,
            "PYTHONHOME" to pythonHome,
            "HOME" to writableHome,
            "XDG_CACHE_HOME" to context.cacheDir.absolutePath,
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
            is SubprocessOutcome.SpawnFailed -> DiagnosticCheckResult(
                component = DiagnosticComponent.PYTHON_EXECUTION,
                label = "Python Execution",
                status = ComponentCheckStatus.FAILED,
                summary = "Failed to spawn libpython.so: ${out.cause.message}",
                checkedAtMs = System.currentTimeMillis(),
            )
            is SubprocessOutcome.OutputLimitExceeded -> DiagnosticCheckResult(
                component = DiagnosticComponent.PYTHON_EXECUTION,
                label = "Python Execution",
                status = ComponentCheckStatus.FAILED,
                summary = "Python output exceeded ${out.maxBytes}B (${out.streamName})",
                checkedAtMs = System.currentTimeMillis(),
            )
            is SubprocessOutcome.OutputReadFailed -> DiagnosticCheckResult(
                component = DiagnosticComponent.PYTHON_EXECUTION,
                label = "Python Execution",
                status = ComponentCheckStatus.FAILED,
                summary = "Python output stream failed (${out.streamName}): ${out.reason}",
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
            is SubprocessOutcome.SpawnFailed -> DiagnosticCheckResult(
                component = DiagnosticComponent.YTDLP_EXECUTION,
                label = "yt-dlp Execution",
                status = ComponentCheckStatus.FAILED,
                summary = "Failed to execute yt-dlp: ${out.cause.message}",
                checkedAtMs = System.currentTimeMillis(),
            )
            is SubprocessOutcome.OutputLimitExceeded -> DiagnosticCheckResult(
                component = DiagnosticComponent.YTDLP_EXECUTION,
                label = "yt-dlp Execution",
                status = ComponentCheckStatus.FAILED,
                summary = "yt-dlp output exceeded ${out.maxBytes}B (${out.streamName})",
                checkedAtMs = System.currentTimeMillis(),
            )
            is SubprocessOutcome.OutputReadFailed -> DiagnosticCheckResult(
                component = DiagnosticComponent.YTDLP_EXECUTION,
                label = "yt-dlp Execution",
                status = ComponentCheckStatus.FAILED,
                summary = "yt-dlp output stream failed (${out.streamName}): ${out.reason}",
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

    private suspend fun checkFfmpegAndFfprobeSelfTest(
        corrId: String,
        paths: VerifiedRuntimePaths,
        runner: SubprocessExecutor,
        executeConversionFixture: Boolean,
    ): Triple<DiagnosticCheckResult, DiagnosticCheckResult, String?> {
        val ffmpegBin = paths.ffmpegBin ?: return Triple(
            DiagnosticCheckResult(
                component = DiagnosticComponent.FFMPEG_PROCESSING,
                label = "FFmpeg Processing",
                status = ComponentCheckStatus.DEGRADED,
                summary = "libffmpeg.so unavailable; MediaCodec + Jump3r LAME fallback active",
                checkedAtMs = System.currentTimeMillis(),
            ),
            DiagnosticCheckResult(
                component = DiagnosticComponent.FFPROBE_VERIFICATION,
                label = "FFprobe Inspection",
                status = ComponentCheckStatus.NOT_CHECKED,
                summary = "libffprobe.so unavailable; using Android MediaExtractor.",
            ),
            null,
        )

        val spec = SubprocessSpec(
            correlationId = corrId,
            operationType = ExtractionOperationType.FFMPEG_PROBE,
            command = listOf(ffmpegBin.absolutePath, "-version"),
            environment = paths.ffmpegEnvironment,
            workingDir = paths.ytdlpCacheDir,
            budget = SubprocessTimeoutBudget(5_000L, 6_000L, 0L, 12_000L, SubprocessInactivityPolicy.DISABLED),
        )
        val out = runner.run(spec)
        if (out !is SubprocessOutcome.Completed || out.exitCode != 0) {
            return Triple(
                DiagnosticCheckResult(
                    component = DiagnosticComponent.FFMPEG_PROCESSING,
                    label = "FFmpeg Processing",
                    status = ComponentCheckStatus.DEGRADED,
                    summary = "FFmpeg version check failed; Jump3r LAME fallback remains active",
                    checkedAtMs = System.currentTimeMillis(),
                ),
                DiagnosticCheckResult(
                    component = DiagnosticComponent.FFPROBE_VERIFICATION,
                    label = "FFprobe Inspection",
                    status = ComponentCheckStatus.NOT_CHECKED,
                    summary = "FFprobe not tested.",
                ),
                null,
            )
        }

        val line = out.stdout.lineSequence().firstOrNull()?.trim().orEmpty()
        val ver = line.substringAfter("ffmpeg version ", "").substringBefore(" Copyright").trim().ifBlank { "7.x" }

        if (!executeConversionFixture) {
            return Triple(
                DiagnosticCheckResult(
                    component = DiagnosticComponent.FFMPEG_PROCESSING,
                    label = "FFmpeg Processing",
                    status = ComponentCheckStatus.NOT_CHECKED,
                    summary = "FFmpeg v$ver binary ready; conversion fixture not tested yet",
                    durationMs = out.telemetry.executionDurationMs,
                    checkedAtMs = System.currentTimeMillis(),
                    detail = ver,
                ),
                DiagnosticCheckResult(
                    component = DiagnosticComponent.FFPROBE_VERIFICATION,
                    label = "FFprobe Inspection",
                    status = if (paths.ffprobeBin != null) ComponentCheckStatus.NOT_CHECKED else ComponentCheckStatus.DEGRADED,
                    summary = if (paths.ffprobeBin != null) "FFprobe binary unpacked; not tested yet" else "libffprobe.so missing",
                ),
                ver,
            )
        }

        val selfTestDir = File(context.cacheDir, "fsx_diag_selftest").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }
        try {
            val wavIn = File(selfTestDir, "fixture_tone.wav")
            val mp3Out = File(selfTestDir, "fixture_out.mp3")
            val m4aOut = File(selfTestDir, "fixture_out.m4a")
            writeSineWavFixture(wavIn, durationMs = 500, sampleRate = 44_100, channels = 2)

            val convStart = System.nanoTime()
            val mp3Res = runner.run(
                SubprocessSpec(
                    correlationId = corrId,
                    operationType = ExtractionOperationType.FFMPEG_TRANSCODE,
                    command = listOf(
                        ffmpegBin.absolutePath, "-nostdin", "-y", "-i", wavIn.absolutePath,
                        "-vn", "-c:a", "libmp3lame", "-b:a", "192k", mp3Out.absolutePath,
                    ),
                    environment = paths.ffmpegEnvironment,
                    workingDir = selfTestDir,
                    budget = SubprocessTimeoutBudget(5_000L, 8_000L, 15_000L, 20_000L, SubprocessInactivityPolicy.OUTPUT_FILE_GROWTH),
                    progressFile = mp3Out,
                    redirectErrorStream = true,
                )
            )
            val m4aRes = runner.run(
                SubprocessSpec(
                    correlationId = corrId,
                    operationType = ExtractionOperationType.FFMPEG_TRANSCODE,
                    command = listOf(
                        ffmpegBin.absolutePath, "-nostdin", "-y", "-i", wavIn.absolutePath,
                        "-vn", "-c:a", "aac", "-b:a", "192k", "-movflags", "+faststart", m4aOut.absolutePath,
                    ),
                    environment = paths.ffmpegEnvironment,
                    workingDir = selfTestDir,
                    budget = SubprocessTimeoutBudget(5_000L, 8_000L, 15_000L, 20_000L, SubprocessInactivityPolicy.OUTPUT_FILE_GROWTH),
                    progressFile = m4aOut,
                    redirectErrorStream = true,
                )
            )
            val convMs = (System.nanoTime() - convStart) / 1_000_000L
            val mp3Ok = mp3Res is SubprocessOutcome.Completed && mp3Res.exitCode == 0 && mp3Out.length() > 512L
            val m4aOk = m4aRes is SubprocessOutcome.Completed && m4aRes.exitCode == 0 && m4aOut.length() > 512L

            val ffmpegCheck = if (mp3Ok && m4aOk) {
                DiagnosticCheckResult(
                    component = DiagnosticComponent.FFMPEG_PROCESSING,
                    label = "FFmpeg Processing",
                    status = ComponentCheckStatus.PASSED,
                    summary = "FFmpeg v$ver encoded real MP3 (${mp3Out.length()}B) & M4A (${m4aOut.length()}B) in ${convMs}ms",
                    durationMs = convMs,
                    checkedAtMs = System.currentTimeMillis(),
                    detail = ver,
                )
            } else {
                DiagnosticCheckResult(
                    component = DiagnosticComponent.FFMPEG_PROCESSING,
                    label = "FFmpeg Processing",
                    status = ComponentCheckStatus.FAILED,
                    summary = "FFmpeg fixture conversion failed (mp3=$mp3Ok, m4a=$m4aOk)",
                    durationMs = convMs,
                    checkedAtMs = System.currentTimeMillis(),
                    detail = ver,
                )
            }

            val ffprobeBin = paths.ffprobeBin
            val ffprobeCheck = if (ffprobeBin != null && mp3Ok) {
                val pStart = System.nanoTime()
                val probeOut = runner.run(
                    SubprocessSpec(
                        correlationId = corrId,
                        operationType = ExtractionOperationType.FFMPEG_PROBE,
                        command = listOf(
                            ffprobeBin.absolutePath, "-v", "quiet",
                            "-print_format", "json", "-show_format", "-show_streams", mp3Out.absolutePath,
                        ),
                        environment = paths.ffmpegEnvironment,
                        workingDir = selfTestDir,
                        budget = SubprocessTimeoutBudget(4_000L, 6_000L, 0L, 12_000L, SubprocessInactivityPolicy.DISABLED),
                    )
                )
                val probeMs = (System.nanoTime() - pStart) / 1_000_000L
                val parsed = (probeOut as? SubprocessOutcome.Completed)?.takeIf { it.exitCode == 0 }
                    ?.let { YtDlpOutputParser.parseFfprobeJson(it.stdout, mp3Out.length()) }
                if (parsed != null && !parsed.hasVideoStream && parsed.audioCodec == "mp3") {
                    DiagnosticCheckResult(
                        component = DiagnosticComponent.FFPROBE_VERIFICATION,
                        label = "FFprobe Inspection",
                        status = ComponentCheckStatus.PASSED,
                        summary = "FFprobe verified ${parsed.audioCodec.uppercase()} ${parsed.sampleRateHz}Hz ${parsed.channelCount}ch (${probeMs}ms)",
                        durationMs = probeMs,
                        checkedAtMs = System.currentTimeMillis(),
                    )
                } else {
                    DiagnosticCheckResult(
                        component = DiagnosticComponent.FFPROBE_VERIFICATION,
                        label = "FFprobe Inspection",
                        status = ComponentCheckStatus.FAILED,
                        summary = "FFprobe failed to parse fixture stream metadata",
                        durationMs = probeMs,
                        checkedAtMs = System.currentTimeMillis(),
                    )
                }
            } else {
                DiagnosticCheckResult(
                    component = DiagnosticComponent.FFPROBE_VERIFICATION,
                    label = "FFprobe Inspection",
                    status = ComponentCheckStatus.NOT_CHECKED,
                    summary = if (ffprobeBin == null) "libffprobe.so missing; Android MediaExtractor active" else "Skipped because MP3 fixture failed",
                )
            }

            return Triple(ffmpegCheck, ffprobeCheck, ver)
        } finally {
            runCatching { selfTestDir.deleteRecursively() }
        }
    }

    private fun writeSineWavFixture(target: File, durationMs: Int, sampleRate: Int, channels: Int) {
        val totalSamples = (sampleRate * durationMs) / 1000
        val dataBytes = totalSamples * channels * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataBytes)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(sampleRate * channels * 2)
            putShort((channels * 2).toShort())
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
        }.array()
        val pcmBuf = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until totalSamples) {
            val sample = (sin(2.0 * PI * 440.0 * i / sampleRate) * 10000.0).toInt().toShort()
            repeat(channels) { pcmBuf.putShort(sample) }
        }
        FileOutputStream(target).use { fos ->
            fos.write(header)
            fos.write(pcmBuf.array())
            fos.flush()
        }
    }

    private suspend fun checkMediaInfoRetrieval(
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
            add("--extractor-retries"); add("2")
            add("--cache-dir"); add(paths.ytdlpCacheDir.absolutePath)
            add("--socket-timeout"); add("15")
            add("ytsearch1:kevin macleod")
        }
        val spec = SubprocessSpec(
            correlationId = corrId,
            operationType = ExtractionOperationType.HEALTH_CHECK,
            command = cmd,
            environment = paths.ytdlpEnvironment,
            workingDir = paths.ytdlpCacheDir,
            budget = SubprocessTimeoutBudget(5_000L, 20_000L, 0L, 42_000L, SubprocessInactivityPolicy.DISABLED),
        )
        return when (val out = runner.run(spec)) {
            is SubprocessOutcome.Completed -> {
                val parsed = YtDlpOutputParser.parseStructuredOutput(out.stdout, "YouTube")
                if (out.exitCode == 0 && parsed is YtDlpParseOutcome.Parsed && parsed.tracks.isNotEmpty()) {
                    DiagnosticCheckResult(
                        component = DiagnosticComponent.MEDIA_INFO_RETRIEVAL,
                        label = "Candidate Search Discovery",
                        status = ComponentCheckStatus.PASSED,
                        summary = "Live search probe retrieved ${parsed.tracks.size} candidate(s) in ${out.telemetry.executionDurationMs}ms",
                        durationMs = out.telemetry.executionDurationMs,
                        checkedAtMs = System.currentTimeMillis(),
                    )
                } else {
                    val (_, msg) = YtDlpOutputParser.classifyYtDlpError(out.stderr, out.exitCode)
                    DiagnosticCheckResult(
                        component = DiagnosticComponent.MEDIA_INFO_RETRIEVAL,
                        label = "Candidate Search Discovery",
                        status = ComponentCheckStatus.DEGRADED,
                        summary = "Live search probe failed: $msg",
                        durationMs = out.telemetry.executionDurationMs,
                        checkedAtMs = System.currentTimeMillis(),
                    )
                }
            }
            is SubprocessOutcome.TimedOut -> DiagnosticCheckResult(
                component = DiagnosticComponent.MEDIA_INFO_RETRIEVAL,
                label = "Candidate Search Discovery",
                status = ComponentCheckStatus.DEGRADED,
                summary = "Live search probe timed out (${out.timeoutOrigin})",
                durationMs = out.telemetry.executionDurationMs,
                checkedAtMs = System.currentTimeMillis(),
            )
            else -> DiagnosticCheckResult(
                component = DiagnosticComponent.MEDIA_INFO_RETRIEVAL,
                label = "Candidate Search Discovery",
                status = ComponentCheckStatus.DEGRADED,
                summary = "Live search probe did not complete cleanly",
                checkedAtMs = System.currentTimeMillis(),
            )
        }
    }

    private suspend fun checkDetailedMediaInspection(
        corrId: String,
        paths: VerifiedRuntimePaths,
        targetUrl: String,
        runner: SubprocessExecutor,
    ): DiagnosticCheckResult {
        val validUrl = YtDlpOutputParser.validateSafeHttpsUrl(targetUrl) ?: return DiagnosticCheckResult(
            component = DiagnosticComponent.DETAILED_MEDIA_INSPECTION,
            label = "Detailed Media Inspection",
            status = ComponentCheckStatus.FAILED,
            summary = "Invalid diagnostic probe URL",
            checkedAtMs = System.currentTimeMillis(),
        )
        val cmd = buildList {
            add(paths.pythonBin.absolutePath)
            add(paths.ytdlpBin.absolutePath)
            add("--dump-single-json")
            add("--no-playlist")
            add("--skip-download")
            add("--no-update")
            add("--extractor-retries"); add("2")
            add("--cache-dir"); add(paths.ytdlpCacheDir.absolutePath)
            paths.quickJsBin?.let { qjs -> add("--js-runtimes"); add("quickjs:${qjs.absolutePath}") }
            paths.ffmpegBin?.let { ff -> add("--ffmpeg-location"); add(ff.absolutePath) }
            add("--socket-timeout"); add("15")
            add(validUrl)
        }
        val out = runner.run(
            SubprocessSpec(
                correlationId = corrId,
                operationType = ExtractionOperationType.INSPECT_URL,
                command = cmd,
                environment = paths.ytdlpEnvironment,
                workingDir = paths.ytdlpCacheDir,
                budget = SubprocessTimeoutBudget(8_000L, 25_000L, 0L, 60_000L, SubprocessInactivityPolicy.DISABLED),
            )
        )
        return when (out) {
            is SubprocessOutcome.Completed -> {
                val parsed = YtDlpOutputParser.parseStructuredOutput(out.stdout, null)
                val track = (parsed as? YtDlpParseOutcome.Parsed)?.tracks?.firstOrNull()
                if (out.exitCode == 0 && track != null && track.availableFormats.isNotEmpty()) {
                    val res = DiagnosticCheckResult(
                        component = DiagnosticComponent.DETAILED_MEDIA_INSPECTION,
                        label = "Detailed Media Inspection",
                        status = ComponentCheckStatus.PASSED,
                        summary = "Inspected ${track.availableFormats.size} playable format(s) in ${out.telemetry.executionDurationMs}ms",
                        durationMs = out.telemetry.executionDurationMs,
                        checkedAtMs = System.currentTimeMillis(),
                    )
                    liveComponentEvidence[DiagnosticComponent.DETAILED_MEDIA_INSPECTION] = res
                    res
                } else {
                    val (_, msg) = YtDlpOutputParser.classifyYtDlpError(out.stderr, out.exitCode)
                    DiagnosticCheckResult(
                        component = DiagnosticComponent.DETAILED_MEDIA_INSPECTION,
                        label = "Detailed Media Inspection",
                        status = ComponentCheckStatus.FAILED,
                        summary = "Detailed URL inspection failed: $msg",
                        durationMs = out.telemetry.executionDurationMs,
                        checkedAtMs = System.currentTimeMillis(),
                    )
                }
            }
            is SubprocessOutcome.TimedOut -> DiagnosticCheckResult(
                component = DiagnosticComponent.DETAILED_MEDIA_INSPECTION,
                label = "Detailed Media Inspection",
                status = ComponentCheckStatus.FAILED,
                summary = "Detailed inspection timed out (${out.timeoutOrigin})",
                durationMs = out.telemetry.executionDurationMs,
                checkedAtMs = System.currentTimeMillis(),
            )
            else -> DiagnosticCheckResult(
                component = DiagnosticComponent.DETAILED_MEDIA_INSPECTION,
                label = "Detailed Media Inspection",
                status = ComponentCheckStatus.FAILED,
                summary = "Detailed inspection interrupted",
                checkedAtMs = System.currentTimeMillis(),
            )
        }
    }

    private suspend fun checkAuthorizedAcquisitionCapability(
        paths: VerifiedRuntimePaths,
        permittedTestUrl: String?,
        runner: SubprocessExecutor,
        corrId: String,
    ): DiagnosticCheckResult {
        val stagingProbeDir = File(context.cacheDir, "fsx_download_staging").apply { if (!exists()) mkdirs() }
        val writable = stagingProbeDir.exists() && stagingProbeDir.canWrite()
        val certReady = paths.sslCertFile.exists() && paths.sslCertFile.length() > 1024L
        if (!writable) {
            return DiagnosticCheckResult(
                component = DiagnosticComponent.AUTHORIZED_AUDIO_ACQUISITION,
                label = "Authorized Audio Acquisition",
                status = ComponentCheckStatus.FAILED,
                summary = "Staging directory is not writable",
                checkedAtMs = System.currentTimeMillis(),
            )
        }
        if (!certReady) {
            return DiagnosticCheckResult(
                component = DiagnosticComponent.AUTHORIZED_AUDIO_ACQUISITION,
                label = "Authorized Audio Acquisition",
                status = ComponentCheckStatus.FAILED,
                summary = "TLS CA bundle missing or corrupted",
                checkedAtMs = System.currentTimeMillis(),
            )
        }
        if (permittedTestUrl == null) {
            return liveComponentEvidence[DiagnosticComponent.AUTHORIZED_AUDIO_ACQUISITION] ?: DiagnosticCheckResult(
                component = DiagnosticComponent.AUTHORIZED_AUDIO_ACQUISITION,
                label = "Authorized Audio Acquisition",
                status = ComponentCheckStatus.NOT_CHECKED,
                summary = "Staging & TLS ready; run Full E2E Test or download a permitted track to verify.",
            )
        }
        val diagDlDir = File(context.cacheDir, "fsx_diag_dl_probe").apply {
            if (exists()) deleteRecursively()
            mkdirs()
        }
        return try {
            val cmd = buildList {
                add(paths.pythonBin.absolutePath)
                add(paths.ytdlpBin.absolutePath)
                add("--no-playlist")
                add("--no-update")
                add("--cache-dir"); add(paths.ytdlpCacheDir.absolutePath)
                paths.quickJsBin?.let { qjs -> add("--js-runtimes"); add("quickjs:${qjs.absolutePath}") }
                paths.ffmpegBin?.let { ff -> add("--ffmpeg-location"); add(ff.absolutePath) }
                add("--socket-timeout"); add("20")
                add("-P"); add(diagDlDir.absolutePath)
                add("-o"); add("e2e_probe.%(ext)s")
                add("-f"); add("bestaudio[ext=m4a]/bestaudio/best")
                add(permittedTestUrl)
            }
            val out = runner.run(
                SubprocessSpec(
                    correlationId = corrId,
                    operationType = ExtractionOperationType.DOWNLOAD,
                    command = cmd,
                    environment = paths.ytdlpEnvironment,
                    workingDir = diagDlDir,
                    budget = SubprocessTimeoutBudget(10_000L, 25_000L, 45_000L, 120_000L, SubprocessInactivityPolicy.PROGRESS_LINES),
                    progressPredicate = { line -> YtDlpOutputParser.parseProgressLine(line, -1f, -1L) != null },
                )
            )
            val downloaded = diagDlDir.listFiles()?.firstOrNull { it.isFile && it.length() > 1024L }
            if (out is SubprocessOutcome.Completed && out.exitCode == 0 && downloaded != null) {
                val res = DiagnosticCheckResult(
                    component = DiagnosticComponent.AUTHORIZED_AUDIO_ACQUISITION,
                    label = "Authorized Audio Acquisition",
                    status = ComponentCheckStatus.PASSED,
                    summary = "Acquired permitted audio (${downloaded.extension.uppercase()}, ${downloaded.length()}B) in ${out.telemetry.executionDurationMs}ms",
                    durationMs = out.telemetry.executionDurationMs,
                    checkedAtMs = System.currentTimeMillis(),
                )
                liveComponentEvidence[DiagnosticComponent.AUTHORIZED_AUDIO_ACQUISITION] = res
                res
            } else {
                val (_, msg) = YtDlpOutputParser.classifyYtDlpError((out as? SubprocessOutcome.Completed)?.stderr, (out as? SubprocessOutcome.Completed)?.exitCode)
                DiagnosticCheckResult(
                    component = DiagnosticComponent.AUTHORIZED_AUDIO_ACQUISITION,
                    label = "Authorized Audio Acquisition",
                    status = ComponentCheckStatus.FAILED,
                    summary = "E2E acquisition failed: $msg",
                    checkedAtMs = System.currentTimeMillis(),
                )
            }
        } finally {
            runCatching { diagDlDir.deleteRecursively() }
        }
    }

    private fun defaultUncheckedComponents(): List<DiagnosticCheckResult> = listOf(
        DiagnosticComponent.PYTHON_EXECUTION to "Python Execution",
        DiagnosticComponent.YTDLP_EXECUTION to "yt-dlp Execution",
        DiagnosticComponent.MEDIA_INFO_RETRIEVAL to "Candidate Search Discovery",
        DiagnosticComponent.DETAILED_MEDIA_INSPECTION to "Detailed Media Inspection",
        DiagnosticComponent.STRUCTURED_OUTPUT_PARSING to "Structured Output Parsing",
        DiagnosticComponent.AUTHORIZED_AUDIO_ACQUISITION to "Authorized Audio Acquisition",
        DiagnosticComponent.FFMPEG_PROCESSING to "FFmpeg Processing",
        DiagnosticComponent.FFPROBE_VERIFICATION to "FFprobe Inspection",
        DiagnosticComponent.METADATA_EMBEDDING to "Metadata & Artwork Embedding",
        DiagnosticComponent.MEDIA3_PLAYBACK to "Media3 Audio Playback",
        DiagnosticComponent.OFFLINE_LIBRARY_PUBLICATION to "Music/FSX & Offline Library Sync",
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
            component = DiagnosticComponent.MEDIA_INFO_RETRIEVAL,
            label = "Candidate Search Discovery",
            status = ComponentCheckStatus.NOT_CHECKED,
            summary = "Tap Run Diagnostics to probe live discovery",
        ),
        DiagnosticCheckResult(
            component = DiagnosticComponent.DETAILED_MEDIA_INSPECTION,
            label = "Detailed Media Inspection",
            status = ComponentCheckStatus.NOT_CHECKED,
            summary = "Tap Run Full E2E Test or open a candidate track",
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
            summary = "Not tested yet (staging & TLS ready)",
        ),
        DiagnosticCheckResult(
            component = DiagnosticComponent.FFMPEG_PROCESSING,
            label = "FFmpeg Processing",
            status = if (paths.ffmpegBin != null) ComponentCheckStatus.NOT_CHECKED else ComponentCheckStatus.DEGRADED,
            summary = if (paths.ffmpegBin != null) "FFmpeg unpacked; conversion fixture not yet tested" else "FFmpeg missing; Jump3r LAME fallback active",
        ),
        DiagnosticCheckResult(
            component = DiagnosticComponent.FFPROBE_VERIFICATION,
            label = "FFprobe Inspection",
            status = if (paths.ffprobeBin != null) ComponentCheckStatus.NOT_CHECKED else ComponentCheckStatus.DEGRADED,
            summary = if (paths.ffprobeBin != null) "FFprobe unpacked; stream verification not yet tested" else "libffprobe.so missing",
        ),
        DiagnosticCheckResult(
            component = DiagnosticComponent.METADATA_EMBEDDING,
            label = "Metadata & Artwork Embedding",
            status = ComponentCheckStatus.NOT_CHECKED,
            summary = "Pending track tag write/reopen verification",
        ),
        DiagnosticCheckResult(
            component = DiagnosticComponent.MEDIA3_PLAYBACK,
            label = "Media3 Audio Playback",
            status = ComponentCheckStatus.NOT_CHECKED,
            summary = "Not tested yet; verified when audio playback advances",
        ),
        DiagnosticCheckResult(
            component = DiagnosticComponent.OFFLINE_LIBRARY_PUBLICATION,
            label = "Music/FSX & Offline Library Sync",
            status = ComponentCheckStatus.NOT_CHECKED,
            summary = "Not tested yet; verified after MediaStore publication",
        ),
    )

    companion object {
        private const val MAX_RECENT_METRICS = 30
        private const val DEFAULT_PERMITTED_PROBE_URL = "https://archive.org/download/testmp3testfile/mpthreetest.mp3"
        private val SUPPORTED_ABIS = setOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")

        internal fun synthesizeHealth(
            checks: List<DiagnosticCheckResult>,
            detectedYtdlpVer: String?,
            detectedFfmpegVer: String?,
        ): Triple<RuntimeInitState, RuntimeHealthState, String> {
            val byComp = checks.associateBy { it.component }
            val coreFailed = byComp[DiagnosticComponent.PYTHON_EXECUTION]?.status == ComponentCheckStatus.FAILED ||
                byComp[DiagnosticComponent.YTDLP_EXECUTION]?.status == ComponentCheckStatus.FAILED ||
                byComp[DiagnosticComponent.STRUCTURED_OUTPUT_PARSING]?.status == ComponentCheckStatus.FAILED
            val anyFailedOrDegraded = checks.any {
                it.status == ComponentCheckStatus.FAILED || it.status == ComponentCheckStatus.DEGRADED
            }
            val liveInspectPassed = byComp[DiagnosticComponent.DETAILED_MEDIA_INSPECTION]?.status == ComponentCheckStatus.PASSED
            return when {
                coreFailed -> Triple(
                    RuntimeInitState.FAILED,
                    RuntimeHealthState.FAILED,
                    checks.firstOrNull { it.status == ComponentCheckStatus.FAILED }?.summary
                        ?: "Core runtime checks failed.",
                )
                anyFailedOrDegraded -> Triple(
                    RuntimeInitState.DEGRADED,
                    RuntimeHealthState.DEGRADED,
                    checks.firstOrNull { it.status == ComponentCheckStatus.FAILED || it.status == ComponentCheckStatus.DEGRADED }?.summary
                        ?: "Runtime operational with degraded component(s).",
                )
                liveInspectPassed -> Triple(
                    RuntimeInitState.READY,
                    RuntimeHealthState.OPERATIONAL,
                    "Verified yt-dlp ${detectedYtdlpVer ?: ""}, FFmpeg ${detectedFfmpegVer ?: ""}, & live media inspection.",
                )
                else -> Triple(
                    RuntimeInitState.INITIALIZED,
                    RuntimeHealthState.INITIALIZED,
                    "Core Python/yt-dlp/FFmpeg self-checks passed; run Full E2E Test to verify live media acquisition.",
                )
            }
        }
    }
}

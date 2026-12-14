/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.extractor

import android.content.Context
import android.os.Build
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.datastore.FsxPreferences
import dev.renomerx.fsx.core.provider.ExtractionRuntimeDiagnostics
import dev.renomerx.fsx.core.provider.RuntimeInitState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Application-scoped manager owning asynchronous initialization, native binary checks,
 * version inspection, FFmpeg verification, and controlled OTA updates of yt-dlp.
 */
@Singleton
class ExtractionRuntimeManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferences: FsxPreferences,
) {
    private val initMutex = Mutex()
    private val _state = MutableStateFlow(initialSnapshot())
    val state: StateFlow<ExtractionRuntimeDiagnostics> = _state.asStateFlow()

    private fun initialSnapshot(): ExtractionRuntimeDiagnostics {
        val abis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        return ExtractionRuntimeDiagnostics(
            initState = RuntimeInitState.UNINITIALIZED,
            ytdlpVersion = runCatching { YoutubeDL.getInstance().version(context) }.getOrNull(),
            ffmpegAvailable = false,
            supportedAbis = abis,
            statusMessage = "Initializing media extractor runtime…",
        )
    }

    suspend fun ensureInitialized(forceRetry: Boolean = false): ExtractionRuntimeDiagnostics =
        initMutex.withLock {
            val current = _state.value
            if (current.initState == RuntimeInitState.READY && !forceRetry) {
                return current
            }
            if (current.initState == RuntimeInitState.UNAVAILABLE && !forceRetry) {
                return current
            }

            return withContext(Dispatchers.IO) {
                val abis = Build.SUPPORTED_ABIS?.toList().orEmpty()
                val supportedSet = setOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")
                if (abis.none { it in supportedSet }) {
                    val unavail = ExtractionRuntimeDiagnostics(
                        initState = RuntimeInitState.UNAVAILABLE,
                        supportedAbis = abis,
                        statusMessage = "Unsupported device CPU architecture: ${abis.joinToString()}",
                        recoveryHint = "Bundled binaries require arm64-v8a, armeabi-v7a, x86_64, or x86.",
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
                        supportedAbis = abis,
                        statusMessage = "Missing bundled native extractor libraries in nativeLibraryDir.",
                        recoveryHint = "Ensure extractNativeLibs=true is intact and reinstall the APK.",
                    )
                    _state.value = missing
                    return@withContext missing
                }

                _state.value = _state.value.copy(
                    initState = RuntimeInitState.INITIALIZING,
                    statusMessage = "Unpacking Python, yt-dlp, and FFmpeg runtimes…",
                    recoveryHint = null,
                )

                try {
                    YoutubeDL.getInstance().init(context)
                    var ffmpegReady = false
                    var ffmpegVer: String? = null
                    runCatching {
                        FFmpeg.getInstance().init(context)
                        val ffmpegBin = File(nativeDir, "libffmpeg.so")
                        ffmpegReady = ffmpegBin.exists()
                        if (ffmpegReady) {
                            ffmpegVer = queryFfmpegVersion(ffmpegBin, nativeDir)
                        }
                    }.onFailure { err ->
                        Timber.w(err, "FFmpeg initialization failed; continuing with core yt-dlp runtime")
                    }

                    val ver = resolveInstalledYtDlpVersion()
                    val lastUpdMs = runCatching { preferences.lastRuntimeUpdateAtMs.first() }.getOrNull()?.takeIf { it > 0L }
                    val ready = ExtractionRuntimeDiagnostics(
                        initState = RuntimeInitState.READY,
                        ytdlpVersion = ver,
                        ffmpegAvailable = ffmpegReady,
                        ffmpegVersion = ffmpegVer,
                        supportedAbis = abis,
                        lastUpdatedAtMs = lastUpdMs,
                        statusMessage = "yt-dlp ${ver ?: "bundled"} & FFmpeg ${if (ffmpegReady) "ready" else "unavailable"}",
                        recoveryHint = null,
                    )
                    _state.value = ready
                    Timber.i("FSX Extractor READY: yt-dlp=${ready.ytdlpVersion}, ffmpeg=${ready.ffmpegVersion}, abis=$abis")
                    ready
                } catch (e: Exception) {
                    Timber.e(e, "Failed to initialize youtubedl-android")
                    val failed = ExtractionRuntimeDiagnostics(
                        initState = RuntimeInitState.FAILED,
                        supportedAbis = abis,
                        statusMessage = "Runtime initialization failed: ${e.message ?: "unknown error"}",
                        recoveryHint = "Check available internal storage (>=100 MB free) and tap Retry Initialization.",
                    )
                    _state.value = failed
                    failed
                }
            }
        }

    suspend fun updateRuntime(): FsxResult<String> = initMutex.withLock {
        val prev = _state.value
        if (prev.initState != RuntimeInitState.READY) {
            // Try initialization first before updating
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

        return withContext(Dispatchers.IO) {
            _state.value = prev.copy(
                initState = RuntimeInitState.UPDATING,
                statusMessage = "Checking official yt-dlp stable release…",
                recoveryHint = null,
            )
            try {
                val status = YoutubeDL.getInstance().updateYoutubeDL(
                    context,
                    YoutubeDL.UpdateChannel.STABLE,
                )
                val ver = resolveInstalledYtDlpVersion() ?: "updated"
                val now = System.currentTimeMillis()
                runCatching { preferences.setLastRuntimeUpdate(ver, now) }

                val summary = when (status) {
                    YoutubeDL.UpdateStatus.DONE -> "Updated yt-dlp to $ver"
                    YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "yt-dlp is already up to date ($ver)"
                    null -> "Runtime verified ($ver)"
                }

                val nativeDir = File(context.applicationInfo.nativeLibraryDir)
                val ffmpegBin = File(nativeDir, "libffmpeg.so")
                _state.value = _state.value.copy(
                    initState = RuntimeInitState.READY,
                    ytdlpVersion = ver,
                    ffmpegAvailable = ffmpegBin.exists(),
                    lastUpdatedAtMs = now,
                    statusMessage = summary,
                    recoveryHint = null,
                )
                FsxResult.Success(summary)
            } catch (e: Exception) {
                Timber.e(e, "yt-dlp runtime update failed")
                // Keep known-working runtime intact
                _state.value = prev.copy(
                    initState = RuntimeInitState.READY,
                    statusMessage = "Update check failed (${e.message?.take(80) ?: "network"}); previous runtime retained.",
                    recoveryHint = "Check network connectivity and retry update.",
                )
                FsxResult.Error(
                    message = "Runtime update failed: ${e.message ?: "Unable to download update"}",
                    cause = e,
                    code = ErrorCode.RUNTIME_UPDATE_FAILED,
                )
            }
        }
    }

    fun ffmpegBinary(): File? {
        val f = File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")
        return f.takeIf { it.exists() }
    }

    fun ffmpegLdLibraryPath(): String {
        val baseDir = File(context.noBackupFilesDir, YoutubeDL.baseName)
        val packagesDir = File(baseDir, "packages")
        return File(packagesDir, "ffmpeg/usr/lib").absolutePath + ":" +
            File(packagesDir, "python/usr/lib").absolutePath + ":" +
            context.applicationInfo.nativeLibraryDir
    }

    private fun resolveInstalledYtDlpVersion(): String? {
        YoutubeDL.getInstance().version(context)?.takeIf { it.isNotBlank() }?.let { return it }
        return runCatching {
            val req = YoutubeDLRequest(emptyList()).addOption("--version")
            YoutubeDL.getInstance().execute(req, null, null).out.trim().lineSequence().firstOrNull()?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun queryFfmpegVersion(ffmpegBin: File, nativeDir: File): String? = runCatching {
        val pb = ProcessBuilder(ffmpegBin.absolutePath, "-version")
        pb.environment()["LD_LIBRARY_PATH"] = ffmpegLdLibraryPath()
        pb.environment()["PATH"] = "${System.getenv("PATH")}:${nativeDir.absolutePath}"
        val proc = pb.start()
        val line = proc.inputStream.bufferedReader().readLine()
        proc.waitFor()
        line?.substringAfter("ffmpeg version ", "")?.substringBefore(" Copyright")?.trim()?.takeIf { it.isNotBlank() }
    }.getOrNull()
}

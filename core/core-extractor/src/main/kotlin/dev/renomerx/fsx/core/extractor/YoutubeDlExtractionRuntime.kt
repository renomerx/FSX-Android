/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.extractor

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.provider.CanonicalRecording
import dev.renomerx.fsx.core.provider.ExtractedDownloadResult
import dev.renomerx.fsx.core.provider.ExtractedStreamResult
import dev.renomerx.fsx.core.provider.ExtractionCapabilityStatus
import dev.renomerx.fsx.core.provider.ExtractionRuntimeDiagnostics
import dev.renomerx.fsx.core.provider.PermittedExtractionAdapter
import dev.renomerx.fsx.core.provider.RemoteTrack
import dev.renomerx.fsx.core.provider.RuntimeInitState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Production Android extraction adapter powered by `youtubedl-android` (`yt-dlp` + `FFmpeg`).
 *
 * - Runs off the Android main thread with bounded process concurrency.
 * - Constructs typed [YoutubeDLRequest] options rather than shell interpolation.
 * - Isolates downloads to job-specific staging directories and terminates cancelled processes.
 */
@Singleton
class YoutubeDlExtractionRuntime @Inject constructor(
    @ApplicationContext private val context: Context,
    private val runtimeManager: ExtractionRuntimeManager,
) : PermittedExtractionAdapter {

    private val searchSemaphore = Semaphore(permits = 2)
    private val downloadSemaphore = Semaphore(permits = 2)
    private val activeProcesses = ConcurrentHashMap<String, String>()
    private val activeNativeProcs = ConcurrentHashMap<String, Process>()

    override fun capabilityStatus(): ExtractionCapabilityStatus {
        val st = runtimeManager.state.value
        return when (st.initState) {
            RuntimeInitState.READY,
            RuntimeInitState.UPDATING -> ExtractionCapabilityStatus.Available(
                engineName = "yt-dlp Android Runtime",
                version = st.ytdlpVersion ?: "bundled",
            )
            RuntimeInitState.INITIALIZING,
            RuntimeInitState.UNINITIALIZED -> ExtractionCapabilityStatus.Available(
                engineName = "yt-dlp Android Runtime",
                version = st.ytdlpVersion ?: "initializing",
            )
            RuntimeInitState.UNAVAILABLE,
            RuntimeInitState.FAILED -> ExtractionCapabilityStatus.Unavailable(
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

    override suspend fun updateRuntime(): FsxResult<String> =
        runtimeManager.updateRuntime()

    override suspend fun searchPermittedMedia(query: String, limit: Int): FsxResult<List<RemoteTrack>> {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return FsxResult.Success(emptyList())
        val boundedLimit = limit.coerceIn(1, 10)

        val diag = ensureInitialized()
        if (diag.initState != RuntimeInitState.READY) {
            return FsxResult.Error(
                message = diag.statusMessage,
                code = if (diag.initState == RuntimeInitState.UNAVAILABLE) ErrorCode.UNSUPPORTED_ABI else ErrorCode.RUNTIME_NOT_READY,
            )
        }

        val procId = "search_${UUID.randomUUID().toString().take(8)}"
        return withContext(Dispatchers.IO) {
            searchSemaphore.withPermit {
                try {
                    val req = YoutubeDLRequest("ytsearch$boundedLimit:$cleanQuery")
                        .addOption("--dump-single-json")
                        .addOption("--flat-playlist")
                        .addOption("--no-playlist")
                        .addOption("--skip-download")
                        .addOption("--no-warnings")
                        .addOption("--ignore-errors")
                        .addOption("--socket-timeout", 15)

                    val resp = executeCancellable(procId, req, timeoutMs = 28_000L)
                        ?: return@withPermit FsxResult.Error(
                            message = "Search timed out while querying media runtime.",
                            code = ErrorCode.TIMEOUT,
                        )
                    val parsed = YtDlpOutputParser.parseSingleOrPlaylistJson(resp.out, "YouTube")
                    FsxResult.Success(parsed)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: YoutubeDL.CanceledException) {
                    FsxResult.Error("Search cancelled.", code = ErrorCode.CANCELLED)
                } catch (e: Exception) {
                    val (code, msg) = YtDlpOutputParser.classifyYtDlpError(e.message)
                    Timber.w(e, "yt-dlp search failed for query=$cleanQuery")
                    FsxResult.Error(msg, cause = e, code = code)
                }
            }
        }
    }

    override suspend fun resolveMediaUrl(url: String): FsxResult<RemoteTrack> {
        val validUrl = YtDlpOutputParser.validateSafeHttpsUrl(url)
            ?: return FsxResult.Error("Only valid HTTPS media URLs are allowed.", code = ErrorCode.INVALID_URL)

        val diag = ensureInitialized()
        if (diag.initState != RuntimeInitState.READY) {
            return FsxResult.Error(
                message = diag.statusMessage,
                code = ErrorCode.RUNTIME_NOT_READY,
            )
        }

        val procId = "resolve_${UUID.randomUUID().toString().take(8)}"
        return withContext(Dispatchers.IO) {
            searchSemaphore.withPermit {
                try {
                    val req = YoutubeDLRequest(validUrl)
                        .addOption("--dump-single-json")
                        .addOption("--no-playlist")
                        .addOption("--skip-download")
                        .addOption("--no-warnings")
                        .addOption("--socket-timeout", 15)

                    val resp = executeCancellable(procId, req, timeoutMs = 30_000L)
                        ?: return@withPermit FsxResult.Error(
                            message = "Timed out while inspecting media URL.",
                            code = ErrorCode.TIMEOUT,
                        )
                    val tracks = YtDlpOutputParser.parseSingleOrPlaylistJson(resp.out)
                    val first = tracks.firstOrNull()
                        ?: return@withPermit FsxResult.Error(
                            message = "Could not extract playable audio formats from this link.",
                            code = ErrorCode.NO_AUDIO_AVAILABLE,
                        )
                    FsxResult.Success(first)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: YoutubeDL.CanceledException) {
                    FsxResult.Error("Cancelled.", code = ErrorCode.CANCELLED)
                } catch (e: Exception) {
                    val (code, msg) = YtDlpOutputParser.classifyYtDlpError(e.message)
                    FsxResult.Error(msg, cause = e, code = code)
                }
            }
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

        val diag = ensureInitialized()
        if (diag.initState != RuntimeInitState.READY) {
            return FsxResult.Error(diag.statusMessage, code = ErrorCode.RUNTIME_NOT_READY)
        }

        val procId = "stream_${UUID.randomUUID().toString().take(8)}"
        return withContext(Dispatchers.IO) {
            searchSemaphore.withPermit {
                try {
                    val req = YoutubeDLRequest(validUrl)
                        .addOption("--dump-single-json")
                        .addOption("--no-playlist")
                        .addOption("--skip-download")
                        .addOption("--no-warnings")
                        .addOption("--socket-timeout", 15)

                    val resp = executeCancellable(procId, req, timeoutMs = 25_000L)
                        ?: return@withPermit FsxResult.Error(
                            message = "Stream resolution timed out.",
                            code = ErrorCode.TIMEOUT,
                        )
                    val stream = YtDlpOutputParser.selectBestStreamFromJson(
                        rawJson = resp.out,
                        canonicalId = canonicalId,
                        preferredFormatId = preferredFormatId,
                        preferLowBitrate = preferLowBitrate,
                    ) ?: return@withPermit FsxResult.Error(
                        message = "No playable audio stream was offered for this recording.",
                        code = ErrorCode.NO_AUDIO_AVAILABLE,
                    )
                    FsxResult.Success(stream)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: YoutubeDL.CanceledException) {
                    FsxResult.Error("Playback resolution cancelled.", code = ErrorCode.CANCELLED)
                } catch (e: Exception) {
                    val (code, msg) = YtDlpOutputParser.classifyYtDlpError(e.message)
                    FsxResult.Error(msg, cause = e, code = code)
                }
            }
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

        val diag = ensureInitialized()
        if (diag.initState != RuntimeInitState.READY) {
            return FsxResult.Error(diag.statusMessage, code = ErrorCode.RUNTIME_NOT_READY)
        }

        val stagingDir = File(stagingDirPath)
        if (!stagingDir.exists()) stagingDir.mkdirs()

        val procId = "dl_${jobId.take(12)}_${UUID.randomUUID().toString().take(6)}"
        activeProcesses[jobId] = procId

        return withContext(Dispatchers.IO) {
            downloadSemaphore.withPermit {
                try {
                    currentCoroutineContext().ensureActive()

                    val req = YoutubeDLRequest(validUrl)
                        .addOption("--no-playlist")
                        .addOption("--no-overwrites")
                        .addOption("--continue")
                        .addOption("--newline")
                        .addOption("--no-warnings")
                        .addOption("--socket-timeout", 20)
                        .addOption("--retries", 2)
                        .addOption("--write-info-json")
                        .addOption("-P", stagingDir.absolutePath)
                        .addOption("-o", "%(id)s.%(ext)s")

                    val formatSelector = when {
                        !preferredFormatId.isNullOrBlank() -> "$preferredFormatId/bestaudio/best"
                        preferredContainer == "M4A_AAC" -> "bestaudio[ext=m4a]/bestaudio/best"
                        preferredContainer == "OPUS" -> "bestaudio[acodec*=opus]/bestaudio/best"
                        else -> "bestaudio[ext=m4a]/bestaudio[ext=mp3]/bestaudio/best"
                    }
                    req.addOption("-f", formatSelector)

                    if (convertToMp3 && diag.ffmpegAvailable) {
                        val validBr = when (targetMp3BitrateKbps) {
                            128, 192, 256, 320 -> targetMp3BitrateKbps
                            else -> 192
                        }
                        req.addOption("--extract-audio")
                            .addOption("--audio-format", "mp3")
                            .addOption("--audio-quality", "${validBr}K")
                    } else if (preferredContainer == "M4A_AAC" && diag.ffmpegAvailable) {
                        req.addOption("--extract-audio")
                            .addOption("--audio-format", "m4a")
                    }

                    executeBlockingWithCancellation(procId, req) { pct, eta, line ->
                        val parsed = YtDlpOutputParser.parseProgressLine(line, pct, eta)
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

                    currentCoroutineContext().ensureActive()

                    val infoFile = stagingDir.listFiles()?.firstOrNull { it.extension == "json" && it.name.endsWith(".info.json") }
                    val parsedMeta = infoFile?.takeIf { it.exists() }?.readText()?.let { json ->
                        YtDlpOutputParser.parseSingleOrPlaylistJson(json).firstOrNull()
                    }
                    infoFile?.delete()

                    val outputAudio = findExtractedAudioFile(stagingDir)
                        ?: return@withPermit FsxResult.Error(
                            message = "Extractor completed without producing a playable audio file.",
                            code = ErrorCode.CORRUPT_MEDIA,
                        )

                    val ext = outputAudio.extension.lowercase().ifBlank { "m4a" }
                    val result = ExtractedDownloadResult(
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
                    FsxResult.Success(result)
                } catch (ce: CancellationException) {
                    YoutubeDL.getInstance().destroyProcessById(procId)
                    throw ce
                } catch (e: YoutubeDL.CanceledException) {
                    FsxResult.Error("Download cancelled.", code = ErrorCode.CANCELLED)
                } catch (e: Exception) {
                    val (code, msg) = YtDlpOutputParser.classifyYtDlpError(e.message)
                    Timber.w(e, "yt-dlp audio download failed for job=$jobId")
                    FsxResult.Error(msg, cause = e, code = code)
                } finally {
                    activeProcesses.remove(jobId)
                    runCatching { YoutubeDL.getInstance().destroyProcessById(procId) }
                }
            }
        }
    }

    override fun cancelExtraction(jobId: String): Boolean {
        var stopped = false
        activeProcesses.remove(jobId)?.let { procId ->
            stopped = runCatching { YoutubeDL.getInstance().destroyProcessById(procId) }.getOrDefault(false)
        }
        activeNativeProcs.remove(jobId)?.let { proc ->
            runCatching { proc.destroy() }
            stopped = true
        }
        return stopped
    }

    override suspend fun transcodeAudioWithFfmpeg(
        jobId: String,
        inputPath: String,
        outputPath: String,
        targetExtension: String,
        targetBitrateKbps: Int,
    ): FsxResult<Unit> = withContext(Dispatchers.IO) {
        val diag = ensureInitialized()
        val ffmpegBin = runtimeManager.ffmpegBinary()
        if (!diag.ffmpegAvailable || ffmpegBin == null) {
            return@withContext FsxResult.Error(
                message = "FFmpeg binary is not available on this device.",
                code = ErrorCode.PROCESSING_FAILED,
            )
        }

        val args = buildList {
            add(ffmpegBin.absolutePath)
            add("-y")
            add("-i")
            add(inputPath)
            add("-vn")
            when (targetExtension.lowercase()) {
                "mp3" -> {
                    add("-c:a"); add("libmp3lame")
                    add("-b:a"); add("${targetBitrateKbps}k")
                }
                "m4a", "aac" -> {
                    add("-c:a"); add("aac")
                    add("-b:a"); add("${targetBitrateKbps}k")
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

        val pb = ProcessBuilder(args)
        pb.environment()["LD_LIBRARY_PATH"] = runtimeManager.ffmpegLdLibraryPath()
        pb.environment()["PATH"] = "${System.getenv("PATH")}:${ffmpegBin.parent}"
        pb.redirectErrorStream(true)

        var process: Process? = null
        try {
            process = pb.start()
            activeNativeProcs[jobId] = process
            val outputTail = StringBuilder()
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    currentCoroutineContext().ensureActive()
                    if (outputTail.length > 2048) outputTail.delete(0, 1024)
                    outputTail.appendLine(line)
                }
            }
            val exitCode = process.waitFor()
            val outFile = File(outputPath)
            if (exitCode == 0 && outFile.exists() && outFile.length() > 512L) {
                FsxResult.Success(Unit)
            } else {
                outFile.delete()
                FsxResult.Error(
                    message = "FFmpeg exited with code $exitCode: ${outputTail.toString().takeLast(200)}",
                    code = ErrorCode.PROCESSING_FAILED,
                )
            }
        } catch (ce: CancellationException) {
            process?.destroy()
            File(outputPath).delete()
            throw ce
        } catch (e: Exception) {
            process?.destroy()
            File(outputPath).delete()
            FsxResult.Error(
                message = "FFmpeg transcode failed: ${e.message ?: "error"}",
                cause = e,
                code = ErrorCode.PROCESSING_FAILED,
            )
        } finally {
            activeNativeProcs.remove(jobId)
        }
    }

    private suspend fun executeCancellable(
        processId: String,
        request: YoutubeDLRequest,
        timeoutMs: Long,
    ) = withTimeoutOrNull(timeoutMs) {
        executeBlockingWithCancellation(processId, request, null)
    }

    private suspend fun executeBlockingWithCancellation(
        processId: String,
        request: YoutubeDLRequest,
        callback: ((Float, Long, String) -> Unit)?,
    ) = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation {
            runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
        }
        val thread = Thread {
            try {
                val res = YoutubeDL.getInstance().execute(request, processId, callback)
                if (cont.isActive) cont.resumeWith(Result.success(res))
            } catch (t: Throwable) {
                if (cont.isActive) cont.resumeWith(Result.failure(t))
            }
        }
        thread.name = "FSX-YTDLP-$processId"
        thread.isDaemon = true
        thread.start()
    }

    private fun findExtractedAudioFile(stagingDir: File): File? {
        val audioExts = setOf("mp3", "m4a", "opus", "ogg", "webm", "flac", "wav", "aac", "mp4")
        return stagingDir.listFiles()
            ?.filter { f ->
                f.isFile &&
                    !f.name.endsWith(".part") &&
                    !f.name.endsWith(".ytdl") &&
                    !f.name.endsWith(".temp") &&
                    f.extension.lowercase() in audioExts &&
                    f.length() > 512L
            }
            ?.maxByOrNull { it.length() }
    }
}

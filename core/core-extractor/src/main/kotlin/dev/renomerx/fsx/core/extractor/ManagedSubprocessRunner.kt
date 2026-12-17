/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.extractor

import dev.renomerx.fsx.core.common.extensions.redactUrlForLogs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

enum class ExtractionOperationType(val shortCode: String) {
    SEARCH("search"),
    INSPECT_URL("inspect"),
    RESOLVE_STREAM("stream"),
    DOWNLOAD("dl"),
    FFMPEG_PROBE("ffprobe"),
    FFMPEG_TRANSCODE("ffmpeg"),
    HEALTH_CHECK("health"),
    VERSION_CHECK("ver"),
}

enum class SubprocessInactivityPolicy {
    /** Do not kill processes for stdout/stderr silence; rely on socket timeouts + hard overall deadline. */
    DISABLED,
    /** Reset inactivity timer whenever a line matches [SubprocessSpec.progressPredicate]. */
    PROGRESS_LINES,
    /** Reset inactivity timer whenever [SubprocessSpec.progressFile] size/mtime advances. */
    OUTPUT_FILE_GROWTH,
}

data class SubprocessTimeoutBudget(
    val queueWaitTimeoutMs: Long,
    val coldStartupGraceMs: Long,
    val inactivityTimeoutMs: Long,
    val overallDeadlineMs: Long,
    val inactivityPolicy: SubprocessInactivityPolicy = SubprocessInactivityPolicy.DISABLED,
)

data class SubprocessSpec(
    val correlationId: String,
    val operationType: ExtractionOperationType,
    val command: List<String>,
    val environment: Map<String, String> = emptyMap(),
    val workingDir: File? = null,
    val operationKey: String? = null,
    val budget: SubprocessTimeoutBudget = SubprocessTimeoutBudget(
        queueWaitTimeoutMs = 10_000L,
        coldStartupGraceMs = 15_000L,
        inactivityTimeoutMs = 20_000L,
        overallDeadlineMs = 45_000L,
        inactivityPolicy = SubprocessInactivityPolicy.DISABLED,
    ),
    val maxStdoutBytes: Int = 8 * 1024 * 1024,
    val maxStderrBytes: Int = 256 * 1024,
    val redirectErrorStream: Boolean = false,
    val onStdoutLine: ((String) -> Unit)? = null,
    val onStderrLine: ((String) -> Unit)? = null,
    val progressPredicate: ((String) -> Boolean)? = null,
    val progressFile: File? = null,
)

data class SubprocessTelemetry(
    val correlationId: String,
    val processId: String,
    val operationType: ExtractionOperationType,
    val startedAtWallMs: Long,
    val queueWaitMs: Long,
    val processSpawnMs: Long,
    val executionDurationMs: Long,
    val exitCode: Int?,
    val stdoutBytes: Int,
    val stderrBytes: Int,
    val stdoutTruncated: Boolean,
    val stderrTruncated: Boolean,
    val stdoutComplete: Boolean = true,
    val stderrComplete: Boolean = true,
    val cancellationOrigin: String? = null,
    val timeoutOrigin: String? = null,
    val sanitizedStdoutTail: String = "",
    val sanitizedStderrTail: String = "",
)

sealed interface SubprocessOutcome {
    val telemetry: SubprocessTelemetry

    data class Completed(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        override val telemetry: SubprocessTelemetry,
    ) : SubprocessOutcome

    data class TimedOut(
        val timeoutOrigin: String,
        val partialStdout: String,
        val partialStderr: String,
        override val telemetry: SubprocessTelemetry,
    ) : SubprocessOutcome

    data class Cancelled(
        val cancellationOrigin: String,
        val partialStdout: String,
        val partialStderr: String,
        override val telemetry: SubprocessTelemetry,
    ) : SubprocessOutcome

    data class OutputLimitExceeded(
        val streamName: String,
        val maxBytes: Int,
        val partialStderr: String,
        override val telemetry: SubprocessTelemetry,
    ) : SubprocessOutcome

    data class OutputReadFailed(
        val streamName: String,
        val reason: String,
        val partialStdout: String,
        val partialStderr: String,
        override val telemetry: SubprocessTelemetry,
    ) : SubprocessOutcome

    data class SpawnFailed(
        val cause: Throwable,
        override val telemetry: SubprocessTelemetry,
    ) : SubprocessOutcome
}

interface SubprocessExecutor {
    suspend fun run(
        spec: SubprocessSpec,
        queueWaitMs: Long = 0L,
    ): SubprocessOutcome

    fun cancelByOperationKey(operationKey: String, reason: String = "explicit_cancel"): Boolean

    fun cancelAllByOperationType(type: ExtractionOperationType, reason: String = "superseded"): Int

    fun activeProcessCount(): Int
}

/**
 * Production subprocess executor with bounded thread pools, globally unique invocation IDs,
 * concurrent buffered stream draining, idempotent process termination, separated cancellation
 * vs timeout handling, and strict cleanup before returning.
 */
class ManagedSubprocessRunner internal constructor(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val watchdogIntervalMs: Long = 250L,
    private val processFactory: (SubprocessSpec) -> Process = { spec ->
        ProcessBuilder(spec.command).apply {
            spec.workingDir?.let { directory(it) }
            redirectErrorStream(spec.redirectErrorStream)
            if (spec.environment.isNotEmpty()) {
                environment().putAll(spec.environment)
            }
        }.start()
    },
) : SubprocessExecutor {

    constructor(
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        processFactory: (SubprocessSpec) -> Process,
    ) : this(
        ioDispatcher = ioDispatcher,
        watchdogIntervalMs = 250L,
        processFactory = processFactory,
    )

    private class ManagedHandle(
        val processId: String,
        val operationType: ExtractionOperationType,
        val operationKey: String?,
        val process: Process,
        val startedNano: Long,
        val lastProgressNano: AtomicLong = AtomicLong(startedNano),
        val processExited: AtomicBoolean = AtomicBoolean(false),
        val terminated: AtomicBoolean = AtomicBoolean(false),
        val cancelOrigin: AtomicReference<String?> = AtomicReference(null),
        val timeoutOrigin: AtomicReference<String?> = AtomicReference(null),
        val lastObservedFileSize: AtomicLong = AtomicLong(-1L),
        val lastObservedFileMtime: AtomicLong = AtomicLong(-1L),
    )

    private val sequence = AtomicLong(0L)
    private val activeHandles = ConcurrentHashMap<String, ManagedHandle>()
    private val keyToProcessIds = ConcurrentHashMap<String, MutableSet<String>>()

    private val ioThreadIdx = AtomicInteger(1)
    private val streamExecutor = ThreadPoolExecutor(
        4,
        24,
        45L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(128),
        ThreadFactory { r ->
            Thread(r, "FSX-Subproc-IO-${ioThreadIdx.getAndIncrement()}").apply { isDaemon = true }
        },
    ).apply { allowCoreThreadTimeOut(true) }

    private val waiterThreadIdx = AtomicInteger(1)
    private val waiterExecutor = ThreadPoolExecutor(
        2,
        12,
        45L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(64),
        ThreadFactory { r ->
            Thread(r, "FSX-Subproc-Wait-${waiterThreadIdx.getAndIncrement()}").apply { isDaemon = true }
        },
    ).apply { allowCoreThreadTimeOut(true) }

    private val watchdogExecutor: ScheduledExecutorService = Executors.newScheduledThreadPool(1) { r ->
        Thread(r, "FSX-Subproc-Watchdog").apply { isDaemon = true }
    }

    override suspend fun run(
        spec: SubprocessSpec,
        queueWaitMs: Long,
    ): SubprocessOutcome {
        val processId = "${spec.operationType.shortCode}_${sequence.incrementAndGet()}_${UUID.randomUUID().toString().take(6)}"
        val wallStartMs = System.currentTimeMillis()
        val spawnStartNano = System.nanoTime()

        return withContext(ioDispatcher) {
            val process = try {
                processFactory(spec)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                val spawnMs = ((System.nanoTime() - spawnStartNano) / 1_000_000L).coerceAtLeast(0L)
                val telemetry = SubprocessTelemetry(
                    correlationId = spec.correlationId,
                    processId = processId,
                    operationType = spec.operationType,
                    startedAtWallMs = wallStartMs,
                    queueWaitMs = queueWaitMs,
                    processSpawnMs = spawnMs,
                    executionDurationMs = 0L,
                    exitCode = null,
                    stdoutBytes = 0,
                    stderrBytes = 0,
                    stdoutTruncated = false,
                    stderrTruncated = false,
                    sanitizedStderrTail = sanitizeForLogs(t.message.orEmpty()),
                )
                return@withContext SubprocessOutcome.SpawnFailed(t, telemetry)
            }

            val spawnDoneNano = System.nanoTime()
            val spawnMs = ((spawnDoneNano - spawnStartNano) / 1_000_000L).coerceAtLeast(0L)
            val handle = ManagedHandle(
                processId = processId,
                operationType = spec.operationType,
                operationKey = spec.operationKey,
                process = process,
                startedNano = spawnDoneNano,
            )
            registerHandle(handle)

            val stdoutDrain = DrainResult()
            val stderrDrain = DrainResult()
            var stdoutFuture: Future<*>? = null
            var stderrFuture: Future<*>? = null
            var watchdogFuture: ScheduledFuture<*>? = null
            var waiterFuture: Future<*>? = null

            try {
                stdoutFuture = streamExecutor.submit {
                    drainStream(
                        stream = process.inputStream,
                        maxBytes = spec.maxStdoutBytes,
                        keepTailOnly = false,
                        handle = handle,
                        onLine = spec.onStdoutLine,
                        progressPredicate = if (spec.budget.inactivityPolicy == SubprocessInactivityPolicy.PROGRESS_LINES) {
                            spec.progressPredicate
                        } else null,
                        target = stdoutDrain,
                    )
                }
                if (!spec.redirectErrorStream) {
                    stderrFuture = streamExecutor.submit {
                        drainStream(
                            stream = process.errorStream,
                            maxBytes = spec.maxStderrBytes,
                            keepTailOnly = true,
                            handle = handle,
                            onLine = spec.onStderrLine,
                            progressPredicate = if (spec.budget.inactivityPolicy == SubprocessInactivityPolicy.PROGRESS_LINES) {
                                spec.progressPredicate
                            } else null,
                            target = stderrDrain,
                        )
                    }
                } else {
                    stderrDrain.eofReached.set(true)
                }

                val pollMs = watchdogIntervalMs.coerceIn(25L, 500L)
                watchdogFuture = watchdogExecutor.scheduleAtFixedRate(
                    {
                        if (handle.terminated.get() || handle.processExited.get() || !isProcessAlive(process)) {
                            return@scheduleAtFixedRate
                        }
                        val now = System.nanoTime()
                        val elapsedMs = (now - handle.startedNano) / 1_000_000L

                        if (spec.budget.inactivityPolicy == SubprocessInactivityPolicy.OUTPUT_FILE_GROWTH) {
                            spec.progressFile?.let { f ->
                                if (f.exists()) {
                                    val len = f.length()
                                    val mtime = f.lastModified()
                                    val prevLen = handle.lastObservedFileSize.getAndSet(len)
                                    val prevMtime = handle.lastObservedFileMtime.getAndSet(mtime)
                                    if (len > prevLen || mtime > prevMtime) {
                                        handle.lastProgressNano.set(now)
                                    }
                                }
                            }
                        }

                        if (elapsedMs >= spec.budget.overallDeadlineMs) {
                            terminateHandleIdempotently(
                                handle = handle,
                                reason = "overall_deadline_${spec.budget.overallDeadlineMs}ms",
                                isTimeout = true,
                            )
                        } else if (spec.budget.inactivityPolicy != SubprocessInactivityPolicy.DISABLED) {
                            val idleMs = (now - handle.lastProgressNano.get()) / 1_000_000L
                            if (elapsedMs >= spec.budget.coldStartupGraceMs &&
                                idleMs >= spec.budget.inactivityTimeoutMs
                            ) {
                                terminateHandleIdempotently(
                                    handle = handle,
                                    reason = "inactivity_${spec.budget.inactivityTimeoutMs}ms",
                                    isTimeout = true,
                                )
                            }
                        }
                    },
                    pollMs,
                    pollMs,
                    TimeUnit.MILLISECONDS,
                )

                val exitCode = suspendCancellableCoroutine<Int?> { cont ->
                    cont.invokeOnCancellation { cause ->
                        terminateHandleIdempotently(
                            handle = handle,
                            reason = cause?.message?.takeIf { it.isNotBlank() } ?: "coroutine_cancelled",
                            isTimeout = false,
                        )
                    }
                    waiterFuture = waiterExecutor.submit {
                        try {
                            val code = process.waitFor()
                            // Mark natural exit BEFORE awaiting stream drain so watchdog cannot
                            // overwrite a naturally completed process while large pipes finish flushing.
                            handle.processExited.set(true)
                            watchdogFuture?.cancel(false)

                            val elapsedSinceSpawnMs = (System.nanoTime() - spawnDoneNano) / 1_000_000L
                            val drainBudgetMs = (spec.budget.overallDeadlineMs - elapsedSinceSpawnMs)
                                .coerceIn(3_000L, 15_000L)
                            runCatching { stdoutFuture.get(drainBudgetMs, TimeUnit.MILLISECONDS) }
                                .onFailure { err -> stdoutDrain.readError.compareAndSet(null, err) }
                            runCatching { stderrFuture?.get(2_500L, TimeUnit.MILLISECONDS) }
                                .onFailure { err -> stderrDrain.readError.compareAndSet(null, err) }

                            if (cont.isActive) cont.resume(code)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            if (cont.isActive) cont.resume(null)
                        } catch (t: Throwable) {
                            stdoutDrain.readError.compareAndSet(null, t)
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                }

                val execMs = ((System.nanoTime() - spawnDoneNano) / 1_000_000L).coerceAtLeast(0L)
                val stdoutText = stdoutDrain.snapshotText()
                val stderrText = stderrDrain.snapshotText()
                val timeoutOrigin = handle.timeoutOrigin.get()
                val cancelOrigin = handle.cancelOrigin.get()
                val stdoutOk = stdoutDrain.eofReached.get() && stdoutDrain.readError.get() == null
                val stderrOk = stderrDrain.eofReached.get() && stderrDrain.readError.get() == null

                val telemetry = SubprocessTelemetry(
                    correlationId = spec.correlationId,
                    processId = processId,
                    operationType = spec.operationType,
                    startedAtWallMs = wallStartMs,
                    queueWaitMs = queueWaitMs,
                    processSpawnMs = spawnMs,
                    executionDurationMs = execMs,
                    exitCode = exitCode,
                    stdoutBytes = stdoutDrain.totalBytes.get(),
                    stderrBytes = stderrDrain.totalBytes.get(),
                    stdoutTruncated = stdoutDrain.truncated.get(),
                    stderrTruncated = stderrDrain.truncated.get(),
                    stdoutComplete = stdoutOk,
                    stderrComplete = stderrOk,
                    cancellationOrigin = cancelOrigin,
                    timeoutOrigin = timeoutOrigin,
                    sanitizedStdoutTail = sanitizeForLogs(stdoutText.takeLast(512)),
                    sanitizedStderrTail = sanitizeForLogs(stderrText.takeLast(512)),
                )

                when {
                    timeoutOrigin != null -> SubprocessOutcome.TimedOut(
                        timeoutOrigin = timeoutOrigin,
                        partialStdout = stdoutText,
                        partialStderr = stderrText,
                        telemetry = telemetry,
                    )
                    cancelOrigin != null -> SubprocessOutcome.Cancelled(
                        cancellationOrigin = cancelOrigin,
                        partialStdout = stdoutText,
                        partialStderr = stderrText,
                        telemetry = telemetry,
                    )
                    stdoutDrain.truncated.get() -> SubprocessOutcome.OutputLimitExceeded(
                        streamName = "stdout",
                        maxBytes = spec.maxStdoutBytes,
                        partialStderr = stderrText,
                        telemetry = telemetry,
                    )
                    stdoutDrain.readError.get() != null || !stdoutDrain.eofReached.get() -> SubprocessOutcome.OutputReadFailed(
                        streamName = "stdout",
                        reason = stdoutDrain.readError.get()?.message ?: "stdout pipe closed before EOF",
                        partialStdout = stdoutText,
                        partialStderr = stderrText,
                        telemetry = telemetry,
                    )
                    exitCode != null -> SubprocessOutcome.Completed(
                        exitCode = exitCode,
                        stdout = stdoutText,
                        stderr = stderrText,
                        telemetry = telemetry,
                    )
                    else -> SubprocessOutcome.Cancelled(
                        cancellationOrigin = "waiter_interrupted",
                        partialStdout = stdoutText,
                        partialStderr = stderrText,
                        telemetry = telemetry,
                    )
                }
            } finally {
                withContext(NonCancellable) {
                    watchdogFuture?.cancel(false)
                    if (!handle.terminated.get() && isProcessAlive(process)) {
                        terminateHandleIdempotently(handle, "scope_cleanup", isTimeout = false)
                    }
                    runCatching { stdoutFuture?.get(500L, TimeUnit.MILLISECONDS) }
                    runCatching { stderrFuture?.get(500L, TimeUnit.MILLISECONDS) }
                    waiterFuture?.cancel(true)
                    unregisterHandle(handle)
                }
            }
        }
    }

    override fun cancelByOperationKey(operationKey: String, reason: String): Boolean {
        val ids = keyToProcessIds[operationKey]?.toList().orEmpty()
        var any = false
        for (pid in ids) {
            activeHandles[pid]?.let { handle ->
                terminateHandleIdempotently(handle, reason, isTimeout = false)
                any = true
            }
        }
        return any
    }

    override fun cancelAllByOperationType(type: ExtractionOperationType, reason: String): Int {
        var count = 0
        for (handle in activeHandles.values) {
            if (handle.operationType == type) {
                terminateHandleIdempotently(handle, reason, isTimeout = false)
                count++
            }
        }
        return count
    }

    override fun activeProcessCount(): Int = activeHandles.size

    private fun registerHandle(handle: ManagedHandle) {
        activeHandles[handle.processId] = handle
        handle.operationKey?.let { key ->
            keyToProcessIds.computeIfAbsent(key) { ConcurrentHashMap.newKeySet() }.add(handle.processId)
        }
    }

    private fun unregisterHandle(handle: ManagedHandle) {
        activeHandles.remove(handle.processId)
        handle.operationKey?.let { key ->
            keyToProcessIds[key]?.let { set ->
                set.remove(handle.processId)
                if (set.isEmpty()) keyToProcessIds.remove(key, set)
            }
        }
    }

    private fun terminateHandleIdempotently(
        handle: ManagedHandle,
        reason: String,
        isTimeout: Boolean,
    ) {
        if (isTimeout && handle.processExited.get()) return
        if (!handle.terminated.compareAndSet(false, true)) return
        if (isTimeout) {
            handle.timeoutOrigin.compareAndSet(null, reason)
        } else {
            handle.cancelOrigin.compareAndSet(null, reason)
        }
        runCatching { handle.process.destroy() }
        val exited = runCatching { handle.process.waitFor(250L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!exited && isProcessAlive(handle.process)) {
            runCatching { handle.process.destroyForcibly() }
            runCatching { handle.process.waitFor(400L, TimeUnit.MILLISECONDS) }
        }
        runCatching { handle.process.inputStream.close() }
        runCatching { handle.process.errorStream.close() }
        runCatching { handle.process.outputStream.close() }
    }

    private fun isProcessAlive(process: Process): Boolean = runCatching { process.isAlive }.getOrDefault(false)

    private fun drainStream(
        stream: InputStream,
        maxBytes: Int,
        keepTailOnly: Boolean,
        handle: ManagedHandle,
        onLine: ((String) -> Unit)?,
        progressPredicate: ((String) -> Boolean)?,
        target: DrainResult,
    ) {
        try {
            BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8), 16_384).use { reader ->
                val lineBuf = StringBuilder()
                val charBuf = CharArray(8_192)
                while (true) {
                    val read = reader.read(charBuf)
                    if (read < 0) {
                        target.eofReached.set(true)
                        break
                    }
                    if (read == 0) continue
                    target.totalBytes.addAndGet(read)

                    for (i in 0 until read) {
                        val ch = charBuf[i]
                        target.appendChar(ch, maxBytes, keepTailOnly)
                        if (onLine != null || progressPredicate != null) {
                            if (ch == '\n' || ch == '\r') {
                                if (lineBuf.isNotEmpty()) {
                                    val line = lineBuf.toString()
                                    lineBuf.setLength(0)
                                    if (progressPredicate?.invoke(line) == true) {
                                        handle.lastProgressNano.set(System.nanoTime())
                                    }
                                    if (onLine != null) runCatching { onLine(line) }
                                }
                            } else {
                                if (lineBuf.length < 4096) lineBuf.append(ch)
                            }
                        }
                    }
                }
                if (lineBuf.isNotEmpty()) {
                    val tailLine = lineBuf.toString()
                    if (progressPredicate?.invoke(tailLine) == true) {
                        handle.lastProgressNano.set(System.nanoTime())
                    }
                    if (onLine != null) runCatching { onLine(tailLine) }
                }
            }
        } catch (ioe: IOException) {
            if (!handle.terminated.get()) {
                target.readError.compareAndSet(null, ioe)
                Timber.w(ioe, "[${handle.processId}] Unexpected subprocess stream read error")
            }
        } catch (t: Throwable) {
            if (!handle.terminated.get()) {
                target.readError.compareAndSet(null, t)
            }
        }
    }

    private class DrainResult {
        private val sb = StringBuilder()
        val totalBytes = AtomicInteger(0)
        val truncated = AtomicBoolean(false)
        val eofReached = AtomicBoolean(false)
        val readError = AtomicReference<Throwable?>(null)

        @Synchronized
        fun appendChar(ch: Char, maxBytes: Int, keepTailOnly: Boolean) {
            if (keepTailOnly) {
                if (sb.length >= maxBytes) {
                    truncated.set(true)
                    val drop = (maxBytes / 4).coerceAtLeast(1)
                    sb.delete(0, drop)
                }
                sb.append(ch)
            } else {
                if (sb.length < maxBytes) {
                    sb.append(ch)
                } else {
                    truncated.set(true)
                }
            }
        }

        @Synchronized
        fun snapshotText(): String = sb.toString()
    }

    companion object {
        private val URL_IN_TEXT_REGEX = Regex("https?://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)

        fun sanitizeForLogs(raw: String): String {
            if (raw.isBlank()) return ""
            return URL_IN_TEXT_REGEX.replace(raw) { match ->
                match.value.redactUrlForLogs()
            }.trim()
        }
    }
}

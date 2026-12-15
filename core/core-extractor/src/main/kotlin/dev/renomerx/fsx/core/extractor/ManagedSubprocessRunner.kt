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
import java.util.concurrent.TimeoutException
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
    /** Quiet work (metadata/network resolution) is bounded only by the operation deadline/socket timeout. */
    OVERALL_DEADLINE_ONLY,
    /** Any emitted output is a meaningful heartbeat (e.g. bounded local diagnostics). */
    OUTPUT_ACTIVITY,
    /** Only recognized transfer-progress lines reset inactivity. */
    PROGRESS_ACTIVITY,
    /** Growth of the designated output file is measurable processing progress. */
    FILE_GROWTH,
}

data class SubprocessTimeoutBudget(
    val queueWaitTimeoutMs: Long,
    val coldStartupGraceMs: Long,
    val inactivityTimeoutMs: Long,
    val overallDeadlineMs: Long,
    val inactivityPolicy: SubprocessInactivityPolicy = SubprocessInactivityPolicy.OUTPUT_ACTIVITY,
)

data class SubprocessSpec(
    val correlationId: String,
    val operationType: ExtractionOperationType,
    val command: List<String>,
    val environment: Map<String, String> = emptyMap(),
    val workingDir: File? = null,
    val operationKey: String? = null,
    /** Sanitized host of a user-selected HTTPS target; never includes URL path or query data. */
    val diagnosticHostHint: String? = null,
    val budget: SubprocessTimeoutBudget = SubprocessTimeoutBudget(
        queueWaitTimeoutMs = 10_000L,
        coldStartupGraceMs = 15_000L,
        inactivityTimeoutMs = 20_000L,
        overallDeadlineMs = 38_000L,
    ),
    val maxStdoutBytes: Int = 8 * 1024 * 1024,
    val maxStderrBytes: Int = 256 * 1024,
    val redirectErrorStream: Boolean = false,
    val onStdoutLine: ((String) -> Unit)? = null,
    val onStderrLine: ((String) -> Unit)? = null,
    val progressLinePredicate: ((String) -> Boolean)? = null,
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
    val requestedHostname: String? = null,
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
        val stream: String,
        val partialStdout: String,
        val partialStderr: String,
        override val telemetry: SubprocessTelemetry,
    ) : SubprocessOutcome

    data class OutputReadFailed(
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
class ManagedSubprocessRunner(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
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

    private class ManagedHandle(
        val processId: String,
        val operationType: ExtractionOperationType,
        val operationKey: String?,
        val process: Process,
        val startedNano: Long,
        val lastActivityNano: AtomicLong = AtomicLong(startedNano),
        val terminated: AtomicBoolean = AtomicBoolean(false),
        val processCompleted: AtomicBoolean = AtomicBoolean(false),
        val observedProgressFileSize: AtomicLong = AtomicLong(-1L),
        val cancelOrigin: AtomicReference<String?> = AtomicReference(null),
        val timeoutOrigin: AtomicReference<String?> = AtomicReference(null),
    )

    private val sequence = AtomicLong(0L)
    private val registryLock = Any()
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
                    requestedHostname = spec.diagnosticHostHint?.let { sanitizeHostname(it) },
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
                        progressLinePredicate = spec.progressLinePredicate,
                        activityPolicy = spec.budget.inactivityPolicy,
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
                            progressLinePredicate = spec.progressLinePredicate,
                            activityPolicy = spec.budget.inactivityPolicy,
                            target = stderrDrain,
                        )
                    }
                }

                watchdogFuture = watchdogExecutor.scheduleWithFixedDelay(
                    {
                        if (handle.processCompleted.get() || handle.terminated.get()) return@scheduleWithFixedDelay
                        if (!isProcessAlive(process)) {
                            handle.processCompleted.compareAndSet(false, true)
                            return@scheduleWithFixedDelay
                        }
                        val now = System.nanoTime()
                        if (spec.budget.inactivityPolicy == SubprocessInactivityPolicy.FILE_GROWTH) {
                            val size = spec.progressFile?.takeIf { it.isFile }?.length()
                            if (size != null) {
                                val previous = handle.observedProgressFileSize.getAndSet(size)
                                if (previous >= 0L && size != previous) handle.lastActivityNano.set(now)
                            }
                        }
                        val elapsedMs = (now - handle.startedNano) / 1_000_000L
                        val idleMs = (now - handle.lastActivityNano.get()) / 1_000_000L
                        if (elapsedMs >= spec.budget.overallDeadlineMs) {
                            terminateHandleIdempotently(
                                handle = handle,
                                reason = "overall_deadline_${spec.budget.overallDeadlineMs}ms",
                                isTimeout = true,
                            )
                        } else if (spec.budget.inactivityPolicy != SubprocessInactivityPolicy.OVERALL_DEADLINE_ONLY &&
                            elapsedMs >= spec.budget.coldStartupGraceMs &&
                            idleMs >= spec.budget.inactivityTimeoutMs
                        ) {
                            terminateHandleIdempotently(
                                handle = handle,
                                reason = "inactivity_${spec.budget.inactivityTimeoutMs}ms",
                                isTimeout = true,
                            )
                        }
                    },
                    250L,
                    250L,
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
                            handle.processCompleted.set(true)
                            // A process exit closes its pipes. Do not publish a result until both
                            // drains have observed EOF; use the same absolute execution deadline
                            // so a pathological reader cannot keep the invocation alive forever.
                            fun awaitDrain(future: Future<*>?) {
                                if (future == null) return
                                val remainingNanos = TimeUnit.MILLISECONDS.toNanos(spec.budget.overallDeadlineMs) -
                                    (System.nanoTime() - handle.startedNano)
                                if (remainingNanos <= 0L) throw TimeoutException("output_drain_deadline")
                                future.get(remainingNanos, TimeUnit.NANOSECONDS)
                            }
                            awaitDrain(stdoutFuture)
                            awaitDrain(stderrFuture)
                            if (cont.isActive) cont.resume(code)
                        } catch (timeout: TimeoutException) {
                            handle.timeoutOrigin.compareAndSet(
                                null,
                                "output_drain_deadline_${spec.budget.overallDeadlineMs}ms",
                            )
                            runCatching { process.inputStream.close() }
                            runCatching { process.errorStream.close() }
                            stdoutFuture?.cancel(true)
                            stderrFuture?.cancel(true)
                            if (cont.isActive) cont.resume(null)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                            if (cont.isActive) cont.resume(null)
                        } catch (_: Throwable) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                }

                val execMs = ((System.nanoTime() - spawnDoneNano) / 1_000_000L).coerceAtLeast(0L)
                val stdoutText = stdoutDrain.snapshotText()
                val stderrText = stderrDrain.snapshotText()
                val timeoutOrigin = handle.timeoutOrigin.get()
                val cancelOrigin = handle.cancelOrigin.get()
                val outputFailure = stdoutDrain.failure.get() ?: stderrDrain.failure.get()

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
                    stdoutComplete = stdoutDrain.completed.get(),
                    stderrComplete = spec.redirectErrorStream || stderrDrain.completed.get(),
                    cancellationOrigin = cancelOrigin,
                    timeoutOrigin = timeoutOrigin,
                    sanitizedStdoutTail = sanitizeForLogs(stdoutText.takeLast(512)),
                    sanitizedStderrTail = sanitizeForLogs(stderrText.takeLast(512)),
                    requestedHostname = spec.diagnosticHostHint?.let { sanitizeHostname(it) },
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
                    outputFailure != null -> SubprocessOutcome.OutputReadFailed(
                        reason = outputFailure.message ?: outputFailure.javaClass.simpleName,
                        partialStdout = stdoutText,
                        partialStderr = stderrText,
                        telemetry = telemetry,
                    )
                    stdoutDrain.truncated.get() -> SubprocessOutcome.OutputLimitExceeded(
                        stream = "stdout",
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
                    // Reader tasks are joined before releasing this invocation's resources.
                    // On cancellation the process streams have already been closed by termination.
                    runCatching { stdoutFuture?.get(2_000L, TimeUnit.MILLISECONDS) }
                    runCatching { stderrFuture?.get(2_000L, TimeUnit.MILLISECONDS) }
                    waiterFuture?.cancel(true)
                    unregisterHandle(handle)
                }
            }
        }
    }

    override fun cancelByOperationKey(operationKey: String, reason: String): Boolean {
        val handles = synchronized(registryLock) {
            keyToProcessIds[operationKey]?.mapNotNull(activeHandles::get).orEmpty()
        }
        handles.forEach { terminateHandleIdempotently(it, reason, isTimeout = false) }
        return handles.isNotEmpty()
    }

    override fun cancelAllByOperationType(type: ExtractionOperationType, reason: String): Int {
        val handles = synchronized(registryLock) {
            activeHandles.values.filter { it.operationType == type }
        }
        handles.forEach { terminateHandleIdempotently(it, reason, isTimeout = false) }
        return handles.size
    }

    override fun activeProcessCount(): Int = synchronized(registryLock) { activeHandles.size }

    private fun registerHandle(handle: ManagedHandle): Unit = synchronized(registryLock) {
        // Publish the handle and its cancellation-key index as one visible registry update.
        activeHandles[handle.processId] = handle
        handle.operationKey?.let { key ->
            keyToProcessIds.computeIfAbsent(key) { ConcurrentHashMap.newKeySet() }.add(handle.processId)
        }
    }

    private fun unregisterHandle(handle: ManagedHandle): Unit = synchronized(registryLock) {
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
        if (handle.processCompleted.get() || !isProcessAlive(handle.process)) {
            handle.processCompleted.set(true)
            return
        }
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
        progressLinePredicate: ((String) -> Boolean)?,
        activityPolicy: SubprocessInactivityPolicy,
        target: DrainResult,
    ) {
        var reachedEof = false
        try {
            BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8), 16_384).use { reader ->
                val lineBuf = StringBuilder()
                val charBuf = CharArray(8_192)
                while (true) {
                    val read = reader.read(charBuf)
                    if (read < 0) {
                        reachedEof = true
                        break
                    }
                    if (read == 0) continue
                    if (activityPolicy == SubprocessInactivityPolicy.OUTPUT_ACTIVITY) {
                        handle.lastActivityNano.set(System.nanoTime())
                    }
                    target.totalBytes.addAndGet(String(charBuf, 0, read).toByteArray(StandardCharsets.UTF_8).size)

                    for (i in 0 until read) {
                        val ch = charBuf[i]
                        target.appendChar(ch, maxBytes, keepTailOnly)
                        if (onLine != null) {
                            if (ch == '\n' || ch == '\r') {
                                if (lineBuf.isNotEmpty()) {
                                    val line = lineBuf.toString()
                                    lineBuf.setLength(0)
                                    if (activityPolicy == SubprocessInactivityPolicy.OUTPUT_ACTIVITY ||
                                        (activityPolicy == SubprocessInactivityPolicy.PROGRESS_ACTIVITY &&
                                            runCatching { progressLinePredicate?.invoke(line) == true }.getOrDefault(false))
                                    ) handle.lastActivityNano.set(System.nanoTime())
                                    runCatching { onLine(line) }
                                }
                            } else {
                                if (lineBuf.length < 4096) lineBuf.append(ch)
                            }
                        }
                    }
                }
                if (onLine != null && lineBuf.isNotEmpty()) {
                    val line = lineBuf.toString()
                    if (activityPolicy == SubprocessInactivityPolicy.OUTPUT_ACTIVITY ||
                        (activityPolicy == SubprocessInactivityPolicy.PROGRESS_ACTIVITY &&
                            runCatching { progressLinePredicate?.invoke(line) == true }.getOrDefault(false))
                    ) handle.lastActivityNano.set(System.nanoTime())
                    runCatching { onLine(line) }
                }
            }
        } catch (ioe: IOException) {
            if (!handle.terminated.get()) {
                target.failure.compareAndSet(null, ioe)
                Timber.w(ioe, "[${handle.processId}] Unexpected subprocess stream read error")
            }
        } catch (t: Throwable) {
            if (!handle.terminated.get()) target.failure.compareAndSet(null, t)
        } finally {
            target.completed.set(reachedEof)
        }
    }

    private class DrainResult {
        private val sb = StringBuilder()
        private var storedBytes = 0
        val totalBytes = AtomicInteger(0)
        val truncated = AtomicBoolean(false)
        val completed = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>(null)

        @Synchronized
        fun appendChar(ch: Char, maxBytes: Int, keepTailOnly: Boolean) {
            val charBytes = utf8ByteLength(ch)
            if (keepTailOnly) {
                while (storedBytes + charBytes > maxBytes && sb.isNotEmpty()) {
                    val removedBytes = utf8ByteLength(sb[0])
                    sb.deleteCharAt(0)
                    storedBytes -= removedBytes
                    truncated.set(true)
                }
                if (charBytes <= maxBytes) {
                    sb.append(ch)
                    storedBytes += charBytes
                } else {
                    truncated.set(true)
                }
            } else {
                if (storedBytes + charBytes <= maxBytes) {
                    sb.append(ch)
                    storedBytes += charBytes
                } else {
                    truncated.set(true)
                }
            }
        }

        @Synchronized
        fun snapshotText(): String = sb.toString()

        private fun utf8ByteLength(ch: Char): Int = when {
            ch.code <= 0x7f -> 1
            ch.code <= 0x7ff -> 2
            else -> 3
        }
    }

    companion object {
        private val URL_IN_TEXT_REGEX = Regex("https?://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
        private val SENSITIVE_VALUE_REGEX = Regex(
            "(?i)\\b(cookie|authorization|bearer|token|signature|sig|password|passwd|secret)([\\s=:]+)(?:bearer[\\s]+)?[^\\s,;]+",
        )
        private val PRIVATE_PATH_REGEX = Regex("/(?:data/user(?:_de)?/\\d+|home/[^/]+)(?:/[^\\s]*)?", RegexOption.IGNORE_CASE)
        private val HOSTNAME_REGEX = Regex("(?i)^(?:[a-z0-9](?:[a-z0-9.-]{0,251}[a-z0-9])?|\\[[0-9a-f:]+])$")

        fun sanitizeHostname(raw: String): String? {
            val host = raw.trim().trimEnd('.').lowercase()
            return host.takeIf { it.length <= 253 && HOSTNAME_REGEX.matches(it) }
        }

        fun sanitizeForLogs(raw: String): String {
            if (raw.isBlank()) return ""
            val redactedUrls = URL_IN_TEXT_REGEX.replace(raw) { match ->
                match.value.redactUrlForLogs()
            }
            val redactedSecrets = SENSITIVE_VALUE_REGEX.replace(redactedUrls) {
                "${it.groupValues[1]}${it.groupValues[2]}***"
            }
            return PRIVATE_PATH_REGEX.replace(redactedSecrets, "<private-path>").trim()
        }
    }
}

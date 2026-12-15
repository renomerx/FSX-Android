/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.extractor

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ManagedSubprocessRunnerTest {

    private class FakeProcess(
        private val stdoutText: String = "",
        private val stderrText: String = "",
        private val waitMillis: Long = 10L,
        private val exitCodeValue: Int = 0,
        private val throwInterruptedIoOnDestroy: Boolean = false,
        private val onStart: (() -> Unit)? = null,
        private val onDestroyHook: (() -> Unit)? = null,
    ) : Process() {
        private val latch = CountDownLatch(1)
        private val destroyed = AtomicBoolean(false)
        private val destroyCalls = AtomicInteger(0)

        private val stdoutStream: InputStream = if (!throwInterruptedIoOnDestroy) {
            ByteArrayInputStream(stdoutText.toByteArray(Charsets.UTF_8))
        } else {
            object : InputStream() {
                override fun read(): Int {
                    latch.await(5, TimeUnit.SECONDS)
                    throw InterruptedIOException("read interrupted by close() on another thread")
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    latch.await(5, TimeUnit.SECONDS)
                    throw InterruptedIOException("read interrupted by close() on another thread")
                }
            }
        }

        private val stderrStream: InputStream = if (!throwInterruptedIoOnDestroy) {
            ByteArrayInputStream(stderrText.toByteArray(Charsets.UTF_8))
        } else {
            object : InputStream() {
                override fun read(): Int {
                    latch.await(5, TimeUnit.SECONDS)
                    throw InterruptedIOException("read interrupted by close() on another thread")
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    latch.await(5, TimeUnit.SECONDS)
                    throw InterruptedIOException("read interrupted by close() on another thread")
                }
            }
        }

        init {
            onStart?.invoke()
            if (!throwInterruptedIoOnDestroy && waitMillis > 0L) {
                Thread {
                    latch.await(waitMillis, TimeUnit.MILLISECONDS)
                    latch.countDown()
                }.apply { isDaemon = true }.start()
            }
        }

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = stdoutStream
        override fun getErrorStream(): InputStream = stderrStream

        override fun waitFor(): Int {
            latch.await(5, TimeUnit.SECONDS)
            return if (destroyed.get()) 137 else exitCodeValue
        }

        override fun exitValue(): Int {
            if (latch.count > 0) throw IllegalThreadStateException("Process still running")
            return if (destroyed.get()) 137 else exitCodeValue
        }

        override fun destroy() {
            if (destroyed.compareAndSet(false, true)) {
                destroyCalls.incrementAndGet()
                onDestroyHook?.invoke()
                latch.countDown()
            }
        }

        override fun destroyForcibly(): Process {
            destroy()
            return this
        }

        override fun isAlive(): Boolean = latch.count > 0

        fun destroyCount(): Int = destroyCalls.get()
        fun completeNormally() { latch.countDown() }
    }

    @Test
    fun `assigns globally unique ids and serializes semaphore permits cleanly`() = runBlocking {
        val semaphore = Semaphore(1)
        val activeCount = AtomicInteger(0)
        val maxConcurrentSeen = AtomicInteger(0)
        val seenSpecs = Collections.synchronizedSet(mutableSetOf<String>())

        val runner = ManagedSubprocessRunner(Dispatchers.IO) { spec ->
            seenSpecs.add(spec.correlationId)
            val nowActive = activeCount.incrementAndGet()
            maxConcurrentSeen.updateAndGet { maxOf(it, nowActive) }
            FakeProcess(
                stdoutText = """{"entries":[]}""",
                stderrText = "",
                waitMillis = 12L,
                exitCodeValue = 0,
            ).also {
                activeCount.decrementAndGet()
            }
        }

        val outcomes = (1..10).map { idx ->
            async {
                semaphore.withPermit {
                    runner.run(
                        SubprocessSpec(
                            correlationId = "corr-$idx-${System.nanoTime()}",
                            operationType = ExtractionOperationType.SEARCH,
                            command = listOf("yt-dlp", "query-$idx"),
                            budget = SubprocessTimeoutBudget(
                                queueWaitTimeoutMs = 3_000L,
                                coldStartupGraceMs = 3_000L,
                                inactivityTimeoutMs = 3_000L,
                                overallDeadlineMs = 5_000L,
                            ),
                        )
                    )
                }
            }
        }.awaitAll()

        assertThat(outcomes).hasSize(10)
        val procIds = outcomes.map { it.telemetry.processId }.toSet()
        assertThat(procIds).hasSize(10)
        assertThat(seenSpecs).hasSize(10)
        assertThat(maxConcurrentSeen.get()).isEqualTo(1)
        assertThat(outcomes.all { it is SubprocessOutcome.Completed && it.exitCode == 0 }).isTrue()
        assertThat(runner.activeProcessCount()).isEqualTo(0)
    }

    @Test
    fun `coroutine cancellation triggers idempotent destroy suppresses pipe closure and releases permit after cleanup`() = runBlocking {
        val semaphore = Semaphore(1)
        val started = CompletableDeferred<Unit>()
        val cleanupFinished = AtomicBoolean(false)
        lateinit var fakeProc: FakeProcess

        val runner = ManagedSubprocessRunner(Dispatchers.IO) {
            fakeProc = FakeProcess(
                throwInterruptedIoOnDestroy = true,
                onStart = { started.complete(Unit) },
                onDestroyHook = {
                    Thread.sleep(25L)
                    cleanupFinished.set(true)
                },
            )
            fakeProc
        }

        val job = launch {
            semaphore.withPermit {
                val out = runner.run(
                    SubprocessSpec(
                        correlationId = "cancel-test",
                        operationType = ExtractionOperationType.SEARCH,
                        command = listOf("yt-dlp", "slow"),
                        operationKey = "search:slow",
                        budget = SubprocessTimeoutBudget(2_000L, 2_000L, 2_000L, 5_000L),
                    )
                )
                assertThat(out).isInstanceOf(SubprocessOutcome.Cancelled::class.java)
            }
        }

        started.await()
        job.cancelAndJoin()

        assertThat(cleanupFinished.get()).isTrue()
        assertThat(fakeProc.destroyCount()).isEqualTo(1)
        assertThat(semaphore.availablePermits).isEqualTo(1)
        assertThat(runner.activeProcessCount()).isEqualTo(0)
    }

    @Test
    fun `overall timeout destroys hanging process once and records OVERALL_DEADLINE`() = runBlocking {
        lateinit var hangingProc: FakeProcess
        val runner = ManagedSubprocessRunner(Dispatchers.IO) {
            hangingProc = FakeProcess(
                waitMillis = 2_000L,
                throwInterruptedIoOnDestroy = true,
            )
            hangingProc
        }

        val outcome = runner.run(
            SubprocessSpec(
                correlationId = "timeout-test",
                operationType = ExtractionOperationType.INSPECT_URL,
                command = listOf("yt-dlp", "https://example.com/watch?v=1"),
                budget = SubprocessTimeoutBudget(
                    queueWaitTimeoutMs = 1_000L,
                    coldStartupGraceMs = 5_000L,
                    inactivityTimeoutMs = 5_000L,
                    overallDeadlineMs = 120L,
                ),
            )
        )

        assertThat(outcome).isInstanceOf(SubprocessOutcome.TimedOut::class.java)
        val timedOut = outcome as SubprocessOutcome.TimedOut
        assertThat(timedOut.timeoutOrigin).isEqualTo("overall_deadline_120ms")
        assertThat(hangingProc.destroyCount()).isEqualTo(1)
        assertThat(runner.activeProcessCount()).isEqualTo(0)
    }

    @Test
    fun `quiet metadata subprocess may exceed inactivity threshold but remains bounded by overall deadline`() = runBlocking {
        val runner = ManagedSubprocessRunner(Dispatchers.IO) {
            FakeProcess(waitMillis = 260L, exitCodeValue = 0)
        }
        val out = runner.run(
            SubprocessSpec(
                correlationId = "quiet-inspection",
                operationType = ExtractionOperationType.INSPECT_URL,
                command = listOf("yt-dlp", "--dump-single-json"),
                diagnosticHostHint = "WWW.YouTube.com.",
                budget = SubprocessTimeoutBudget(
                    queueWaitTimeoutMs = 500L,
                    coldStartupGraceMs = 40L,
                    inactivityTimeoutMs = 70L,
                    overallDeadlineMs = 1_000L,
                    inactivityPolicy = SubprocessInactivityPolicy.OVERALL_DEADLINE_ONLY,
                ),
            ),
        )
        assertThat(out).isInstanceOf(SubprocessOutcome.Completed::class.java)
        assertThat(out.telemetry.executionDurationMs).isAtLeast(200L)
        assertThat(out.telemetry.requestedHostname).isEqualTo("www.youtube.com")
        assertThat(runner.activeProcessCount()).isEqualTo(0)
    }

    @Test
    fun `stdout beyond the bounded parse limit is a typed outcome rather than partial success`() = runBlocking {
        val runner = ManagedSubprocessRunner(Dispatchers.IO) {
            FakeProcess(stdoutText = "1234567890", waitMillis = 10L)
        }
        val out = runner.run(
            SubprocessSpec(
                correlationId = "output-limit",
                operationType = ExtractionOperationType.SEARCH,
                command = listOf("fixture"),
                maxStdoutBytes = 5,
                budget = SubprocessTimeoutBudget(500L, 500L, 500L, 1_000L),
            ),
        )
        assertThat(out).isInstanceOf(SubprocessOutcome.OutputLimitExceeded::class.java)
        assertThat(out.telemetry.stdoutTruncated).isTrue()
        assertThat(out.telemetry.stdoutComplete).isTrue()
    }

    @Test
    fun `waits for slow stdout drain after process exit before returning complete output`() = runBlocking {
        val payload = "{\"title\":\"slow-drain\"}"
        val process = object : Process() {
            private val done = CountDownLatch(1)
            private val bytes = payload.toByteArray(Charsets.UTF_8)
            private var offset = 0
            private val stdout = object : InputStream() {
                override fun read(): Int {
                    val one = ByteArray(1)
                    val count = read(one, 0, 1)
                    return if (count < 0) -1 else one[0].toInt() and 0xff
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    Thread.sleep(8L)
                    if (offset >= bytes.size) return -1
                    val count = minOf(2, len, bytes.size - offset)
                    System.arraycopy(bytes, offset, b, off, count)
                    offset += count
                    return count
                }
            }
            init { Thread { Thread.sleep(10L); done.countDown() }.apply { isDaemon = true }.start() }
            override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
            override fun getInputStream(): InputStream = stdout
            override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
            override fun waitFor(): Int { done.await(); return 0 }
            override fun exitValue(): Int = if (done.count == 0L) 0 else throw IllegalThreadStateException()
            override fun destroy() { done.countDown() }
            override fun isAlive(): Boolean = done.count > 0L
        }
        val runner = ManagedSubprocessRunner(Dispatchers.IO) { process }
        val out = runner.run(
            SubprocessSpec(
                "slow-drain", ExtractionOperationType.INSPECT_URL, listOf("fixture"),
                budget = SubprocessTimeoutBudget(500L, 1_000L, 1_000L, 2_000L,
                    SubprocessInactivityPolicy.OVERALL_DEADLINE_ONLY),
            ),
        )
        assertThat(out).isInstanceOf(SubprocessOutcome.Completed::class.java)
        out as SubprocessOutcome.Completed
        assertThat(out.stdout).isEqualTo(payload)
        assertThat(out.telemetry.stdoutComplete).isTrue()
        assertThat(out.telemetry.executionDurationMs).isAtLeast(30L)
    }

    @Test
    fun `watchdog does not report timeout after a process has already exited`() = runBlocking {
        val runner = ManagedSubprocessRunner(Dispatchers.IO) { FakeProcess(waitMillis = 60L) }
        val out = runner.run(
            SubprocessSpec(
                "exit-race", ExtractionOperationType.INSPECT_URL, listOf("fixture"),
                budget = SubprocessTimeoutBudget(500L, 20L, 30L, 1_000L,
                    SubprocessInactivityPolicy.OUTPUT_ACTIVITY),
            ),
        )
        assertThat(out).isInstanceOf(SubprocessOutcome.Completed::class.java)
    }

    @Test
    fun `cancelling one operation key does not terminate an independent operation`() = runBlocking {
        val started = CountDownLatch(2)
        val handles = Collections.synchronizedMap(mutableMapOf<String, FakeProcess>())
        val runner = ManagedSubprocessRunner(Dispatchers.IO) { spec ->
            FakeProcess(waitMillis = 0L).also {
                handles[spec.operationKey!!] = it
                started.countDown()
            }
        }
        val playback = async {
            runner.run(SubprocessSpec("play", ExtractionOperationType.RESOLVE_STREAM, listOf("fixture"), operationKey = "play"))
        }
        val download = async {
            runner.run(SubprocessSpec("download", ExtractionOperationType.DOWNLOAD, listOf("fixture"), operationKey = "download"))
        }
        withTimeout(10_000L) {
            while (started.count > 0L) delay(5L)
        }
        withTimeout(2_000L) {
            while (runner.activeProcessCount() < 2) delay(5L)
        }
        check(runner.cancelByOperationKey("play", "test_cancel")) {
            "Registered playback operation key must find its independent subprocess"
        }
        val playOut = playback.await()
        assertThat(playOut).isInstanceOf(SubprocessOutcome.Cancelled::class.java)
        val downloadProcess = handles["download"]!!
        assertThat(downloadProcess.destroyCount()).isEqualTo(0)
        downloadProcess.completeNormally()
        assertThat(download.await()).isInstanceOf(SubprocessOutcome.Completed::class.java)
        assertThat(runner.activeProcessCount()).isEqualTo(0)
    }

    @Test
    fun `sanitizeForLogs redacts signed query tokens without corrupting host info`() {
        val raw = "Failed fetching https://cdn.example.com/audio.m4a?expire=12345&token=secret99&sig=abc123"
        val clean = ManagedSubprocessRunner.sanitizeForLogs(raw)
        assertThat(clean).contains("https://cdn.example.com/audio.m4a")
        assertThat(clean).doesNotContain("secret99")
        assertThat(clean).doesNotContain("abc123")
        assertThat(clean).contains("?***")
        val secrets = ManagedSubprocessRunner.sanitizeForLogs("Authorization: Bearer private-token /data/user/0/dev.app/private")
        assertThat(secrets).doesNotContain("private-token")
        assertThat(secrets).doesNotContain("/data/user/0")
        assertThat(secrets).contains("<private-path>")
    }
}

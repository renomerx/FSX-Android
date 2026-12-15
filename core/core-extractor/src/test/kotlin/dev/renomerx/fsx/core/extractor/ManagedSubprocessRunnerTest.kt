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
import kotlinx.coroutines.launch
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
            Thread {
                if (!throwInterruptedIoOnDestroy && waitMillis > 0L) {
                    latch.await(waitMillis, TimeUnit.MILLISECONDS)
                }
                if (!throwInterruptedIoOnDestroy) {
                    latch.countDown()
                }
            }.apply { isDaemon = true }.start()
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
    fun `sanitizeForLogs redacts signed query tokens without corrupting host info`() {
        val raw = "Failed fetching https://cdn.example.com/audio.m4a?expire=12345&token=secret99&sig=abc123"
        val clean = ManagedSubprocessRunner.sanitizeForLogs(raw)
        assertThat(clean).contains("https://cdn.example.com/audio.m4a")
        assertThat(clean).doesNotContain("secret99")
        assertThat(clean).doesNotContain("abc123")
        assertThat(clean).contains("?***")
    }
}

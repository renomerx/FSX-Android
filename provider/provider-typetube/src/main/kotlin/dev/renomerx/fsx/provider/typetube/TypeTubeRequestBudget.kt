/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.provider.typetube

import android.content.Context
import android.util.AtomicFile
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

internal data class TypeTubeBudgetState(
    val utcDay: Long? = null,
    val dailyUsed: Int = 0,
    val requestTimesMs: List<Long> = emptyList(),
    val lastObservedAtMs: Long? = null,
    val blockedUntilMs: Long? = null,
    val serverLimitPerMinute: Int? = null,
    val serverRemaining: Int? = null,
    val serverResetAtMs: Long? = null,
)

internal interface TypeTubeBudgetStore {
    suspend fun load(): TypeTubeBudgetState?
    suspend fun save(state: TypeTubeBudgetState)
}

internal sealed interface TypeTubeBudgetDecision {
    data class Allowed(val snapshot: TypeTubeBudgetSnapshot) : TypeTubeBudgetDecision
    data class Rejected(
        val kind: TypeTubeFailureKind,
        val retryAfterSeconds: Long? = null,
        val snapshot: TypeTubeBudgetSnapshot,
    ) : TypeTubeBudgetDecision
}

/**
 * A persisted, per-install conservative request guard. It never retries a request and
 * never raises the SDK-observed limit above FSX's 20/minute and 750/UTC-day ceilings.
 */
@Singleton
class TypeTubeRequestBudget private constructor(
    private val store: TypeTubeBudgetStore,
    private val clock: () -> Long,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        store = FileTypeTubeBudgetStore(context),
        clock = System::currentTimeMillis,
    )

    private val mutex = Mutex()

    internal suspend fun reserveRequest(): TypeTubeBudgetDecision = mutex.withLock {
        val now = clock()
        var state = withContext(Dispatchers.IO) { store.load() } ?: TypeTubeBudgetState()
        val lastObserved = state.lastObservedAtMs
        if (lastObserved != null && now < lastObserved) {
            return@withLock TypeTubeBudgetDecision.Rejected(
                kind = TypeTubeFailureKind.CLOCK_ROLLBACK,
                retryAfterSeconds = ((lastObserved - now + 999L) / 1_000L).coerceAtLeast(1L),
                snapshot = state.toSnapshot(now),
            )
        }

        val today = Math.floorDiv(now, MILLIS_PER_UTC_DAY)
        if (state.utcDay != null && today < state.utcDay) {
            return@withLock TypeTubeBudgetDecision.Rejected(
                kind = TypeTubeFailureKind.CLOCK_ROLLBACK,
                retryAfterSeconds = null,
                snapshot = state.toSnapshot(now),
            )
        }
        if (state.utcDay == null || today > state.utcDay) {
            state = state.copy(utcDay = today, dailyUsed = 0)
        }

        val recent = state.requestTimesMs.filter { it > now - WINDOW_MS }
        val resetAt = state.serverResetAtMs
        if (resetAt != null && now >= resetAt && state.serverRemaining == 0) {
            state = state.copy(serverRemaining = null, serverResetAtMs = null)
        }

        val snapshot = state.copy(requestTimesMs = recent).toSnapshot(now)
        val blockedUntil = state.blockedUntilMs
        if (blockedUntil != null && now < blockedUntil) {
            return@withLock TypeTubeBudgetDecision.Rejected(
                kind = TypeTubeFailureKind.RATE_LIMITED,
                retryAfterSeconds = secondsUntil(blockedUntil, now),
                snapshot = snapshot,
            )
        }
        if (state.dailyUsed >= DEFAULT_REQUESTS_PER_DAY) {
            return@withLock TypeTubeBudgetDecision.Rejected(
                kind = TypeTubeFailureKind.DAILY_QUOTA_EXHAUSTED,
                retryAfterSeconds = secondsUntilNextUtcDay(now),
                snapshot = snapshot,
            )
        }

        val effectiveMinuteLimit = minOf(
            DEFAULT_REQUESTS_PER_MINUTE,
            state.serverLimitPerMinute?.coerceAtLeast(1) ?: DEFAULT_REQUESTS_PER_MINUTE,
        )
        if (recent.size >= effectiveMinuteLimit || state.serverRemaining == 0) {
            val localResetAt = recent.minOrNull()?.let { safeAdd(it, WINDOW_MS) }
            val serverReset = state.serverResetAtMs
            val retryAt = when {
                state.serverRemaining == 0 && serverReset != null -> maxOf(localResetAt ?: 0L, serverReset)
                state.serverRemaining == 0 -> maxOf(localResetAt ?: 0L, safeAdd(now, WINDOW_MS))
                else -> localResetAt ?: safeAdd(now, WINDOW_MS)
            }
            return@withLock TypeTubeBudgetDecision.Rejected(
                kind = TypeTubeFailureKind.RATE_LIMITED,
                retryAfterSeconds = secondsUntil(retryAt, now),
                snapshot = snapshot,
            )
        }

        val reserved = state.copy(
            dailyUsed = state.dailyUsed + 1,
            requestTimesMs = (recent + now).takeLast(DEFAULT_REQUESTS_PER_MINUTE + 1),
            lastObservedAtMs = now,
            blockedUntilMs = null,
            serverRemaining = state.serverRemaining?.let { (it - 1).coerceAtLeast(0) },
        )
        withContext(Dispatchers.IO) { store.save(reserved) }
        TypeTubeBudgetDecision.Allowed(reserved.toSnapshot(now))
    }

    /** Update minute-window hints after a response; values above local caps are ignored. */
    suspend fun recordRateLimit(snapshot: TypeTubeRateLimitSnapshot, statusCode: Int) = mutex.withLock {
        val now = clock()
        var state = withContext(Dispatchers.IO) { store.load() } ?: TypeTubeBudgetState()
        if (state.lastObservedAtMs != null && now < state.lastObservedAtMs) return@withLock
        val resetAt = snapshot.resetAfterSeconds
            ?.coerceIn(0L, MAX_SERVER_DELAY_SECONDS)
            ?.let { safeAdd(now, safeMultiply(it, 1_000L)) }
        val retryAt = snapshot.retryAfterSeconds
            ?.coerceIn(0L, MAX_SERVER_DELAY_SECONDS)
            ?.let { safeAdd(now, safeMultiply(it, 1_000L)) }
        val conservative429At = if (statusCode == 429 && retryAt == null) safeAdd(now, WINDOW_MS) else null
        val blockedUntil = listOfNotNull(state.blockedUntilMs, retryAt, conservative429At).maxOrNull()
        val serverRemaining = snapshot.remainingThisMinute?.coerceIn(0, DEFAULT_REQUESTS_PER_MINUTE)
        state = state.copy(
            serverLimitPerMinute = snapshot.limitPerMinute?.takeIf { it > 0 }?.coerceAtMost(DEFAULT_REQUESTS_PER_MINUTE)
                ?: state.serverLimitPerMinute,
            serverRemaining = serverRemaining ?: state.serverRemaining,
            serverResetAtMs = if (serverRemaining == 0 && resetAt != null) resetAt else state.serverResetAtMs,
            blockedUntilMs = blockedUntil,
            lastObservedAtMs = maxOf(state.lastObservedAtMs ?: now, now),
        )
        withContext(Dispatchers.IO) { store.save(state) }
    }

    suspend fun snapshot(): TypeTubeBudgetSnapshot = mutex.withLock {
        val now = clock()
        val state = withContext(Dispatchers.IO) { store.load() } ?: TypeTubeBudgetState()
        state.toSnapshot(now)
    }

    private fun TypeTubeBudgetState.toSnapshot(now: Long): TypeTubeBudgetSnapshot {
        val recent = requestTimesMs.count { it > now - WINDOW_MS }
        val effectiveLimit = minOf(
            DEFAULT_REQUESTS_PER_MINUTE,
            serverLimitPerMinute?.coerceAtLeast(1) ?: DEFAULT_REQUESTS_PER_MINUTE,
        )
        val minuteRemaining = minOf(
            (effectiveLimit - recent).coerceAtLeast(0),
            serverRemaining ?: effectiveLimit,
        )
        val localReset = requestTimesMs.filter { it > now - WINDOW_MS }.minOrNull()?.let {
            secondsUntil(safeAdd(it, WINDOW_MS), now)
        }
        val serverReset = serverResetAtMs?.let { secondsUntil(it, now) }
        val reset = listOfNotNull(localReset, serverReset, blockedUntilMs?.let { secondsUntil(it, now) })
            .maxOrNull()
        return TypeTubeBudgetSnapshot(
            minuteLimit = effectiveLimit,
            minuteRemaining = minuteRemaining,
            minuteResetAfterSeconds = reset,
            dailyLimit = DEFAULT_REQUESTS_PER_DAY,
            dailyRemaining = (DEFAULT_REQUESTS_PER_DAY - dailyUsed).coerceAtLeast(0),
            serverDailyRemaining = null,
        )
    }

    companion object {
        const val DEFAULT_REQUESTS_PER_MINUTE = 20
        const val DEFAULT_REQUESTS_PER_DAY = 750
        const val MAX_SERVER_DELAY_SECONDS = 604_800L // One week; keeps provider cooldown arithmetic bounded.
        private const val WINDOW_MS = 60_000L
        private const val MILLIS_PER_UTC_DAY = 86_400_000L

        internal fun inMemoryForTest(
            clock: () -> Long,
            store: TypeTubeBudgetStore = MemoryTypeTubeBudgetStore(),
        ): TypeTubeRequestBudget = TypeTubeRequestBudget(store, clock)

        private fun secondsUntil(targetMs: Long, nowMs: Long): Long =
            ((targetMs - nowMs + 999L) / 1_000L).coerceAtLeast(1L)

        private fun secondsUntilNextUtcDay(nowMs: Long): Long {
            val day = Math.floorDiv(nowMs, MILLIS_PER_UTC_DAY)
            val nextDay = safeMultiply(day + 1, MILLIS_PER_UTC_DAY)
            return secondsUntil(nextDay, nowMs)
        }

        private fun safeAdd(left: Long, right: Long): Long =
            if (right > 0L && left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right

        private fun safeMultiply(left: Long, right: Long): Long =
            try { Math.multiplyExact(left, right) } catch (_: ArithmeticException) { Long.MAX_VALUE }
    }
}

internal class MemoryTypeTubeBudgetStore : TypeTubeBudgetStore {
    private var state: TypeTubeBudgetState? = null
    override suspend fun load(): TypeTubeBudgetState? = state
    override suspend fun save(state: TypeTubeBudgetState) { this.state = state }
}

private class FileTypeTubeBudgetStore(context: Context) : TypeTubeBudgetStore {
    private val atomicFile = AtomicFile(
        File(File(context.noBackupFilesDir, DIRECTORY_NAME), STATE_FILE_NAME),
    )

    override suspend fun load(): TypeTubeBudgetState? {
        val baseFile = atomicFile.baseFile
        if (!baseFile.exists() && !File(baseFile.path + ".bak").exists()) return null
        return try {
            val bytes = atomicFile.openRead().use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(512)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > MAX_STATE_BYTES) throw IOException("Budget state too large")
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            decode(bytes)
        } catch (e: Exception) {
            throw IllegalStateException("TypeTube local request-budget state is unreadable.", e)
        }
    }

    override suspend fun save(state: TypeTubeBudgetState) {
        val file = atomicFile.baseFile
        val parent = file.parentFile ?: throw IllegalStateException("Budget directory is unavailable.")
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IllegalStateException("Budget directory is unavailable.")
        }
        val bytes = encode(state)
        var stream: FileOutputStream? = null
        try {
            stream = atomicFile.startWrite()
            val output = BufferedOutputStream(stream)
            output.write(bytes)
            output.flush()
            stream.fd.sync()
            atomicFile.finishWrite(stream)
        } catch (e: Exception) {
            stream?.let(atomicFile::failWrite)
            throw IllegalStateException("TypeTube local request-budget state could not be saved.", e)
        }
    }

    private fun encode(state: TypeTubeBudgetState): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(BufferedOutputStream(bytes)).use { output ->
            output.writeInt(MAGIC)
            output.writeByte(VERSION)
            output.writeLong(state.utcDay ?: NULL_LONG)
            output.writeInt(state.dailyUsed)
            output.writeLong(state.lastObservedAtMs ?: NULL_LONG)
            output.writeLong(state.blockedUntilMs ?: NULL_LONG)
            output.writeInt(state.serverLimitPerMinute ?: NULL_INT)
            output.writeInt(state.serverRemaining ?: NULL_INT)
            output.writeLong(state.serverResetAtMs ?: NULL_LONG)
            output.writeInt(state.requestTimesMs.size)
            state.requestTimesMs.forEach(output::writeLong)
        }
        return bytes.toByteArray()
    }

    private fun decode(bytes: ByteArray): TypeTubeBudgetState = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
        require(input.readInt() == MAGIC) { "Invalid budget state magic." }
        require(input.readUnsignedByte() == VERSION) { "Unsupported budget state version." }
        val utcDay = input.readLong().takeUnless { it == NULL_LONG }
        val dailyUsed = input.readInt().also { require(it in 0..TypeTubeRequestBudget.DEFAULT_REQUESTS_PER_DAY) }
        val lastObserved = input.readLong().takeUnless { it == NULL_LONG }
        val blockedUntil = input.readLong().takeUnless { it == NULL_LONG }
        val serverLimit = input.readInt().takeUnless { it == NULL_INT }
        val serverRemaining = input.readInt().takeUnless { it == NULL_INT }
        val serverResetAt = input.readLong().takeUnless { it == NULL_LONG }
        val count = input.readInt().also { require(it in 0..TypeTubeRequestBudget.DEFAULT_REQUESTS_PER_MINUTE + 1) }
        val timestamps = List(count) { input.readLong() }
        require(input.available() == 0) { "Trailing budget state bytes." }
        require(serverLimit == null || serverLimit in 1..TypeTubeRequestBudget.DEFAULT_REQUESTS_PER_MINUTE)
        require(serverRemaining == null || serverRemaining >= 0)
        TypeTubeBudgetState(
            utcDay = utcDay,
            dailyUsed = dailyUsed,
            requestTimesMs = timestamps,
            lastObservedAtMs = lastObserved,
            blockedUntilMs = blockedUntil,
            serverLimitPerMinute = serverLimit,
            serverRemaining = serverRemaining,
            serverResetAtMs = serverResetAt,
        )
    }

    private companion object {
        const val MAGIC = 0x46535442 // "FSTB"
        const val VERSION = 1
        const val DIRECTORY_NAME = "typetube"
        const val STATE_FILE_NAME = "request-budget.v1"
        const val MAX_STATE_BYTES = 2_048
        const val NULL_LONG = Long.MIN_VALUE
        const val NULL_INT = Int.MIN_VALUE
    }
}

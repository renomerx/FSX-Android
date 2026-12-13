/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.scanner.download

import dev.renomerx.fsx.core.common.result.ErrorCode

enum class DownloadJobState {
    QUEUED,
    RESOLVING_TRACK,
    RESOLVING_SOURCE,
    FETCHING_METADATA,
    DOWNLOADING,
    PAUSED,
    VERIFYING_AUDIO,
    PROCESSING_METADATA,
    SAVING,
    IMPORTING,
    COMPLETED,
    FAILED,
    CANCELLED;

    val isTerminal: Boolean get() = this == COMPLETED || this == FAILED || this == CANCELLED
    val isActive: Boolean get() = !isTerminal
    val isRunning: Boolean
        get() = this != QUEUED && this != PAUSED && !isTerminal

    val displayLabel: String
        get() = when (this) {
            QUEUED -> "Queued"
            RESOLVING_TRACK -> "Resolving track"
            RESOLVING_SOURCE -> "Resolving audio source"
            FETCHING_METADATA -> "Fetching metadata"
            DOWNLOADING -> "Downloading"
            PAUSED -> "Paused"
            VERIFYING_AUDIO -> "Verifying audio"
            PROCESSING_METADATA -> "Embedding metadata"
            SAVING -> "Saving to Music/FSX"
            IMPORTING -> "Indexing into library"
            COMPLETED -> "Completed"
            FAILED -> "Failed"
            CANCELLED -> "Cancelled"
        }

    companion object {
        // Legacy aliases preserved for backward compatibility with existing tests & DB rows
        val RESOLVING: DownloadJobState get() = RESOLVING_SOURCE
        val VERIFYING: DownloadJobState get() = VERIFYING_AUDIO

        fun fromRaw(raw: String): DownloadJobState = when (raw.uppercase()) {
            "QUEUED" -> QUEUED
            "RESOLVING_TRACK" -> RESOLVING_TRACK
            "RESOLVING", "RESOLVING_SOURCE" -> RESOLVING_SOURCE
            "FETCHING_METADATA" -> FETCHING_METADATA
            "DOWNLOADING" -> DOWNLOADING
            "PAUSED" -> PAUSED
            "VERIFYING", "VERIFYING_AUDIO" -> VERIFYING_AUDIO
            "PROCESSING", "PROCESSING_METADATA" -> PROCESSING_METADATA
            "SAVING" -> SAVING
            "IMPORTING" -> IMPORTING
            "COMPLETED", "DONE" -> COMPLETED
            "FAILED" -> FAILED
            "CANCELLED" -> CANCELLED
            else -> FAILED
        }
    }
}

data class TransferMetrics(
    val progress: Float,
    val speedBytesPerSec: Long,
    val etaSeconds: Int?,
)

/**
 * Pure domain state machine and progress/retry/range-resume rules for persistent downloads.
 */
object DownloadStateMachine {

    const val MAX_RETRY_ATTEMPTS = 3

    fun canTransition(from: DownloadJobState, to: DownloadJobState): Boolean {
        if (from == to) return true
        return when (from) {
            DownloadJobState.QUEUED -> to in setOf(
                DownloadJobState.RESOLVING_TRACK,
                DownloadJobState.RESOLVING_SOURCE,
                DownloadJobState.FETCHING_METADATA,
                DownloadJobState.DOWNLOADING,
                DownloadJobState.PAUSED,
                DownloadJobState.CANCELLED,
                DownloadJobState.FAILED,
            )
            DownloadJobState.RESOLVING_TRACK -> to in setOf(
                DownloadJobState.RESOLVING_SOURCE,
                DownloadJobState.FETCHING_METADATA,
                DownloadJobState.QUEUED,
                DownloadJobState.FAILED,
                DownloadJobState.CANCELLED,
            )
            DownloadJobState.RESOLVING_SOURCE -> to in setOf(
                DownloadJobState.FETCHING_METADATA,
                DownloadJobState.DOWNLOADING,
                DownloadJobState.VERIFYING_AUDIO,
                DownloadJobState.QUEUED,
                DownloadJobState.FAILED,
                DownloadJobState.CANCELLED,
            )
            DownloadJobState.FETCHING_METADATA -> to in setOf(
                DownloadJobState.DOWNLOADING,
                DownloadJobState.VERIFYING_AUDIO,
                DownloadJobState.PROCESSING_METADATA,
                DownloadJobState.QUEUED,
                DownloadJobState.FAILED,
                DownloadJobState.CANCELLED,
            )
            DownloadJobState.DOWNLOADING -> to in setOf(
                DownloadJobState.VERIFYING_AUDIO,
                DownloadJobState.PAUSED,
                DownloadJobState.QUEUED,
                DownloadJobState.FAILED,
                DownloadJobState.CANCELLED,
            )
            DownloadJobState.PAUSED -> to in setOf(
                DownloadJobState.QUEUED,
                DownloadJobState.RESOLVING_SOURCE,
                DownloadJobState.DOWNLOADING,
                DownloadJobState.CANCELLED,
                DownloadJobState.FAILED,
            )
            DownloadJobState.VERIFYING_AUDIO -> to in setOf(
                DownloadJobState.PROCESSING_METADATA,
                DownloadJobState.SAVING,
                DownloadJobState.IMPORTING,
                DownloadJobState.FAILED,
                DownloadJobState.CANCELLED,
            )
            DownloadJobState.PROCESSING_METADATA -> to in setOf(
                DownloadJobState.SAVING,
                DownloadJobState.IMPORTING,
                DownloadJobState.FAILED,
                DownloadJobState.CANCELLED,
            )
            DownloadJobState.SAVING -> to in setOf(
                DownloadJobState.IMPORTING,
                DownloadJobState.COMPLETED,
                DownloadJobState.FAILED,
                DownloadJobState.CANCELLED,
            )
            DownloadJobState.IMPORTING -> to in setOf(
                DownloadJobState.COMPLETED,
                DownloadJobState.FAILED,
                DownloadJobState.CANCELLED,
            )
            DownloadJobState.FAILED -> to == DownloadJobState.QUEUED
            DownloadJobState.COMPLETED, DownloadJobState.CANCELLED -> false
        }
    }

    fun shouldRetry(errorCode: ErrorCode, currentAttemptCount: Int): Boolean =
        errorCode.isRetryable && currentAttemptCount < MAX_RETRY_ATTEMPTS

    fun computeMetrics(
        bytesDownloaded: Long,
        totalBytes: Long,
        elapsedMs: Long,
        previousSmoothedSpeedBps: Long = 0L,
    ): TransferMetrics {
        val safeElapsedMs = elapsedMs.coerceAtLeast(1L)
        val instantBps = (bytesDownloaded * 1000L) / safeElapsedMs
        val smoothedBps = if (previousSmoothedSpeedBps > 0L && instantBps > 0L) {
            ((previousSmoothedSpeedBps * 7L) + (instantBps * 3L)) / 10L
        } else {
            instantBps
        }
        val progress = if (totalBytes > 0L) {
            (bytesDownloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        val eta = if (totalBytes > bytesDownloaded && smoothedBps > 0L) {
            val remainingBytes = totalBytes - bytesDownloaded
            ((remainingBytes + smoothedBps - 1L) / smoothedBps).toInt().coerceAtLeast(1)
        } else {
            null
        }
        return TransferMetrics(
            progress = progress,
            speedBytesPerSec = smoothedBps,
            etaSeconds = eta,
        )
    }

    fun canResumeDownload(
        existingTempBytes: Long,
        acceptRangesHeader: String?,
        previousEtag: String?,
        currentEtag: String?,
        contentRangeHeader: String? = null,
    ): Boolean {
        if (existingTempBytes <= 0L) return false
        val acceptsBytes = acceptRangesHeader?.contains("bytes", ignoreCase = true) == true ||
            contentRangeHeader?.startsWith("bytes ", ignoreCase = true) == true
        if (!acceptsBytes) return false
        if (previousEtag.isNullOrBlank() || currentEtag.isNullOrBlank()) return false
        if (previousEtag.startsWith("W/") || currentEtag.startsWith("W/")) return false
        if (previousEtag != currentEtag) return false

        if (!contentRangeHeader.isNullOrBlank()) {
            // Must confirm server actually starts at existingTempBytes: "bytes <offset>-<end>/<total>"
            val match = Regex("^bytes\\s+(\\d+)-", RegexOption.IGNORE_CASE).find(contentRangeHeader.trim())
            val startOffset = match?.groupValues?.getOrNull(1)?.toLongOrNull() ?: return false
            if (startOffset != existingTempBytes) return false
        }
        return true
    }
}

/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.scanner.download

import dev.renomerx.fsx.core.common.result.ErrorCode

enum class DownloadJobState {
    QUEUED,
    IDENTIFYING_TRACK,
    FETCHING_METADATA,
    MATCHING_RECORDING,
    RESOLVING_AUDIO,
    DOWNLOADING,
    PAUSED,
    VERIFYING_AUDIO,
    PROCESSING_AUDIO,
    EMBEDDING_METADATA,
    SAVING_TO_STORAGE,
    SYNCHRONIZING_LIBRARY,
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
            IDENTIFYING_TRACK -> "Identifying track"
            FETCHING_METADATA -> "Fetching metadata"
            MATCHING_RECORDING -> "Matching recording"
            RESOLVING_AUDIO -> "Resolving audio"
            DOWNLOADING -> "Downloading"
            PAUSED -> "Paused"
            VERIFYING_AUDIO -> "Verifying audio"
            PROCESSING_AUDIO -> "Processing audio"
            EMBEDDING_METADATA -> "Embedding metadata"
            SAVING_TO_STORAGE -> "Saving to Music/FSX"
            SYNCHRONIZING_LIBRARY -> "Syncing library"
            COMPLETED -> "Completed"
            FAILED -> "Failed"
            CANCELLED -> "Cancelled"
        }

    companion object {
        // Legacy aliases preserved for compatibility with existing tests and Phase 0/1A DB rows
        val RESOLVING: DownloadJobState get() = RESOLVING_AUDIO
        val RESOLVING_TRACK: DownloadJobState get() = IDENTIFYING_TRACK
        val RESOLVING_SOURCE: DownloadJobState get() = RESOLVING_AUDIO
        val VERIFYING: DownloadJobState get() = VERIFYING_AUDIO
        val PROCESSING_METADATA: DownloadJobState get() = EMBEDDING_METADATA
        val SAVING: DownloadJobState get() = SAVING_TO_STORAGE
        val IMPORTING: DownloadJobState get() = SYNCHRONIZING_LIBRARY

        fun fromRaw(raw: String): DownloadJobState = when (raw.uppercase()) {
            "QUEUED" -> QUEUED
            "IDENTIFYING_TRACK", "RESOLVING_TRACK" -> IDENTIFYING_TRACK
            "FETCHING_METADATA" -> FETCHING_METADATA
            "MATCHING_RECORDING" -> MATCHING_RECORDING
            "RESOLVING", "RESOLVING_SOURCE", "RESOLVING_AUDIO" -> RESOLVING_AUDIO
            "DOWNLOADING" -> DOWNLOADING
            "PAUSED" -> PAUSED
            "VERIFYING", "VERIFYING_AUDIO" -> VERIFYING_AUDIO
            "PROCESSING_AUDIO" -> PROCESSING_AUDIO
            "PROCESSING", "PROCESSING_METADATA", "EMBEDDING_METADATA" -> EMBEDDING_METADATA
            "SAVING", "SAVING_TO_STORAGE" -> SAVING_TO_STORAGE
            "IMPORTING", "SYNCHRONIZING_LIBRARY" -> SYNCHRONIZING_LIBRARY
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
                DownloadJobState.IDENTIFYING_TRACK,
                DownloadJobState.FETCHING_METADATA,
                DownloadJobState.MATCHING_RECORDING,
                DownloadJobState.RESOLVING_AUDIO,
                DownloadJobState.DOWNLOADING,
                DownloadJobState.PAUSED,
                DownloadJobState.CANCELLED,
                DownloadJobState.FAILED,
            )
            DownloadJobState.IDENTIFYING_TRACK -> to in setOf(
                DownloadJobState.FETCHING_METADATA,
                DownloadJobState.MATCHING_RECORDING,
                DownloadJobState.RESOLVING_AUDIO,
                DownloadJobState.QUEUED,
                DownloadJobState.FAILED,
                DownloadJobState.CANCELLED,
            )
            DownloadJobState.FETCHING_METADATA -> to in setOf(
                DownloadJobState.MATCHING_RECORDING,
                DownloadJobState.RESOLVING_AUDIO,
                DownloadJobState.DOWNLOADING,
                DownloadJobState.VERIFYING_AUDIO,
                DownloadJobState.PROCESSING_AUDIO,
                DownloadJobState.EMBEDDING_METADATA,
                DownloadJobState.QUEUED,
                DownloadJobState.FAILED,
                DownloadJobState.CANCELLED,
            )
            DownloadJobState.MATCHING_RECORDING -> to in setOf(
                DownloadJobState.RESOLVING_AUDIO,
                DownloadJobState.DOWNLOADING,
                DownloadJobState.QUEUED,
                DownloadJobState.FAILED,
                DownloadJobState.CANCELLED,
            )
            DownloadJobState.RESOLVING_AUDIO -> to in setOf(
                DownloadJobState.FETCHING_METADATA,
                DownloadJobState.DOWNLOADING,
                DownloadJobState.VERIFYING_AUDIO,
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
                DownloadJobState.RESOLVING_AUDIO,
                DownloadJobState.DOWNLOADING,
                DownloadJobState.CANCELLED,
                DownloadJobState.FAILED,
            )
            DownloadJobState.VERIFYING_AUDIO -> to in setOf(
                DownloadJobState.PROCESSING_AUDIO,
                DownloadJobState.EMBEDDING_METADATA,
                DownloadJobState.SAVING_TO_STORAGE,
                DownloadJobState.SYNCHRONIZING_LIBRARY,
                DownloadJobState.FAILED,
                DownloadJobState.CANCELLED,
            )
            DownloadJobState.PROCESSING_AUDIO -> to in setOf(
                DownloadJobState.EMBEDDING_METADATA,
                DownloadJobState.SAVING_TO_STORAGE,
                DownloadJobState.SYNCHRONIZING_LIBRARY,
                DownloadJobState.FAILED,
                DownloadJobState.CANCELLED,
            )
            DownloadJobState.EMBEDDING_METADATA -> to in setOf(
                DownloadJobState.SAVING_TO_STORAGE,
                DownloadJobState.SYNCHRONIZING_LIBRARY,
                DownloadJobState.FAILED,
                DownloadJobState.CANCELLED,
            )
            DownloadJobState.SAVING_TO_STORAGE -> to in setOf(
                DownloadJobState.SYNCHRONIZING_LIBRARY,
                DownloadJobState.COMPLETED,
                DownloadJobState.FAILED,
                DownloadJobState.CANCELLED,
            )
            DownloadJobState.SYNCHRONIZING_LIBRARY -> to in setOf(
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
            val match = Regex("^bytes\\s+(\\d+)-", RegexOption.IGNORE_CASE).find(contentRangeHeader.trim())
            val startOffset = match?.groupValues?.getOrNull(1)?.toLongOrNull() ?: return false
            if (startOffset != existingTempBytes) return false
        }
        return true
    }
}

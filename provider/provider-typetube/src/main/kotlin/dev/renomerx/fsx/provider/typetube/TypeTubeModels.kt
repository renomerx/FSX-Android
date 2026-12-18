/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.provider.typetube

import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult

/** Routes exposed by TypeTube's v4 SDK REST transport; not independently live-verified. */
object TypeTubeApiRoutes {
    const val BASE_URL = "https://api.typetube.xyz"
    const val ACCOUNT_QUOTA = "/me/quota"
    const val YOUTUBE_MUSIC = "/youtube/music"
}

enum class TypeTubeFailureKind {
    INVALID_CREDENTIAL,
    UNAUTHORIZED,
    FORBIDDEN,
    RATE_LIMITED,
    DAILY_QUOTA_EXHAUSTED,
    CLOCK_ROLLBACK,
    REDIRECT_BLOCKED,
    INVALID_RESPONSE,
    NETWORK,
    TIMEOUT,
    NOT_FOUND,
    SERVER,
    INVALID_SOURCE_URL,
    FEATURE_DISABLED,
    UNSUPPORTED_OPERATION,
}

data class TypeTubeApiFailure(
    val kind: TypeTubeFailureKind,
    val code: String,
    val httpStatus: Int? = null,
    val message: String,
    val retryAfterSeconds: Long? = null,
) {
    fun toFsxError(): FsxResult.Error = FsxResult.Error(
        message = message,
        code = when (kind) {
            TypeTubeFailureKind.INVALID_CREDENTIAL,
            TypeTubeFailureKind.UNAUTHORIZED,
            TypeTubeFailureKind.FORBIDDEN -> ErrorCode.UNAUTHORIZED
            TypeTubeFailureKind.RATE_LIMITED,
            TypeTubeFailureKind.DAILY_QUOTA_EXHAUSTED -> ErrorCode.RATE_LIMITED
            TypeTubeFailureKind.INVALID_RESPONSE -> ErrorCode.PARSE_ERROR
            TypeTubeFailureKind.NETWORK -> ErrorCode.NETWORK_ERROR
            TypeTubeFailureKind.TIMEOUT -> ErrorCode.TIMEOUT
            TypeTubeFailureKind.NOT_FOUND -> ErrorCode.FILE_NOT_FOUND
            TypeTubeFailureKind.INVALID_SOURCE_URL,
            TypeTubeFailureKind.REDIRECT_BLOCKED -> ErrorCode.INVALID_URL
            TypeTubeFailureKind.CLOCK_ROLLBACK,
            TypeTubeFailureKind.FEATURE_DISABLED,
            TypeTubeFailureKind.UNSUPPORTED_OPERATION,
            TypeTubeFailureKind.SERVER -> ErrorCode.PROVIDER_UNAVAILABLE
        },
        retryAfterSeconds = retryAfterSeconds,
    )
}

sealed interface TypeTubeApiResult<out T> {
    data class Success<T>(val value: T) : TypeTubeApiResult<T>
    data class Failure(val error: TypeTubeApiFailure) : TypeTubeApiResult<Nothing>
}

data class TypeTubeRateLimitSnapshot(
    /** Parsed from the TypeScript SDK's X-RateLimit-Limit header. */
    val limitPerMinute: Int? = null,
    val remainingThisMinute: Int? = null,
    /** Treated as a seconds-until-reset hint, matching the SDK's exposed semantics. */
    val resetAfterSeconds: Long? = null,
    val retryAfterSeconds: Long? = null,
)

data class TypeTubeQuotaWindow(
    val limit: Int? = null,
    val remaining: Int? = null,
    val resetAfterSeconds: Long? = null,
)

data class TypeTubeBudgetSnapshot(
    val minuteLimit: Int,
    val minuteRemaining: Int,
    val minuteResetAfterSeconds: Long?,
    val dailyLimit: Int,
    val dailyRemaining: Int,
    /** Opaque SDK `quota` and `quotaStatus` fields are deliberately not interpreted. */
    val serverDailyRemaining: Int? = null,
)

data class TypeTubeQuotaSnapshot(
    val tier: String? = null,
    val status: String? = null,
    val plan: String? = null,
    val scopes: List<String> = emptyList(),
    val rateLimit: TypeTubeRateLimitSnapshot = TypeTubeRateLimitSnapshot(),
    val localBudget: TypeTubeBudgetSnapshot? = null,
    /** Always true for a successful typed response; no unknown quota fields are copied. */
    val serverDailyQuotaDetailsUnmapped: Boolean = true,
)

data class TypeTubeAudioStream(
    val url: String,
    val mimeType: String,
    val qualityLabel: String? = null,
    val formatId: String? = null,
) {
    override fun toString(): String =
        "TypeTubeAudioStream(mimeType=$mimeType, qualityLabel=$qualityLabel, url=<redacted>)"
}

data class TypeTubeMusicItem(
    val id: String,
    val title: String,
    val platform: String,
    val artist: String? = null,
    val artists: List<String> = emptyList(),
    val album: String? = null,
    val uploader: String? = null,
    val thumbnailUrl: String? = null,
    val externalUrl: String? = null,
    /** The v4 SDK types duration without a unit; FSX does not reinterpret it as milliseconds. */
    val audioStreams: List<TypeTubeAudioStream> = emptyList(),
) {
    override fun toString(): String =
        "TypeTubeMusicItem(id=$id, title=$title, platform=$platform, audioStreamCount=${audioStreams.size}, urls=<redacted>)"
}

data class TypeTubePlaybackDiagnostics(
    val successfulCount: Int = 0,
    val failedCount: Int = 0,
    val lastOutcome: String? = null,
    val lastDetail: String? = null,
    val lastCheckedAtMs: Long? = null,
)

data class TypeTubeAccountUiState(
    val isConfigured: Boolean = false,
    val isValidating: Boolean = false,
    val connectionLabel: String = "Not configured",
    val message: String? = null,
    val tier: String? = null,
    val plan: String? = null,
    val accountStatus: String? = null,
    val scopes: List<String> = emptyList(),
    val minuteLimit: Int = TypeTubeRequestBudget.DEFAULT_REQUESTS_PER_MINUTE,
    val minuteRemaining: Int = TypeTubeRequestBudget.DEFAULT_REQUESTS_PER_MINUTE,
    val minuteResetAfterSeconds: Long? = null,
    val dailyLimit: Int = TypeTubeRequestBudget.DEFAULT_REQUESTS_PER_DAY,
    /** Client-side estimate only; it is not TypeTube's reported remaining quota. */
    val localDailyRemaining: Int = TypeTubeRequestBudget.DEFAULT_REQUESTS_PER_DAY,
    val playbackDiagnostics: TypeTubePlaybackDiagnostics = TypeTubePlaybackDiagnostics(),
)

/** Platform spellings exposed by the TypeTube v4 SDK's platform type/map. */
object TypeTubeSdkPlatforms {
    val ADVERTISED: List<String> = listOf(
        "YouTube",
        "YouTube Music",
        "Spotify",
        "Apple Music",
        "Deezer",
        "SoundCloud",
        "Tidal",
        "JioSaavn",
        "Gaana",
        "Audiomack",
        "Audius",
        "Hearthis",
        "Mixcloud",
        "X",
        "Pinterest",
        "MX Player",
        "Prime Video",
    )
}

/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.scanner.download

import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.provider.ExternalTrackIdentifier
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.provider.SpotifyLinkParser
import dev.renomerx.fsx.core.provider.TypeTubeSourceUrlPolicy

/** Build a safe title/artist lookup for refreshing queued TypeTube URLs after process death. */
internal fun typeTubeDownloadRefreshQuery(title: String, artist: String): String? {
    val cleanTitle = title.filterNot(Char::isISOControl).trim()
    val cleanArtist = artist.filterNot(Char::isISOControl).trim()
        .takeUnless { it.isBlank() || it.equals("Unknown Artist", ignoreCase = true) }
    if (cleanTitle.isBlank()) return null
    return (if (cleanArtist == null) cleanTitle else "$cleanTitle by $cleanArtist")
        .take(1_000)
        .takeIf(String::isNotBlank)
}

/** TypeTube downloads always use their returned direct URL; other extractor routing is unchanged. */
internal fun shouldUseExtractorForDownload(
    providerName: String,
    executionBackend: String?,
    sourceUrl: String,
): Boolean {
    if (ProviderType.fromStoredName(providerName) == ProviderType.TYPE_TUBE) return false
    return executionBackend == "YTDLP_EXTRACTOR" ||
        ProviderType.fromStoredName(providerName) == ProviderType.EXTRACTOR ||
        SpotifyLinkParser.parse(sourceUrl) is ExternalTrackIdentifier.SupportedMediaUrl
}

/** Apply the stricter public HTTPS policy to TypeTube URLs at queue, retry, and worker boundaries. */
internal fun validateDownloadUrlForProvider(
    providerName: String,
    rawUrl: String,
): FsxResult<Unit> {
    if (ProviderType.fromStoredName(providerName) == ProviderType.TYPE_TUBE) {
        return if (TypeTubeSourceUrlPolicy.validateHttpsPublic(rawUrl) != null) {
            FsxResult.Success(Unit)
        } else {
            FsxResult.Error(
                "TypeTube downloads require a direct public HTTPS URL on port 443.",
                code = ErrorCode.INVALID_URL,
            )
        }
    }
    return when (val checked = UrlSecurityValidator.validate(rawUrl)) {
        is FsxResult.Success -> FsxResult.Success(Unit)
        is FsxResult.Error -> checked
        is FsxResult.Loading -> FsxResult.Error("Invalid URL", code = ErrorCode.INVALID_URL)
    }
}

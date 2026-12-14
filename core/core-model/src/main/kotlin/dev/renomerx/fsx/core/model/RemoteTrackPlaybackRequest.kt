/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.model

data class RemoteTrackPlaybackRequest(
    val canonicalId: String,
    val title: String,
    val artist: String,
    val album: String? = null,
    val artworkUrl: String? = null,
    val durationMs: Long? = null,
    val directStreamUrl: String? = null,
    val extractorTargetUrl: String? = null,
    val preferredFormatId: String? = null,
    val mimeType: String? = null,
    val sourcePlatform: String? = null,
    val providerName: String = "EXTRACTOR",
    val sourceTrackId: String? = null,
    val isrc: String? = null,
)

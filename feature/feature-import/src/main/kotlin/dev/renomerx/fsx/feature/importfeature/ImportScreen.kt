/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.feature.importfeature

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import dev.renomerx.fsx.core.model.Song

@Composable
fun ImportScreen(
    onPlaySong: (Song) -> Unit = {},
    onPlayNext: (Song) -> Unit = {},
    onAddToQueue: (Song) -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onOpenDiscover: () -> Unit = {},
    onImportDirectUrl: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    DownloadsScreen(
        onPlaySong = onPlaySong,
        onPlayNext = onPlayNext,
        onAddToQueue = onAddToQueue,
        onOpenSettings = onOpenSettings,
        onOpenDiscover = onOpenDiscover,
        onImportDirectUrl = onImportDirectUrl,
        modifier = modifier,
    )
}

/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.feature.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.renomerx.fsx.core.model.Genre
import dev.renomerx.fsx.core.ui.theme.FsxColors

@Composable
fun GenresTab(
    genres: List<Genre>,
    isLoading: Boolean,
    onGenreClick: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    when {
        isLoading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = FsxColors.ControlActive)
        }
        genres.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("No genres found", color = FsxColors.TextSecondary)
        }
        else -> LazyColumn(modifier = modifier.fillMaxSize()) {
            items(genres, key = { it.id }) { genre ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onGenreClick(genre.name) }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text     = genre.name,
                        style    = MaterialTheme.typography.bodyMedium,
                        color    = FsxColors.TextPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text  = "${genre.songCount} songs",
                        style = MaterialTheme.typography.bodySmall,
                        color = FsxColors.TextSecondary,
                    )
                }
            }
        }
    }
}

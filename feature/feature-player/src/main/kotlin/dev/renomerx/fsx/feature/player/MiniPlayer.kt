/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * FSX Premium Mini Player — floating audio dock.
 * Features:
 *   - Glassmorphic card with artwork ambient background
 *   - Artwork thumbnail with guaranteed fallback
 *   - Reactive progress bar
 *   - Play/Pause + Next controls
 *   - Smooth slide-up entrance animation
 *   - Tap to expand full player
 */
package dev.renomerx.fsx.feature.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import dev.renomerx.fsx.core.ui.artwork.ArtworkUtils
import dev.renomerx.fsx.core.ui.theme.FsxColors

@Composable
fun MiniPlayer(
    uiState    : PlayerUiState,
    onExpand   : () -> Unit,
    onPlayPause: () -> Unit,
    onNext     : () -> Unit,
    modifier   : Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = uiState.currentSong != null,
        enter   = slideInVertically(
            initialOffsetY = { it },
            animationSpec  = spring(dampingRatio = Spring.DampingRatioMediumBouncy),
        ) + fadeIn(tween(300)),
        exit    = slideOutVertically(targetOffsetY = { it }) + fadeOut(tween(200)),
    ) {
        val song = uiState.currentSong ?: return@AnimatedVisibility

        val artworkUri = ArtworkUtils.resolveArtworkUri(song.artworkUri)

        Column(
            modifier = modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color.Transparent, FsxColors.NearBlack),
                    )
                )
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 6.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(FsxColors.ElevatedSurface.copy(alpha = 0.96f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication        = null,
                        onClick           = onExpand,
                    ),
            ) {
                Row(
                    modifier          = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // ── Artwork thumbnail ──────────────────────────
                    Box(
                        modifier = Modifier
                            .size(46.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(FsxColors.CardSurface),
                    ) {
                        AsyncImage(
                            model              = artworkUri,
                            contentDescription = song.title,
                            modifier           = Modifier
                                .size(46.dp)
                                .clip(RoundedCornerShape(10.dp)),
                            contentScale       = ContentScale.Crop,
                            error              = coil3.compose.rememberAsyncImagePainter(
                                model = ArtworkUtils.DEFAULT_ARTWORK_URI
                            ),
                            fallback           = coil3.compose.rememberAsyncImagePainter(
                                model = ArtworkUtils.DEFAULT_ARTWORK_URI
                            ),
                        )
                    }

                    Spacer(Modifier.width(10.dp))

                    // ── Song info ──────────────────────────────────
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text       = song.title,
                            style      = MaterialTheme.typography.bodyMedium.copy(
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color      = FsxColors.TextPrimary,
                            maxLines   = 1,
                            overflow   = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = when {
                                uiState.isResolvingOnline -> "Resolving online audio…"
                                uiState.isBuffering -> "Buffering stream • ${song.sourcePlatform ?: song.displayArtist}"
                                song.isRemoteStream -> "Online • ${song.displayArtist}"
                                else -> song.displayArtist
                            },
                            style    = MaterialTheme.typography.bodySmall,
                            color    = FsxColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    // ── Controls ───────────────────────────────────
                    if (uiState.isResolvingOnline || uiState.isBuffering) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.dp,
                            color = FsxColors.EmeraldAccent,
                        )
                    } else {
                        IconButton(onClick = onPlayPause) {
                            Icon(
                                imageVector        = if (uiState.isPlaying)
                                    Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                contentDescription = if (uiState.isPlaying) "Pause" else "Play",
                                tint               = FsxColors.ControlActive,
                                modifier           = Modifier.size(26.dp),
                            )
                        }
                    }
                    IconButton(onClick = onNext) {
                        Icon(
                            imageVector        = Icons.Filled.SkipNext,
                            contentDescription = "Next",
                            tint               = FsxColors.ControlActive,
                            modifier           = Modifier.size(26.dp),
                        )
                    }
                }

                // Progress bar at bottom
                val progress by animateFloatAsState(
                    targetValue   = uiState.progress,
                    animationSpec = tween(250),
                    label         = "miniPlayerProgress",
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                        .align(Alignment.BottomCenter)
                        .background(FsxColors.ProgressTrack),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(progress.coerceIn(0f, 1f))
                            .height(2.dp)
                            .background(FsxColors.ProgressActive),
                    )
                }
            }
        }
    }
}
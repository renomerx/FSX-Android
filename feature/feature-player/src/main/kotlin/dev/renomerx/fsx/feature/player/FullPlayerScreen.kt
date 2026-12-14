package dev.renomerx.fsx.feature.player

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import coil3.compose.rememberAsyncImagePainter
import dev.renomerx.fsx.core.common.extensions.formatDuration
import dev.renomerx.fsx.core.model.RepeatMode
import dev.renomerx.fsx.core.model.ShuffleMode
import dev.renomerx.fsx.core.ui.artwork.ArtworkUtils
import dev.renomerx.fsx.core.ui.theme.FsxColors
import dev.renomerx.fsx.feature.player.visualizer.LiquidVisualizerCanvas
import dev.renomerx.fsx.feature.player.visualizer.LiquidVisualizerState

@Composable
fun FullPlayerScreen(
    uiState: PlayerUiState,
    artworkColors: ArtworkColors = ArtworkColors(),
    visualizerState: LiquidVisualizerState? = null,
    onCollapse: () -> Unit, onPlayPause: () -> Unit, onNext: () -> Unit,
    onPrevious: () -> Unit, onSeek: (Float) -> Unit, onToggleShuffle: () -> Unit,
    onCycleRepeat: () -> Unit, onToggleFavorite: () -> Unit,
    onSaveOffline: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val song    = uiState.currentSong
    val artwork = ArtworkUtils.resolveArtworkUri(song?.artworkUri)
    var swipeDx by remember { mutableFloatStateOf(0f) }

    BackHandler(enabled = true, onBack = onCollapse)

    Box(
        modifier = modifier.fillMaxSize().background(Color(0xFF050505))
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragEnd = { if (swipeDx < -80f) onNext() else if (swipeDx > 80f) onPrevious(); swipeDx = 0f },
                    onHorizontalDrag = { _, d -> swipeDx += d })
            },
    ) {
        // Layer 1: Ambient blurred BG
        Crossfade(targetState = artwork, animationSpec = tween(700), label = "bg") { uri ->
            AsyncImage(model = uri, contentDescription = null, modifier = Modifier.fillMaxSize().blur(72.dp),
                contentScale = ContentScale.Crop,
                error = rememberAsyncImagePainter(ArtworkUtils.DEFAULT_ARTWORK_URI),
                fallback = rememberAsyncImagePainter(ArtworkUtils.DEFAULT_ARTWORK_URI))
        }

        // Layer 2: Dark gradient
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
            0f to Color(0xE8050505), 0.3f to Color(0xB5050505), 0.65f to Color(0xCC050505), 1f to Color(0xFF050505))))

        // Layer 3: Ambient glow
        Box(Modifier.fillMaxSize().background(Brush.radialGradient(
            colors = listOf(artworkColors.ambientGlow.copy(alpha = 0.22f), Color.Transparent), radius = 800f)))

        // Layer 4: UI Content
        Column(
            modifier = Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Top bar
            Row(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onCollapse) { Icon(Icons.Filled.KeyboardArrowDown, "Collapse", tint = FsxColors.TextSecondary, modifier = Modifier.size(30.dp)) }
                Spacer(Modifier.weight(1f))
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("NOW PLAYING", style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 2.sp), color = FsxColors.TextTertiary)
                    if (song?.isRemoteStream == true) {
                        Text(
                            text = when {
                                uiState.isResolvingOnline -> "Resolving ${song.sourcePlatform ?: "online stream"}…"
                                uiState.isBuffering -> "Buffering • ${song.sourcePlatform ?: "Online"}"
                                else -> "Online Stream • ${song.sourcePlatform ?: "FSX"}"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = FsxColors.EmeraldAccent,
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                if (song?.isRemoteStream == true && onSaveOffline != null) {
                    IconButton(onClick = onSaveOffline) {
                        Icon(Icons.Filled.Download, "Save Offline", tint = FsxColors.EmeraldAccent)
                    }
                } else {
                    IconButton(onClick = onToggleFavorite) {
                        Icon(if (song?.isFavorite == true) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder, "Fav",
                            tint = if (song?.isFavorite == true) FsxColors.FavoriteActive else FsxColors.ControlInactive)
                    }
                }
            }

            Spacer(Modifier.weight(0.15f))

            // â”€â”€ ARTWORK + VISUALIZER COMBINED â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€
            Box(
                modifier = Modifier.fillMaxWidth(0.82f).aspectRatio(1f),
                contentAlignment = Alignment.Center,
            ) {
                // VISUALIZER â€” BEHIND the artwork, filling the same box
                if (visualizerState != null) {
                    val vizScale by animateFloatAsState(
                        targetValue = visualizerState.globScale,
                        animationSpec = tween(80), label = "vizScale")
                    LiquidVisualizerCanvas(
                        state    = visualizerState,
                        modifier = Modifier.fillMaxSize().scale(vizScale),
                    )
                }

                // ARTWORK â€” ON TOP of visualizer
                AnimatedContent(
                    targetState = artwork,
                    transitionSpec = { fadeIn(tween(500)) togetherWith fadeOut(tween(400)) },
                    label = "art",
                ) { artUri ->
                    Box(
                        modifier = Modifier.fillMaxWidth(0.85f).aspectRatio(1f)
                            .clip(RoundedCornerShape(20.dp)).background(FsxColors.CardSurface),
                        contentAlignment = Alignment.Center,
                    ) {
                        AsyncImage(model = artUri, contentDescription = song?.title,
                            modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(20.dp)),
                            contentScale = ContentScale.Crop,
                            error = rememberAsyncImagePainter(ArtworkUtils.DEFAULT_ARTWORK_URI),
                            fallback = rememberAsyncImagePainter(ArtworkUtils.DEFAULT_ARTWORK_URI))
                    }
                }
            }

            Spacer(Modifier.weight(0.2f))

            // Song info
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.Start) {
                Text(song?.title ?: "Nothing Playing", style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold, fontSize = 22.sp),
                    color = FsxColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(4.dp))
                Text(song?.displayArtist ?: "", style = MaterialTheme.typography.bodyMedium, color = FsxColors.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }

            Spacer(Modifier.height(20.dp))

            // Seek bar
            var seeking by remember { mutableStateOf(false) }
            var seekPos by remember { mutableFloatStateOf(0f) }
            val displayProg = if (seeking) seekPos else uiState.progress
            val animProg by animateFloatAsState(displayProg.coerceIn(0f, 1f), tween(200), label = "prog")

            Column(Modifier.fillMaxWidth()) {
                Slider(value = if (seeking) seekPos else animProg,
                    onValueChange = { seeking = true; seekPos = it },
                    onValueChangeFinished = { onSeek(seekPos); seeking = false },
                    colors = SliderDefaults.colors(thumbColor = FsxColors.ControlActive, activeTrackColor = FsxColors.ProgressActive, inactiveTrackColor = FsxColors.ProgressTrack))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(uiState.position.formatDuration(), style = MaterialTheme.typography.labelSmall, color = FsxColors.TextTertiary)
                    Text(uiState.duration.formatDuration(), style = MaterialTheme.typography.labelSmall, color = FsxColors.TextTertiary)
                }
            }

            Spacer(Modifier.height(12.dp))

            // Controls
            val shuffleOn = uiState.shuffleMode != ShuffleMode.OFF
            val repeatOn  = uiState.repeatMode  != RepeatMode.OFF

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onToggleShuffle, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Filled.Shuffle, "Shuffle", tint = if (shuffleOn) Color.White else Color.White.copy(alpha = 0.35f), modifier = Modifier.size(22.dp))
                }
                IconButton(onClick = onPrevious, modifier = Modifier.size(52.dp)) {
                    Icon(Icons.Filled.SkipPrevious, "Prev", tint = Color.White, modifier = Modifier.size(36.dp))
                }
                Box(Modifier.size(68.dp).clip(CircleShape).background(Color.White).clickable(onClick = onPlayPause), contentAlignment = Alignment.Center) {
                    if (uiState.isResolvingOnline) {
                        CircularProgressIndicator(modifier = Modifier.size(30.dp), strokeWidth = 3.dp, color = Color.Black)
                    } else {
                        Icon(if (uiState.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            if (uiState.isPlaying) "Pause" else "Play", tint = Color.Black, modifier = Modifier.size(38.dp))
                    }
                }
                IconButton(onClick = onNext, modifier = Modifier.size(52.dp)) {
                    Icon(Icons.Filled.SkipNext, "Next", tint = Color.White, modifier = Modifier.size(36.dp))
                }
                IconButton(onClick = onCycleRepeat, modifier = Modifier.size(48.dp)) {
                    Icon(when (uiState.repeatMode) { RepeatMode.ONE -> Icons.Filled.RepeatOne; else -> Icons.Filled.Repeat },
                        "Repeat", tint = if (repeatOn) Color.White else Color.White.copy(alpha = 0.35f), modifier = Modifier.size(22.dp))
                }
            }

            Spacer(Modifier.weight(0.3f))
        }
    }
}
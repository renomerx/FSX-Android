package dev.renomerx.fsx.navigation

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.automirrored.outlined.PlaylistPlay
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.LibraryMusic
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import dev.renomerx.fsx.core.ui.theme.FsxColors
import dev.renomerx.fsx.feature.home.HomeScreen
import dev.renomerx.fsx.feature.importfeature.DiscoveryScreen
import dev.renomerx.fsx.feature.importfeature.DiscoveryViewModel
import dev.renomerx.fsx.feature.importfeature.DownloadsScreen
import dev.renomerx.fsx.feature.library.LibraryScreen
import dev.renomerx.fsx.feature.player.FullPlayerScreen
import dev.renomerx.fsx.feature.player.MiniPlayer
import dev.renomerx.fsx.feature.player.PlayerViewModel
import dev.renomerx.fsx.feature.playlists.PlaylistsScreen
import dev.renomerx.fsx.feature.settings.SettingsScreen

private data class NavDest(
    val route         : String,
    val selectedIcon  : ImageVector,
    val unselectedIcon: ImageVector,
    val label         : String,
)

private val DESTINATIONS = listOf(
    NavDest("home",      Icons.Filled.Home,                      Icons.Outlined.Home,                      "Home"),
    NavDest("library",   Icons.Filled.LibraryMusic,              Icons.Outlined.LibraryMusic,              "Library"),
    NavDest("discover",  Icons.Filled.Explore,                   Icons.Outlined.Explore,                   "Discover"),
    NavDest("downloads", Icons.Filled.Download,                  Icons.Outlined.Download,                  "Downloads"),
    NavDest("playlists", Icons.AutoMirrored.Filled.PlaylistPlay, Icons.AutoMirrored.Outlined.PlaylistPlay, "Playlists"),
)

@Composable
fun FsxApp(
    incomingSharedQuery: String? = null,
    onConsumeSharedQuery: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val navController     = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute      = navBackStackEntry?.destination?.route

    val playerViewModel : PlayerViewModel = hiltViewModel()
    val playerState     by playerViewModel.uiState.collectAsStateWithLifecycle()
    val artworkColors   by playerViewModel.artworkColors.collectAsStateWithLifecycle()

    var showFullPlayer by remember { mutableStateOf(false) }
    var pendingDiscoverQuery by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(incomingSharedQuery) {
        if (!incomingSharedQuery.isNullOrBlank()) {
            pendingDiscoverQuery = incomingSharedQuery
            onConsumeSharedQuery()
            navController.navigate("discover") {
                popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
        }
    }

    DisposableEffect(showFullPlayer) {
        playerViewModel.setVisualizerActive(showFullPlayer)
        onDispose {
            if (showFullPlayer) playerViewModel.setVisualizerActive(false)
        }
    }

    fun navigateTab(route: String) {
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState    = true
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Scaffold(
            modifier            = Modifier.fillMaxSize(),
            containerColor      = Color(0xFF050505),
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            bottomBar = {
                if (currentRoute != "settings") {
                    Column {
                        MiniPlayer(
                            uiState     = playerState,
                            onExpand    = { showFullPlayer = true },
                            onPlayPause = playerViewModel::togglePlayPause,
                            onNext      = playerViewModel::skipToNext,
                        )
                        NavigationBar(
                            containerColor = FsxColors.NearBlack,
                            tonalElevation = 0.dp,
                        ) {
                            DESTINATIONS.forEach { dest ->
                                val selected = currentRoute == dest.route
                                NavigationBarItem(
                                    selected = selected,
                                    onClick  = { navigateTab(dest.route) },
                                    icon  = {
                                        Icon(
                                            imageVector        = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                            contentDescription = dest.label,
                                        )
                                    },
                                    label  = {
                                        Text(
                                            dest.label,
                                            style = MaterialTheme.typography.labelSmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor   = FsxColors.ControlActive,
                                        selectedTextColor   = FsxColors.ControlActive,
                                        unselectedIconColor = FsxColors.ControlInactive,
                                        unselectedTextColor = FsxColors.ControlInactive,
                                        indicatorColor      = FsxColors.ElevatedSurface,
                                    ),
                                )
                            }
                        }
                    }
                }
            },
        ) { padding ->
            NavHost(
                navController    = navController,
                startDestination = "home",
                modifier         = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .consumeWindowInsets(padding),
            ) {
                composable("home") {
                    HomeScreen(
                        playerState      = playerState,
                        artworkColors    = artworkColors,
                        onSongClick      = { songs, index ->
                            playerViewModel.playQueue(songs, index)
                            showFullPlayer = true
                        },
                        onExpandPlayer   = { showFullPlayer = true },
                        onToggleFavorite = { song -> playerViewModel.toggleFavorite(song) },
                        onOpenDiscover   = { q ->
                            if (!q.isNullOrBlank()) pendingDiscoverQuery = q
                            navigateTab("discover")
                        },
                        onOpenDownloads  = { navigateTab("downloads") },
                        onOpenSettings   = { navController.navigate("settings") },
                    )
                }
                composable("library") {
                    LibraryScreen(
                        onPlaySongs = { songs, index ->
                            playerViewModel.playQueue(songs, index)
                            showFullPlayer = true
                        },
                    )
                }
                composable("discover") {
                    DiscoveryScreen(
                        initialQuery     = pendingDiscoverQuery,
                        onConsumeInitial = { pendingDiscoverQuery = null },
                        onPlaySong       = { song ->
                            playerViewModel.playQueue(listOf(song), 0)
                            showFullPlayer = true
                        },
                        onPlayOnlineTrack = { req ->
                            playerViewModel.playRemoteTrack(req)
                            showFullPlayer = true
                        },
                        onAddRemoteNext = { req ->
                            playerViewModel.addRemoteNext(req)
                        },
                        onAddRemoteToQueue = { req ->
                            playerViewModel.addRemoteToQueue(req)
                        },
                        onOpenDownloads  = { navigateTab("downloads") },
                        onOpenSettings   = { navController.navigate("settings") },
                    )
                }
                composable("downloads") {
                    val discoveryVm: DiscoveryViewModel = hiltViewModel()
                    DownloadsScreen(
                        onPlaySong = { song ->
                            playerViewModel.playQueue(listOf(song), 0)
                            showFullPlayer = true
                        },
                        onPlayNext = { song -> playerViewModel.addNext(song) },
                        onAddToQueue = { song -> playerViewModel.addToQueue(song) },
                        onOpenSettings = { navController.navigate("settings") },
                        onOpenDiscover = { navigateTab("discover") },
                        onImportDirectUrl = { url ->
                            discoveryVm.importDirectUrl(url)
                        },
                    )
                }
                composable("playlists") {
                    PlaylistsScreen(
                        onPlaySongs = { songs, index ->
                            playerViewModel.playQueue(songs, index)
                            showFullPlayer = true
                        },
                    )
                }
                composable("settings") {
                    SettingsScreen(
                        onBack = { navController.popBackStack() },
                    )
                }
            }
        }

        // Full player overlay
        AnimatedVisibility(
            visible  = showFullPlayer,
            enter    = slideInVertically(
                initialOffsetY = { it },
                animationSpec  = tween(380),
            ) + fadeIn(tween(300)),
            exit     = slideOutVertically(
                targetOffsetY = { it },
                animationSpec = tween(300),
            ) + fadeOut(tween(250)),
            modifier = Modifier.fillMaxSize(),
        ) {
            FullPlayerScreen(
                uiState          = playerState,
                artworkColors    = artworkColors,
                visualizerState  = playerViewModel.visualizerState,
                onCollapse       = { showFullPlayer = false },
                onPlayPause      = playerViewModel::togglePlayPause,
                onNext           = playerViewModel::skipToNext,
                onPrevious       = playerViewModel::skipToPrevious,
                onSeek           = playerViewModel::seekToFraction,
                onToggleShuffle  = playerViewModel::toggleShuffle,
                onCycleRepeat    = playerViewModel::cycleRepeatMode,
                onToggleFavorite = { playerViewModel.toggleFavorite(playerState.currentSong) },
                onSaveOffline    = { playerViewModel.saveCurrentRemoteTrackOffline() },
                modifier         = Modifier.fillMaxSize(),
            )
        }
    }
}

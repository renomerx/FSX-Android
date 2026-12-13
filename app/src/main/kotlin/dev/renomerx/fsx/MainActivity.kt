/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package dev.renomerx.fsx

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import dev.renomerx.fsx.core.datastore.FsxPreferences
import dev.renomerx.fsx.core.model.FsxThemeMode
import dev.renomerx.fsx.core.provider.ExternalTrackIdentifier
import dev.renomerx.fsx.core.provider.SpotifyLinkParser
import dev.renomerx.fsx.core.ui.theme.FsxTheme
import dev.renomerx.fsx.navigation.FsxApp
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var preferences: FsxPreferences

    private val sharedQueryState = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)

        enableEdgeToEdge()
        validateIncomingIntent(intent)

        setContent {
            val themeMode = preferences.themeMode.collectAsStateWithLifecycle(initialValue = FsxThemeMode.DARK).value
            val reducedMotion = preferences.reducedMotion.collectAsStateWithLifecycle(initialValue = false).value
            val lowPowerRendering = preferences.lowPowerRendering.collectAsStateWithLifecycle(initialValue = false).value

            FsxTheme(
                themeMode = themeMode,
                reducedMotion = reducedMotion,
                lowPowerRendering = lowPowerRendering,
            ) {
                FsxApp(
                    incomingSharedQuery = sharedQueryState.value,
                    onConsumeSharedQuery = { sharedQueryState.value = null },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        validateIncomingIntent(intent)
    }

    private fun validateIncomingIntent(incoming: Intent?) {
        when (incoming?.action) {
            Intent.ACTION_SEND -> {
                val text = incoming.getStringExtra(Intent.EXTRA_TEXT)?.trim()
                if (!text.isNullOrBlank()) {
                    val parsed = SpotifyLinkParser.parse(text)
                    sharedQueryState.value = when (parsed) {
                        is ExternalTrackIdentifier.SpotifyTrack -> parsed.rawUrl
                        is ExternalTrackIdentifier.DirectAudioUrl -> parsed.url
                        else -> text
                    }
                }
            }
            Intent.ACTION_VIEW -> {
                val uri: Uri = incoming.data ?: return
                val scheme = uri.scheme?.lowercase()
                when (scheme) {
                    "spotify" -> sharedQueryState.value = uri.toString()
                    "content", "file" -> Timber.d("Validated local audio view URI")
                    else -> Timber.w("Ignored unsupported external URI scheme: ${scheme ?: "none"}")
                }
            }
        }
    }
}

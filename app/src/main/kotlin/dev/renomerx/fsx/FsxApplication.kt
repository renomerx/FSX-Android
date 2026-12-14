/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx

import android.app.Application
import dagger.hilt.android.HiltAndroidApp
import dev.renomerx.fsx.core.datastore.FsxPreferences
import dev.renomerx.fsx.core.provider.PermittedExtractionAdapter
import dev.renomerx.fsx.core.scanner.download.DownloadRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

@HiltAndroidApp
class FsxApplication : Application() {

    @Inject lateinit var downloadRepository: DownloadRepository
    @Inject lateinit var preferences: FsxPreferences
    @Inject lateinit var extractionAdapter: PermittedExtractionAdapter

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }
        Timber.i("FSX Music Player - by Renomerx (https://github.com/renomerx)")
        appScope.launch {
            runCatching { preferences.migrateLegacyAcquisitionPreferences() }
                .onFailure { Timber.w(it, "Legacy preference migration failed") }
            runCatching { downloadRepository.reconcileInterruptedJobs() }
                .onFailure { Timber.w(it, "Startup download reconciliation failed") }
        }
        // Unpack and prepare yt-dlp + FFmpeg runtimes asynchronously off main thread
        appScope.launch {
            runCatching { extractionAdapter.ensureInitialized() }
                .onFailure { Timber.w(it, "Async extraction runtime initialization failed") }
        }
    }
}

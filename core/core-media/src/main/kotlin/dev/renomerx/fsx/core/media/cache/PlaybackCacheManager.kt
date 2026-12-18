/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.media.cache

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.renomerx.fsx.core.datastore.FsxPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import timber.log.Timber
import java.io.File
import java.util.TreeSet
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** Canonicalize URLs the same way OkHttp does so provider redirect policy cannot miss on case/default-port changes. */
internal fun canonicalStreamUrlKey(rawUrl: String): String =
    runCatching { rawUrl.toHttpUrl().toString() }.getOrDefault(rawUrl)

/**
 * Thread-safe LRU cache evictor for Media3 [SimpleCache] whose [maxBytes] limit can
 * be adjusted dynamically from Settings without tearing down or locking out [SimpleCache].
 */
@OptIn(UnstableApi::class)
internal class ConfigurableLruCacheEvictor(
    @Volatile var maxBytes: Long,
) : CacheEvictor {

    private val leastRecentlyUsed = TreeSet<CacheSpan> { lhs, rhs ->
        val delta = lhs.lastTouchTimestamp - rhs.lastTouchTimestamp
        if (delta == 0L) lhs.compareTo(rhs) else if (delta < 0L) -1 else 1
    }
    private var currentSize = 0L

    override fun requiresCacheSpanTouches(): Boolean = true

    override fun onCacheInitialized() {
        // Initial spans are reported via onSpanAdded
    }

    override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) {
        if (length > 0L) {
            evictCache(cache, length)
        }
    }

    override fun onSpanAdded(cache: Cache, span: CacheSpan) {
        leastRecentlyUsed.add(span)
        currentSize += span.length
        evictCache(cache, 0L)
    }

    override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
        leastRecentlyUsed.remove(span)
        currentSize = (currentSize - span.length).coerceAtLeast(0L)
    }

    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
        onSpanRemoved(cache, oldSpan)
        onSpanAdded(cache, newSpan)
    }

    @Synchronized
    fun evictCache(cache: Cache, requiredSpace: Long) {
        val cap = maxBytes
        while (currentSize + requiredSpace > cap && leastRecentlyUsed.isNotEmpty()) {
            val oldest = leastRecentlyUsed.first()
            cache.removeSpan(oldest)
        }
    }
}

/**
 * Single application-scoped temporary Media3 [SimpleCache] manager under `cacheDir/fsx_media_cache`.
 * Strictly isolated from permanent `Music/FSX/` downloads, favorites, and Room library entries.
 */
@OptIn(UnstableApi::class)
@Singleton
class PlaybackCacheManager @Inject constructor(
    @ApplicationContext private val context: Context,
    preferences: FsxPreferences,
) {
    private val cacheScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cacheDir = File(context.cacheDir, "fsx_media_cache")
    private val evictor = ConfigurableLruCacheEvictor(maxBytes = 512L * 1024L * 1024L)

    private data class StreamRequestConfig(
        val headers: Map<String, String> = emptyMap(),
        val blockRedirects: Boolean = false,
    )

    private val streamHeadersLock = Any()
    private val streamRequestConfigByUrl = object : LinkedHashMap<String, StreamRequestConfig>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, StreamRequestConfig>?): Boolean =
            size > 32
    }

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                val config = lookupStreamRequestConfig(req.url.toString())
                if (config?.headers.isNullOrEmpty()) {
                    chain.proceed(req)
                } else {
                    val builder = req.newBuilder()
                    config!!.headers.forEach { (name, value) ->
                        if (req.header(name) == null) {
                            builder.header(name, value)
                        }
                    }
                    chain.proceed(builder.build())
                }
            })
            .addNetworkInterceptor(Interceptor { chain ->
                val request = chain.request()
                val blockRedirects = lookupStreamRequestConfig(request.url.toString())?.blockRedirects == true
                val response = chain.proceed(request)
                if (blockRedirects && response.code in 300..399) {
                    response.newBuilder()
                        .code(403)
                        .message("Redirect blocked for experimental TypeTube media stream.")
                        .removeHeader("Location")
                        .build()
                } else {
                    response
                }
            })
            .build()
    }

    val cache: SimpleCache by lazy { createCacheWithRecovery() }

    private val httpFactory: OkHttpDataSource.Factory by lazy {
        OkHttpDataSource.Factory(okHttpClient)
            .setUserAgent("FSX-Android/1.0")
    }

    val cacheDataSourceFactory: CacheDataSource.Factory by lazy {
        val upstreamFactory: DataSource.Factory = DefaultDataSource.Factory(context, httpFactory)
        CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    private val _cacheUsageBytes = MutableStateFlow(0L)
    val cacheUsageBytes: StateFlow<Long> = _cacheUsageBytes.asStateFlow()

    init {
        cacheScope.launch {
            runCatching {
                cache
                refreshCacheUsage()
            }
            preferences.playbackCacheMaxMb.collect { mb ->
                val targetBytes = mb.coerceIn(128, 2048).toLong() * 1024L * 1024L
                evictor.maxBytes = targetBytes
                runCatching {
                    evictor.evictCache(cache, 0L)
                    refreshCacheUsage()
                }
            }
        }
    }

    private fun createCacheWithRecovery(): SimpleCache {
        return try {
            if (!cacheDir.exists()) cacheDir.mkdirs()
            SimpleCache(cacheDir, evictor, StandaloneDatabaseProvider(context))
        } catch (e: Exception) {
            Timber.w(e, "Playback cache index corrupted; recovering by resetting cache dir")
            runCatching { cacheDir.deleteRecursively() }
            cacheDir.mkdirs()
            SimpleCache(cacheDir, evictor, StandaloneDatabaseProvider(context))
        }
    }

    fun refreshCacheUsage(): Long {
        val used = runCatching { cache.cacheSpace }.getOrDefault(0L).coerceAtLeast(0L)
        _cacheUsageBytes.value = used
        return used
    }

    fun isCachedCompletely(cacheKey: String, expectedBytes: Long): Boolean {
        if (cacheKey.isBlank() || expectedBytes <= 0L) return false
        return runCatching { cache.isCached(cacheKey, 0L, expectedBytes) }.getOrDefault(false)
    }

    fun registerStreamHeaders(
        streamUrl: String,
        headers: Map<String, String>,
        blockRedirects: Boolean = false,
    ) {
        if (streamUrl.isBlank() || (headers.isEmpty() && !blockRedirects)) return
        val allowed = setOf("user-agent", "referer", "origin", "accept", "accept-language")
        val sanitized = headers.entries
            .filter { (k, v) ->
                k.lowercase() in allowed &&
                    v.isNotBlank() &&
                    v.none { ch -> ch == '\r' || ch == '\n' }
            }
            .associate { (k, v) -> k to v }
        val streamUrlKey = canonicalStreamUrlKey(streamUrl)
        synchronized(streamHeadersLock) {
            val previous = streamRequestConfigByUrl[streamUrlKey]
            streamRequestConfigByUrl[streamUrlKey] = StreamRequestConfig(
                headers = previous?.headers.orEmpty() + sanitized,
                blockRedirects = blockRedirects || previous?.blockRedirects == true,
            )
        }
    }

    private fun lookupStreamRequestConfig(requestUrl: String): StreamRequestConfig? =
        synchronized(streamHeadersLock) { streamRequestConfigByUrl[canonicalStreamUrlKey(requestUrl)] }

    fun evictKey(cacheKey: String) {
        if (cacheKey.isBlank()) return
        runCatching { cache.removeResource(cacheKey) }
            .onFailure { Timber.w(it, "Failed to evict stale cache key") }
        refreshCacheUsage()
    }

    fun clearCache(): Long {
        val freed = refreshCacheUsage()
        runCatching {
            val keys = cache.keys.toList()
            keys.forEach { key ->
                runCatching { cache.removeResource(key) }
            }
        }.onFailure { err ->
            Timber.w(err, "Error while clearing Media3 SimpleCache entries")
        }
        refreshCacheUsage()
        return freed
    }
}

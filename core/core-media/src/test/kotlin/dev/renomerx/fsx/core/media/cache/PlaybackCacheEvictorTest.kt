/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.media.cache

import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheSpan
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test

class PlaybackCacheEvictorTest {

    @Test
    fun `stream URL policy keys match OkHttp canonicalization`() {
        val registered = canonicalStreamUrlKey("HTTPS://CDN.EXAMPLE:443/audio?sig=abc")
        val request = canonicalStreamUrlKey("https://cdn.example/audio?sig=abc")

        assertThat(registered).isEqualTo(request)
    }

    @Test
    fun `dynamic LRU cache evicts oldest spans when cap is exceeded`() {
        val evictor = ConfigurableLruCacheEvictor(maxBytes = 1000L)
        val cache = mockk<Cache>(relaxed = true)
        val evicted = mutableListOf<CacheSpan>()
        every { cache.removeSpan(any()) } answers {
            val sp = firstArg<CacheSpan>()
            evicted += sp
            evictor.onSpanRemoved(cache, sp)
        }

        val spanOld = CacheSpan("key1", 0L, 600L, 100L, null)
        val spanNew = CacheSpan("key2", 0L, 600L, 200L, null)

        evictor.onSpanAdded(cache, spanOld)
        evictor.onSpanAdded(cache, spanNew)

        assertThat(evicted).containsExactly(spanOld)
        verify(exactly = 1) { cache.removeSpan(spanOld) }
    }
}

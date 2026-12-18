/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.provider.typetube

import com.google.common.truth.Truth.assertThat
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.provider.AudioSourceProvider
import dev.renomerx.fsx.core.provider.ExternalTrackIdentifier
import dev.renomerx.fsx.core.provider.MatchConfidence
import dev.renomerx.fsx.core.provider.ProviderAvailability
import dev.renomerx.fsx.core.provider.ProviderCapability
import dev.renomerx.fsx.core.provider.ProviderRegistry
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.provider.TrackResolutionState
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class TypeTubeProviderTest {
    @Test
    fun `provider is feature flagged off and sends no calls by default`() = runTest {
        var calls = 0
        val client = httpClient {
            calls++
            respond(mediaResponse(), HttpStatusCode.OK, jsonHeaders())
        }
        try {
            val provider = provider(client)
            assertThat(provider.providerType).isEqualTo(ProviderType.TYPE_TUBE)
            assertThat(provider.availability()).isInstanceOf(ProviderAvailability.FeatureFlaggedOff::class.java)
            assertThat(provider.supportsDownload).isTrue()
            assertThat(provider.capabilities.supports(ProviderCapability.DOWNLOAD)).isTrue()
            val registry = ProviderRegistry(listOf(provider))
            assertThat(registry.resolveDownloadProviders()).doesNotContain(provider)
            val result = provider.search("Tum Hi Ho", 0, 10) as FsxResult.Error
            assertThat(result.code.name).isEqualTo("PROVIDER_UNAVAILABLE")
            assertThat(calls).isEqualTo(0)
        } finally {
            client.close()
        }
    }

    @Test
    fun `enabled provider produces direct stream and download URLs with query provenance`() = runTest {
        val client = httpClient { respond(mediaResponse(), HttpStatusCode.OK, jsonHeaders()) }
        try {
            val provider = provider(client).apply { setFeatureEnabled(true) }
            assertThat(ProviderRegistry(listOf(provider)).resolveDownloadProviders()).contains(provider)
            val result = provider.search("Tum Hi Ho by Arijit Singh", 0, 10) as FsxResult.Success
            val track = result.data.tracks.single()

            assertThat(track.provider).isEqualTo(ProviderType.TYPE_TUBE)
            assertThat(track.canStream).isTrue()
            assertThat(track.canDownload).isTrue()
            assertThat(track.downloadUrl).isEqualTo(track.streamUrl)
            assertThat(track.fileFormat).isEqualTo("webm")
            assertThat(track.preferredFormatId).isEqualTo("251")
            assertThat(track.resolutionState).isEqualTo(TrackResolutionState.DOWNLOAD_READY)
            assertThat(track.availableFormats).isEmpty()
            assertThat(track.duration).isNull()
            assertThat(track.artist).isEqualTo("Arijit Singh")
            assertThat(track.uploaderName).isEqualTo("Record Label Channel")
            assertThat(track.artist).isNotEqualTo(track.uploaderName)
            assertThat(track.sourcePlatform).isEqualTo("YouTube Music")
            assertThat(track.matchConfidence).isEqualTo(MatchConfidence.HIGH)
            assertThat(track.externalUrl).isEqualTo("https://music.example/watch/media-id")
            assertThat(provider.resolveTrack(track.id)).isInstanceOf(FsxResult.Success::class.java)
            assertThat(provider.getStreamUrl(track.id).getOrNull()).isEqualTo(track.streamUrl)
            assertThat(provider.getDownloadUrl(track.id).getOrNull()).isEqualTo(track.downloadUrl)
            assertThat(provider.resolveIdentifier(ExternalTrackIdentifier.FreeTextQuery("Song")))
                .isInstanceOf(FsxResult.Error::class.java)
        } finally {
            client.close()
        }
    }

    @Test
    fun `Media3 playback evidence remains TypeTube scoped and redacts stream URLs`() = runTest {
        val client = httpClient { respond(mediaResponse(), HttpStatusCode.OK, jsonHeaders()) }
        try {
            val provider = provider(client)
            provider.recordPlaybackOutcome(
                ProviderType.TYPE_TUBE,
                success = true,
                detail = "Media3 advanced https://cdn.example/audio?signature=secret",
            )
            provider.recordPlaybackOutcome(
                ProviderType.ARCHIVE_ORG,
                success = false,
                detail = "Other provider",
            )
            assertThat(provider.playbackDiagnostics.value.successfulCount).isEqualTo(1)
            assertThat(provider.playbackDiagnostics.value.failedCount).isEqualTo(0)
            assertThat(provider.playbackDiagnostics.value.lastDetail.orEmpty()).doesNotContain("cdn.example")
            assertThat(provider.playbackDiagnostics.value.lastDetail.orEmpty()).doesNotContain("secret")
        } finally {
            client.close()
        }
    }

    @Test
    fun `direct download URL can refresh through the same bounded search query`() = runTest {
        var calls = 0
        val client = httpClient {
            val signature = if (calls++ == 0) "first" else "fresh"
            respond(
                mediaResponse().replace("signature=signed", "signature=$signature"),
                HttpStatusCode.OK,
                jsonHeaders(),
            )
        }
        try {
            val provider = provider(client).apply { setFeatureEnabled(true) }
            val initial = (provider.search("Tum Hi Ho by Arijit Singh", 0, 10) as FsxResult.Success).data.tracks.single()
            val refreshed = provider.fetchFreshDownloadUrl(initial.id) as FsxResult.Success

            assertThat(initial.downloadUrl).contains("signature=first")
            assertThat(refreshed.data).contains("signature=fresh")
            assertThat(refreshed.data).isNotEqualTo(initial.downloadUrl)
            assertThat(calls).isEqualTo(2)
        } finally {
            client.close()
        }
    }

    @Test
    fun `persisted track title and artist refresh after provider recreation`() = runTest {
        var calls = 0
        val client = httpClient {
            val signature = if (calls++ == 0) "signed" else "fresh"
            respond(
                mediaResponse().replace("signature=signed", "signature=$signature"),
                HttpStatusCode.OK,
                jsonHeaders(),
            )
        }
        try {
            val firstProcessProvider = provider(client).apply { setFeatureEnabled(true) }
            val initial = (firstProcessProvider.search("Tum Hi Ho by Arijit Singh", 0, 10) as FsxResult.Success)
                .data.tracks.single()
            val restartedProcessProvider = provider(client)
            assertThat(restartedProcessProvider.availability())
                .isInstanceOf(ProviderAvailability.FeatureFlaggedOff::class.java)

            val refreshed = restartedProcessProvider.fetchFreshDownloadUrl(
                initial.id,
                refreshQuery = "${initial.title} by ${initial.artist}",
            ) as FsxResult.Success

            assertThat(refreshed.data).contains("signature=fresh")
            assertThat(calls).isEqualTo(2)
        } finally {
            client.close()
        }
    }

    @Test
    fun `URL refresh rejects a changed media identity`() = runTest {
        var calls = 0
        val client = httpClient {
            val itemId = if (calls++ == 0) "media-id" else "different-media-id"
            respond(
                mediaResponse().replace("media-id", itemId),
                HttpStatusCode.OK,
                jsonHeaders(),
            )
        }
        try {
            val provider = provider(client).apply { setFeatureEnabled(true) }
            val initial = (provider.search("Tum Hi Ho by Arijit Singh", 0, 10) as FsxResult.Success).data.tracks.single()
            val refreshed = provider.fetchFreshDownloadUrl(initial.id) as FsxResult.Error

            assertThat(refreshed.code.name).isEqualTo("UNCERTAIN_MATCH")
            assertThat(refreshed.message).contains("different media item")
            assertThat(calls).isEqualTo(2)
        } finally {
            client.close()
        }
    }

    @Test
    fun `unsupported direct audio MIME is not advertised as downloadable`() = runTest {
        val body = mediaResponse().replace("audio/webm", "audio/x-unsupported")
        val client = httpClient { respond(body, HttpStatusCode.OK, jsonHeaders()) }
        try {
            val provider = provider(client).apply { setFeatureEnabled(true) }
            val result = provider.search("Tum Hi Ho by Arijit Singh", 0, 10) as FsxResult.Error

            assertThat(result.code.name).isEqualTo("NO_AUDIO_AVAILABLE")
        } finally {
            client.close()
        }
    }

    @Test
    fun `metadata without a verified audio stream is not labeled playable`() = runTest {
        val body = mediaResponse().replace(
            "\"audioStreams\":[{\"itag\":251,\"bitrate\":160000,\"mimeType\":\"audio/webm\",\"url\":\"https://cdn.example/audio?signature=signed\",\"quality\":\"high\"}]",
            "\"audioStreams\":[]",
        ).replace(
            "\"bestAudio\":{\"itag\":251,\"bitrate\":160000,\"mimeType\":\"audio/webm\",\"url\":\"https://cdn.example/audio?signature=signed\"}",
            "\"bestAudio\":null",
        )
        val client = httpClient { respond(body, HttpStatusCode.OK, jsonHeaders()) }
        try {
            val provider = provider(client).apply { setFeatureEnabled(true) }
            val result = provider.search("Tum Hi Ho", 0, 10) as FsxResult.Error
            assertThat(result.code.name).isEqualTo("NO_AUDIO_AVAILABLE")
        } finally {
            client.close()
        }
    }

    @Test
    fun `single mismatched TypeTube resolution is rejected by precision matcher`() = runTest {
        val body = mediaResponse()
            .replace("Tum Hi Ho", "Wrong Recording")
            .replace("Arijit Singh", "Unrelated Artist")
        val client = httpClient { respond(body, HttpStatusCode.OK, jsonHeaders()) }
        try {
            val provider = provider(client).apply { setFeatureEnabled(true) }
            val result = provider.search("Wanted Song by Wanted Artist", 0, 10) as FsxResult.Error
            assertThat(result.code.name).isEqualTo("UNCERTAIN_MATCH")
        } finally {
            client.close()
        }
    }

    private fun provider(client: HttpClient): TypeTubeProvider {
        val credentialStore = FakeCredentialStore()
        val budget = TypeTubeRequestBudget.inMemoryForTest({ 1_735_689_600_000L })
        return TypeTubeProvider(
            credentialStore = credentialStore,
            restClient = TypeTubeRestClient(client, credentialStore, budget),
            requestBudget = budget,
        )
    }

    private fun httpClient(
        handler: suspend MockRequestHandleScope.(io.ktor.client.request.HttpRequestData) -> io.ktor.client.request.HttpResponseData,
    ): HttpClient = HttpClient(MockEngine { request -> handler(request) }) {
            expectSuccess = false
            followRedirects = false
        }

    private fun jsonHeaders() = headersOf(HttpHeaders.ContentType, "application/json")

    private fun mediaResponse() = """{
      "success":true,
      "data":{
        "id":"media-id",
        "platform":"YouTube Music",
        "title":"Tum Hi Ho",
        "artist":"Arijit Singh",
        "artists":["Arijit Singh"],
        "album":"Aashiqui 2",
        "uploader":"Record Label Channel",
        "duration":262,
        "thumbnail":"https://images.example/cover.jpg",
        "url":"https://music.example/watch/media-id",
        "bestAudio":{"itag":251,"bitrate":160000,"mimeType":"audio/webm","url":"https://cdn.example/audio?signature=signed"},
        "audioStreams":[{"itag":251,"bitrate":160000,"mimeType":"audio/webm","url":"https://cdn.example/audio?signature=signed","quality":"high"}]
      }
    }"""

    private class FakeCredentialStore : TypeTubeCredentialStore {
        private var credential: TypeTubeCredential? = TypeTubeCredential.ByokApiKey.create("test-byok-key")
        override fun hasCredentialHint(): Boolean = credential != null
        override suspend fun activeCredential(): TypeTubeCredential? = credential
        override suspend fun saveByokApiKey(raw: String) { credential = TypeTubeCredential.ByokApiKey.create(raw) }
        override suspend fun removeCredential() { credential = null }
    }
}

/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.provider.typetube

import com.google.common.truth.Truth.assertThat
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class TypeTubeRestClientTest {
    @Test
    fun `search uses documented REST route api key header and encoded q parameter`() = runTest {
        val query = "Tum  Hi Ho? कलाकार & live"
        var requestPath: String? = null
        var requestQuery: String? = null
        var requestKey: String? = null
        var requestMethod: HttpMethod? = null
        var requestUrl: String? = null
        var requestAccept: String? = null
        var requestedFormat: String? = null
        val client = httpClient { request ->
            requestPath = request.url.encodedPath
            requestQuery = request.url.parameters["q"]
            requestKey = request.headers["x-api-key"]
            requestMethod = request.method
            requestUrl = request.url.toString()
            requestAccept = request.headers[HttpHeaders.Accept]
            requestedFormat = request.headers["X-TypeTube-Format"]
            respond(
                content = mediaResponse(),
                status = HttpStatusCode.OK,
                headers = jsonHeaders(),
            )
        }
        try {
            val result = restClient(client).searchMusic(query)
            assertThat(result).isInstanceOf(TypeTubeApiResult.Success::class.java)
            assertThat(requestPath).isEqualTo(TypeTubeApiRoutes.YOUTUBE_MUSIC)
            assertThat(requestQuery).isEqualTo(query.trim())
            assertThat(requestKey).isEqualTo("test-byok-key")
            assertThat(requestMethod).isEqualTo(HttpMethod.Get)
            assertThat(requestUrl).doesNotContain("test-byok-key")
            assertThat(requestAccept).isEqualTo("application/x-neatpack, application/json")
            assertThat(requestedFormat).isEqualTo("neatpack")
        } finally {
            client.close()
        }
    }

    @Test
    fun `quota route parses only documented account fields and attaches local budget`() = runTest {
        var requestPath: String? = null
        var requestQuery: String? = null
        val client = httpClient { request ->
            requestPath = request.url.encodedPath
            requestQuery = request.url.parameters["q"]
            respond(
                content = """{"ok":true,"data":{"tier":"premium","status":"active","plan":{"name":"monthly"},"scopes":["music:read"],"quota":{"daily":99999},"quotaStatus":{"remaining":99999}}}""",
                status = HttpStatusCode.OK,
                headers = jsonHeaders(),
            )
        }
        try {
            val result = restClient(client).fetchQuota() as TypeTubeApiResult.Success<TypeTubeQuotaSnapshot>
            assertThat(requestPath).isEqualTo(TypeTubeApiRoutes.ACCOUNT_QUOTA)
            assertThat(requestQuery).isNull()
            assertThat(result.value.tier).isEqualTo("premium")
            assertThat(result.value.plan).isEqualTo("monthly")
            assertThat(result.value.localBudget?.dailyRemaining).isEqualTo(749)
            assertThat(result.value.localBudget?.serverDailyRemaining).isNull()
        } finally {
            client.close()
        }
    }

    @Test
    fun `429 retry after is surfaced and second call is blocked locally without network retry`() = runTest {
        val calls = AtomicInteger()
        val client = httpClient {
            calls.incrementAndGet()
            respond(
                content = """{"success":false,"error":{"code":"RATE_LIMITED","message":"slow down"}}""",
                status = HttpStatusCode.TooManyRequests,
                headers = headersOf(
                    HttpHeaders.ContentType to listOf("application/json"),
                    HttpHeaders.RetryAfter to listOf("47"),
                    "x-ratelimit-limit" to listOf("20"),
                    "x-ratelimit-remaining" to listOf("0"),
                    "x-ratelimit-reset" to listOf("60"),
                ),
            )
        }
        try {
            val rest = restClient(client)
            val first = rest.searchMusic("Song") as TypeTubeApiResult.Failure
            assertThat(first.error.kind).isEqualTo(TypeTubeFailureKind.RATE_LIMITED)
            assertThat(first.error.retryAfterSeconds).isEqualTo(47L)
            val second = rest.searchMusic("Song") as TypeTubeApiResult.Failure
            assertThat(second.error.kind).isEqualTo(TypeTubeFailureKind.RATE_LIMITED)
            assertThat(calls.get()).isEqualTo(1)
        } finally {
            client.close()
        }
    }

    @Test
    fun `redirect response is rejected and never followed to an untrusted host`() = runTest {
        val calls = AtomicInteger()
        val client = httpClient { request ->
            calls.incrementAndGet()
            assertThat(request.url.host).isEqualTo("api.typetube.xyz")
            respond(
                content = "",
                status = HttpStatusCode.Found,
                headers = headersOf(HttpHeaders.Location, "https://evil.example/collect"),
            )
        }
        try {
            val result = restClient(client).fetchQuota() as TypeTubeApiResult.Failure
            assertThat(result.error.kind).isEqualTo(TypeTubeFailureKind.REDIRECT_BLOCKED)
            assertThat(calls.get()).isEqualTo(1)
        } finally {
            client.close()
        }
    }

    @Test
    fun `non-json and oversized success responses fail closed`() = runTest {
        val nonJson = httpClient {
            respond("<html>not json</html>", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
        }
        try {
            val result = restClient(nonJson).fetchQuota() as TypeTubeApiResult.Failure
            assertThat(result.error.kind).isEqualTo(TypeTubeFailureKind.INVALID_RESPONSE)
        } finally {
            nonJson.close()
        }

        val oversized = httpClient {
            respond(" ".repeat(1_048_577), HttpStatusCode.OK, jsonHeaders())
        }
        try {
            val result = restClient(oversized).fetchQuota() as TypeTubeApiResult.Failure
            assertThat(result.error.kind).isEqualTo(TypeTubeFailureKind.INVALID_RESPONSE)
            assertThat(result.error.message).contains("1 MiB")
        } finally {
            oversized.close()
        }
    }

    @Test
    fun `local budget exhaustion blocks request before the HTTP engine is called`() = runTest {
        var now = 1_735_689_600_000L
        val budget = TypeTubeRequestBudget.inMemoryForTest({ now })
        repeat(TypeTubeRequestBudget.DEFAULT_REQUESTS_PER_MINUTE) { budget.reserveRequest() }
        var calls = 0
        val client = httpClient {
            calls++
            respond(mediaResponse(), HttpStatusCode.OK, jsonHeaders())
        }
        try {
            val result = TypeTubeRestClient(client, FakeCredentialStore(), budget).searchMusic("Song")
                as TypeTubeApiResult.Failure
            assertThat(result.error.kind).isEqualTo(TypeTubeFailureKind.RATE_LIMITED)
            assertThat(calls).isEqualTo(0)
            now += 60_001L
            assertThat(TypeTubeRequestBudget.inMemoryForTest({ now }).reserveRequest())
                .isInstanceOf(TypeTubeBudgetDecision.Allowed::class.java)
        } finally {
            client.close()
        }
    }

    private fun httpClient(
        handler: suspend MockRequestHandleScope.(io.ktor.client.request.HttpRequestData) -> io.ktor.client.request.HttpResponseData,
    ): HttpClient = HttpClient(MockEngine { request -> handler(request) }) {
            expectSuccess = false
            followRedirects = false
        }

    private fun restClient(client: HttpClient): TypeTubeRestClient = TypeTubeRestClient(
        httpClient = client,
        credentialStore = FakeCredentialStore(),
        budget = TypeTubeRequestBudget.inMemoryForTest({ 1_735_689_600_000L }),
    )

    private fun jsonHeaders() = headersOf(HttpHeaders.ContentType, "application/json; charset=utf-8")

    private fun mediaResponse() = """{
      "success":true,
      "data":{
        "id":"media-id",
        "platform":"YouTube Music",
        "title":"Tum Hi Ho",
        "artist":"Arijit Singh",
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

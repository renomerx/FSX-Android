/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.provider.typetube

import com.google.common.truth.Truth.assertThat
import dev.renomerx.fsx.core.provider.TypeTubeSourceUrlPolicy
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Test

class TypeTubeJsonContractTest {
    @Test
    fun `SDK media fields are mapped without fabricating duration artist or download permission`() {
        val root = TypeTubeJsonContract.parseRoot(
            """{
              "success": true,
              "data": {
                "id": "track-42",
                "platform": "YouTube Music",
                "title": "कसूर",
                "artist": "Prateek Kuhad",
                "artists": ["Prateek Kuhad", "Featured Artist"],
                "album": "The Way That Lovers Do",
                "uploader": "Label Channel",
                "duration": 224,
                "url": "https://music.example/track/42",
                "thumbnail": "https://images.example/cover.jpg",
                "bestAudio": {"itag": 251, "bitrate": 160000, "mimeType": "audio/webm", "url": "https://cdn.example/audio?sig=signed"},
                "audioStreams": [
                  {"itag": 251, "bitrate": 160000, "mimeType": "audio/webm", "url": "https://cdn.example/audio?sig=signed", "quality": "high"},
                  {"itag": 18, "bitrate": 128000, "mimeType": "video/mp4", "url": "https://cdn.example/video"},
                  {"itag": 140, "bitrate": 128000, "mimeType": "audio/mp4", "url": "http://cdn.example/insecure"}
                ]
              }
            }""",
        )!!
        val payload = TypeTubeJsonContract.unwrapData(root)!!
        val result = TypeTubeJsonContract.music(payload) as TypeTubeApiResult.Success<TypeTubeMusicItem>
        val item = result.value

        assertThat(item.title).isEqualTo("कसूर")
        assertThat(item.artist).isEqualTo("Prateek Kuhad")
        assertThat(item.uploader).isEqualTo("Label Channel")
        assertThat(item.platform).isEqualTo("YouTube Music")
        assertThat(item.externalUrl).isEqualTo("https://music.example/track/42")
        assertThat(item.audioStreams).hasSize(1)
        assertThat(item.audioStreams.single().mimeType).isEqualTo("audio/webm")
        assertThat(item.audioStreams.single().url).contains("sig=signed")
        // duration is not placed in the model because the SDK type has no documented unit.
    }

    @Test
    fun `parser rejects missing required SDK fields and oversized or unsafe media urls`() {
        val missing = TypeTubeJsonContract.parseRoot("""{"id":"1","title":"Song","platform":"YouTube Music"}""")!!
        val missingResult = TypeTubeJsonContract.music(missing)
        assertThat(missingResult).isInstanceOf(TypeTubeApiResult.Failure::class.java)

        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("http://cdn.example/audio")).isNull()
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://user:pass@cdn.example/audio")).isNull()
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://127.0.0.1/audio")).isNull()
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://192.168.1.2/audio")).isNull()
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://[::1]/audio")).isNull()
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://2130706433/audio")).isNull()
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://0x7f000001/audio")).isNull()
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://100.64.0.1/audio")).isNull()
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://0.1.2.3/audio")).isNull()
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://198.18.0.1/audio")).isNull()
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://[fc00::1]/audio")).isNull()
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://[2001:db8::1]/audio")).isNull()
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://router/audio")).isNull()
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://localhost/audio")).isNull()
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://cdn.example:8443/audio")).isNull()
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://8.8.8.8/audio")).isNotNull()
    }

    @Test
    fun `quota parser exposes typed account fields but does not infer opaque quota objects`() {
        val data = TypeTubeJsonContract.parseRoot(
            """{
              "id":"account-id",
              "name":"User",
              "tier":"standard",
              "status":"active",
              "plan":{"name":"free","expiry":null},
              "scopes":["music:read"],
              "quota":{"remaining":9999,"daily":123456},
              "quotaStatus":{"remaining":123456}
            }""",
        )!!
        val budget = TypeTubeBudgetSnapshot(
            minuteLimit = 20,
            minuteRemaining = 19,
            minuteResetAfterSeconds = null,
            dailyLimit = 750,
            dailyRemaining = 749,
        )
        val result = TypeTubeJsonContract.quota(data, TypeTubeRateLimitSnapshot(), budget)
            as TypeTubeApiResult.Success<TypeTubeQuotaSnapshot>

        assertThat(result.value.tier).isEqualTo("standard")
        assertThat(result.value.status).isEqualTo("active")
        assertThat(result.value.plan).isEqualTo("free")
        assertThat(result.value.scopes).containsExactly("music:read")
        assertThat(result.value.localBudget?.dailyRemaining).isEqualTo(749)
        assertThat(result.value.localBudget?.serverDailyRemaining).isNull()
        assertThat(result.value.serverDailyQuotaDetailsUnmapped).isTrue()
    }

    @Test
    fun `error parser redacts keys and signed URLs and preserves retry after`() {
        val credential = TypeTubeCredential.ByokApiKey.create("secret123")
        val root = TypeTubeJsonContract.parseRoot(
            """{"success":false,"error":{"code":"TOO_MANY_REQUESTS","status":429,"message":"Key secret123 at https://cdn.example/audio?sig=secret123","retryAfter":37}}""",
        )
        val failure = TypeTubeJsonContract.error(
            root = root,
            httpStatus = 429,
            rateLimit = TypeTubeRateLimitSnapshot(retryAfterSeconds = 25),
            credential = credential,
        )
        assertThat(failure.kind).isEqualTo(TypeTubeFailureKind.RATE_LIMITED)
        assertThat(failure.retryAfterSeconds).isEqualTo(37L)
        assertThat(failure.message).doesNotContain("secret123")
        assertThat(failure.message).doesNotContain("cdn.example")

        val longRetry = TypeTubeJsonContract.error(
            root = TypeTubeJsonContract.parseRoot("""{"error":{"status":429,"retryAfter":9223372036854775807}}"""),
            httpStatus = 429,
            rateLimit = TypeTubeRateLimitSnapshot(),
            credential = null,
        )
        assertThat(longRetry.retryAfterSeconds).isEqualTo(TypeTubeRequestBudget.MAX_SERVER_DELAY_SECONDS)
    }

    @Test
    fun `failure envelope and data wrapper parse only JSON objects`() {
        val root = TypeTubeJsonContract.parseRoot("""{"ok":true,"data":{"id":"x"}}""")!!
        assertThat(TypeTubeJsonContract.isFailureEnvelope(root)).isFalse()
        assertThat(TypeTubeJsonContract.unwrapData(root)).isInstanceOf(JsonObject::class.java)
        assertThat(TypeTubeJsonContract.parseRoot("<html>not json</html>")).isNull()
        assertThat(TypeTubeJsonContract.isFailureEnvelope(
            TypeTubeJsonContract.parseRoot("""{"success":false}""")!!,
        )).isTrue()
    }
}

/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.extractor

import com.google.common.truth.Truth.assertThat
import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.provider.TrackResolutionState
import org.junit.jupiter.api.Test

class YtDlpOutputParserTest {

    @Test
    fun `parses single media JSON and prioritizes audio-only formats`() {
        val sampleJson = """
            {
              "id": "dQw4w9WgXcQ",
              "title": "Never Gonna Give You Up (Official Music Video)",
              "track": "Never Gonna Give You Up",
              "artist": "Rick Astley",
              "album": "Whenever You Need Somebody",
              "duration": 213.0,
              "release_year": 1987,
              "webpage_url": "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
              "extractor_key": "Youtube",
              "thumbnail": "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg",
              "formats": [
                {
                  "format_id": "sb0",
                  "ext": "mhtml",
                  "acodec": "none",
                  "vcodec": "none",
                  "url": "https://i.ytimg.com/sb/dQw4w9WgXcQ/storyboard.mhtml"
                },
                {
                  "format_id": "251",
                  "ext": "webm",
                  "acodec": "opus",
                  "vcodec": "none",
                  "abr": 160.2,
                  "asr": 48000,
                  "filesize": 3910000,
                  "url": "https://rr1---sn.googlevideo.com/videoplayback?mime=audio%2Fwebm"
                },
                {
                  "format_id": "140",
                  "ext": "m4a",
                  "acodec": "mp4a.40.2",
                  "vcodec": "none",
                  "abr": 128.1,
                  "asr": 44100,
                  "filesize": 3450000,
                  "url": "https://rr1---sn.googlevideo.com/videoplayback?mime=audio%2Fmp4"
                }
              ]
            }
        """.trimIndent()

        val parsed = YtDlpOutputParser.parseSingleOrPlaylistJson(sampleJson)
        assertThat(parsed).hasSize(1)
        val track = parsed.first()
        assertThat(track.provider).isEqualTo(ProviderType.EXTRACTOR)
        assertThat(track.title).isEqualTo("Never Gonna Give You Up")
        assertThat(track.artist).isEqualTo("Rick Astley")
        assertThat(track.canDownload).isTrue()
        assertThat(track.supportsOnlinePlayback).isTrue()
        assertThat(track.resolutionState).isEqualTo(TrackResolutionState.DOWNLOAD_READY)
        assertThat(track.availableFormats).hasSize(2)
        // Best stream in m4a/opus order: both present, storyboard ignored
        assertThat(track.availableFormats.map { it.format }).containsExactly("opus", "m4a")

        val streamLow = YtDlpOutputParser.selectBestStreamFromJson(sampleJson, "can1", preferLowBitrate = true)
        assertThat(streamLow).isNotNull()
        assertThat(streamLow!!.formatId).isEqualTo("140")
        assertThat(streamLow.bitrateKbps).isEqualTo(128)
    }

    @Test
    fun `parses flat search entries and filters invalid URLs cleanly`() {
        val searchJson = """
            {
              "entries": [
                {
                  "id": "abc123xyz00",
                  "title": "Tum Hi Ho",
                  "uploader": "Arijit Singh - Topic",
                  "duration": 262.0,
                  "webpage_url": "https://www.youtube.com/watch?v=abc123xyz00",
                  "extractor_key": "Youtube"
                }
              ]
            }
        """.trimIndent()

        val list = YtDlpOutputParser.parseSingleOrPlaylistJson(searchJson)
        assertThat(list).hasSize(1)
        assertThat(list.first().artist).isEqualTo("Arijit Singh")
        assertThat(list.first().extractorTargetUrl).isEqualTo("https://www.youtube.com/watch?v=abc123xyz00")

        assertThat(YtDlpOutputParser.validateSafeHttpsUrl("http://127.0.0.1/test")).isNull()
        assertThat(YtDlpOutputParser.validateSafeHttpsUrl("file:///etc/passwd")).isNull()
        assertThat(YtDlpOutputParser.validateSafeHttpsUrl("https://www.youtube.com/watch?v=dQw4w9WgXcQ")).isNotNull()
    }

    @Test
    fun `parses progress lines and classifies runtime errors accurately`() {
        val p = YtDlpOutputParser.parseProgressLine(
            "[download]  42.5% of ~  4.00MiB at  1.00MiB/s ETA 00:02",
            42.5f,
            2L,
        )
        assertThat(p).isNotNull()
        assertThat(p!!.fraction).isWithin(0.01f).of(0.425f)
        assertThat(p.totalBytes).isEqualTo(4L * 1024L * 1024L)
        assertThat(p.speedBps).isEqualTo(1024L * 1024L)
        assertThat(p.etaSeconds).isEqualTo(2)

        assertThat(YtDlpOutputParser.classifyYtDlpError("ERROR: Sign in to confirm you're not a bot").first)
            .isEqualTo(ErrorCode.CHALLENGE_REQUIRED)
        assertThat(YtDlpOutputParser.classifyYtDlpError("HTTP Error 429: Too Many Requests").first)
            .isEqualTo(ErrorCode.RATE_LIMITED)
        assertThat(YtDlpOutputParser.classifyYtDlpError("ERROR: Video unavailable").first)
            .isEqualTo(ErrorCode.FILE_NOT_FOUND)
        assertThat(YtDlpOutputParser.classifyYtDlpError("ERROR: DRM protected content cannot be downloaded").first)
            .isEqualTo(ErrorCode.UNSUPPORTED_TRACK)
        assertThat(YtDlpOutputParser.classifyYtDlpError("ERROR: HTTP Error 403: Forbidden").first)
            .isEqualTo(ErrorCode.UNAUTHORIZED)
        assertThat(YtDlpOutputParser.classifyYtDlpError("Socket timed out after 15 seconds").first)
            .isEqualTo(ErrorCode.TIMEOUT)
    }

    @Test
    fun `classifies embedded Python hostname resolution failure as retryable network failure`() {
        val stderr = """ERROR: Unable to download API page: [Errno 7] No address associated with hostname (caused by TransportError('https://api.example.net/v1/search?token=private'))"""
        val (code, message) = YtDlpOutputParser.classifyYtDlpError(stderr, exitCode = 1)

        assertThat(code).isEqualTo(ErrorCode.NETWORK_ERROR)
        assertThat(message).contains("DNS")
        assertThat(YtDlpOutputParser.isDnsResolutionFailure(stderr)).isTrue()
        assertThat(YtDlpOutputParser.networkFailureKind(stderr)).isEqualTo("DNS_RESOLUTION")
        assertThat(YtDlpOutputParser.isTransientNetworkFailure(message)).isTrue()
        assertThat(YtDlpOutputParser.extractHostname(stderr)).isEqualTo("api.example.net")
        assertThat(YtDlpOutputParser.isTransientNetworkFailure("TLS certificate validation failed")).isFalse()
        assertThat(ManagedSubprocessRunner.sanitizeForLogs(stderr)).doesNotContain("private")
    }

    @Test
    fun `extracts only hostname from process URL and ignores malformed host fragments`() {
        assertThat(YtDlpOutputParser.extractHostname("Could not resolve https://cdn.example.org:8443/audio?sig=secret"))
            .isEqualTo("cdn.example.org")
        assertThat(YtDlpOutputParser.extractHostname("No URL included in resolver output")).isNull()
        assertThat(ManagedSubprocessRunner.sanitizeHostname("EXAMPLE.org.")).isEqualTo("example.org")
        assertThat(ManagedSubprocessRunner.sanitizeHostname("https://example.org/private?token=x")).isNull()
    }

    @Test
    fun `distinguishes empty output malformed output empty search null entries and ndjson`() {
        assertThat(YtDlpOutputParser.parseStructuredOutput("   "))
            .isInstanceOf(YtDlpParseOutcome.EmptyOutput::class.java)
        assertThat(YtDlpOutputParser.parseStructuredOutput("{not valid json"))
            .isInstanceOf(YtDlpParseOutcome.MalformedOutput::class.java)
        assertThat(YtDlpOutputParser.parseStructuredOutput("""{"entries":[null, null]}"""))
            .isInstanceOf(YtDlpParseOutcome.EmptySearch::class.java)

        val ndjson = """
            {"id":"id1","title":"Ruposh","uploader":"Geo Entertainment","duration":245,"webpage_url":"https://www.youtube.com/watch?v=abcdefghijk","extractor_key":"Youtube"}
            null
            {"id":"id2","title":"Kalyani","track":"Kalyani","artist":"Classical Ensemble","webpage_url":"https://www.youtube.com/watch?v=lmnopqrstuv","extractor_key":"Youtube","formats":[{"format_id":"140","ext":"m4a","acodec":"mp4a.40.2","vcodec":"none","abr":128,"url":"https://cdn.example.com/kalyani.m4a"}]}
        """.trimIndent()
        val outcome = YtDlpOutputParser.parseStructuredOutput(ndjson)
        assertThat(outcome).isInstanceOf(YtDlpParseOutcome.Parsed::class.java)
        val parsed = outcome as YtDlpParseOutcome.Parsed
        assertThat(parsed.tracks).hasSize(2)
        // First candidate has webpage_url only -> UNINSPECTED_CANDIDATE, not fabricated DOWNLOAD_READY!
        val flatCandidate = parsed.tracks[0]
        assertThat(flatCandidate.resolutionState).isEqualTo(TrackResolutionState.UNINSPECTED_CANDIDATE)
        assertThat(flatCandidate.canDownload).isFalse()
        assertThat(flatCandidate.uploaderName).isEqualTo("Geo Entertainment")
        assertThat(flatCandidate.metadataSource).isEqualTo("uploader_channel")
        // Second candidate has verified format URL -> DOWNLOAD_READY
        val inspectedCandidate = parsed.tracks[1]
        assertThat(inspectedCandidate.resolutionState).isEqualTo(TrackResolutionState.DOWNLOAD_READY)
        assertThat(inspectedCandidate.canDownload).isTrue()
        assertThat(inspectedCandidate.metadataSource).isEqualTo("verified_artist")
    }

    @Test
    fun `preserves sanitized authorized http headers from selected stream format`() {
        val json = """
            {
              "id": "hdrTest1",
              "title": "Public Audio",
              "artist": "Open Artist",
              "webpage_url": "https://example.org/watch?v=1",
              "http_headers": {
                "User-Agent": "FSX-Test/1.0",
                "Referer": "https://example.org/"
              },
              "formats": [
                {
                  "format_id": "251",
                  "ext": "webm",
                  "acodec": "opus",
                  "vcodec": "none",
                  "abr": 160,
                  "url": "https://cdn.example.org/audio.webm"
                }
              ]
            }
        """.trimIndent()
        val stream = YtDlpOutputParser.selectBestStreamFromJson(json, "canon-1")
        assertThat(stream).isNotNull()
        assertThat(stream!!.httpHeaders["User-Agent"]).isEqualTo("FSX-Test/1.0")
        assertThat(stream.httpHeaders["Referer"]).isEqualTo("https://example.org/")
    }
}

/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.provider

import dev.renomerx.fsx.core.common.extensions.normalizeForSearch
import kotlin.math.abs

enum class MatchConfidence {
    EXACT_ISRC,
    HIGH,
    MEDIUM,
    LOW,
    CANDIDATE_UNCERTAIN,
    REJECTED,
    UNVERIFIED,
}

data class TrackQuery(
    val title: String,
    val artist: String,
    val album: String? = null,
    val durationMs: Long? = null,
    val isrc: String? = null,
    val spotifyTrackId: String? = null,
    val preferExplicit: Boolean? = null,
)

data class TrackMatchResult(
    val candidate: RemoteTrack,
    val confidence: MatchConfidence,
    val score: Float,
    val reasons: List<String>,
)

/**
 * Unicode-aware deterministic metadata normalizer and candidate matcher that separates
 * verified recordings from alternate versions (remixes, covers, live recordings,
 * slowed/sped-up edits, karaoke/instrumental versions, clean/explicit/remastered variants).
 */
object TrackMatcher {

    private enum class VersionMarker(val pattern: Regex, val label: String, val hardMismatch: Boolean) {
        REMIX(Regex("\\b(remix|rework|bootleg|edit|vip|club mix|dub|mashup|lofi)\\b", RegexOption.IGNORE_CASE), "remix", true),
        LIVE(Regex("\\b(live|concert|unplugged|session|tour)\\b", RegexOption.IGNORE_CASE), "live", true),
        COVER(Regex("\\b(cover|tribute|in the style of)\\b", RegexOption.IGNORE_CASE), "cover", true),
        ACOUSTIC(Regex("\\b(acoustic|piano version|stripped)\\b", RegexOption.IGNORE_CASE), "acoustic", true),
        INSTRUMENTAL(Regex("\\b(instrumental|karaoke|backing track|minus one)\\b", RegexOption.IGNORE_CASE), "instrumental", true),
        TEMPO_MOD(Regex("\\b(sped up|slowed|reverb|nightcore|8d|bass boosted)\\b", RegexOption.IGNORE_CASE), "tempo_mod", true),
        REMASTERED(Regex("\\b(remaster(?:ed)?(?:\\s+\\d{4})?)\\b", RegexOption.IGNORE_CASE), "remastered", false),
        RADIO_EDIT(Regex("\\b(radio edit|single version)\\b", RegexOption.IGNORE_CASE), "radio_edit", false),
    }

    private val VIDEO_NOISE_REGEX = Regex(
        "\\s*[\\[(](official\\s*(audio|video|music video|lyric video|visualizer)?|hd|hq|4k|lyrics?|audio|full\\s*song|video\\s*song)[)\\]]",
        RegexOption.IGNORE_CASE,
    )
    private val FEAT_SEGMENT_REGEX = Regex("\\s*[\\[(]?(feat\\.?|ft\\.?|featuring)\\s+[^\\])]+([)\\]]|$)", RegexOption.IGNORE_CASE)
    private val CLEAN_TAG_REGEX = Regex("\\b(clean|censored|edited)\\b", RegexOption.IGNORE_CASE)
    private val EXPLICIT_TAG_REGEX = Regex("\\b(explicit|uncensored)\\b", RegexOption.IGNORE_CASE)
    private val UNICODE_PUNCT_REGEX = Regex("[^\\p{L}\\p{N}\\s]")
    private val MULTI_SPACE_REGEX = Regex("\\s+")

    data class NormalizedTitle(
        val core: String,
        val markers: Set<String>,
        val versionLabel: String,
        val isExplicitTagged: Boolean,
        val isCleanTagged: Boolean,
    )

    fun normalizeTrackTitle(raw: String): NormalizedTitle {
        val normalizedRaw = raw.normalizeForSearch()
        val isExplicit = EXPLICIT_TAG_REGEX.containsMatchIn(normalizedRaw)
        val isClean = CLEAN_TAG_REGEX.containsMatchIn(normalizedRaw)

        val noNoise = normalizedRaw
            .replace(VIDEO_NOISE_REGEX, " ")
            .replace(FEAT_SEGMENT_REGEX, " ")
            .trim()
        val markers = VersionMarker.entries
            .filter { it.pattern.containsMatchIn(noNoise) }
            .map { it.label }
            .toSet()

        var stripped = noNoise
        VersionMarker.entries.forEach { marker ->
            stripped = stripped
                .replace(Regex("\\s*[\\[(][^\\])]*${marker.pattern.pattern}[^\\])]*[)\\]]", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("\\s+-\\s+.*${marker.pattern.pattern}.*$", RegexOption.IGNORE_CASE), " ")
        }

        val core = stripped
            .replace(UNICODE_PUNCT_REGEX, " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
            .ifBlank {
                noNoise.replace(UNICODE_PUNCT_REGEX, " ").replace(MULTI_SPACE_REGEX, " ").trim()
            }

        val versionLabel = when {
            "remix" in markers -> "Remix"
            "live" in markers -> "Live"
            "cover" in markers -> "Cover"
            "acoustic" in markers -> "Acoustic"
            "instrumental" in markers -> "Instrumental"
            "tempo_mod" in markers -> "Alternate Edit"
            "remastered" in markers -> "Remastered"
            "radio_edit" in markers -> "Radio Edit"
            else -> "Original"
        }

        return NormalizedTitle(
            core = core,
            markers = markers,
            versionLabel = versionLabel,
            isExplicitTagged = isExplicit,
            isCleanTagged = isClean,
        )
    }

    fun normalizeArtist(raw: String): Set<String> =
        normalizeArtistCredits(raw).flatten().toSet()

    private fun normalizeArtistCredits(raw: String): List<Set<String>> {
        val base = raw.normalizeForSearch()
            .replace("&", " and ")
            .split(Regex("(,|\\band\\b|\\bfeat\\.?\\b|\\bft\\.?\\b|\\bfeaturing\\b|\\bx\\b|/|;|•)"))
            .map { it.replace(UNICODE_PUNCT_REGEX, " ").replace(MULTI_SPACE_REGEX, " ").trim() }
            .filter { it.isNotBlank() }

        return base.map { artist ->
            val variants = LinkedHashSet<String>()
            variants.add(artist)
            val collapsedInitials = artist.replace(Regex("\\b([\\p{L}])\\s+([\\p{L}])\\b"), "$1$2")
            if (collapsedInitials != artist) variants.add(collapsedInitials)
            val compact = artist.replace(" ", "")
            if (compact.length >= 4 && artist.contains(' ')) variants.add(compact)
            variants
        }
    }

    fun evaluate(query: TrackQuery, candidate: RemoteTrack): TrackMatchResult {
        val reasons = mutableListOf<String>()

        val querySpotifyId = query.spotifyTrackId?.trim()?.takeIf { it.isNotBlank() }
        val candSpotifyId = candidate.spotifyTrackId?.trim()?.takeIf { it.isNotBlank() }
        if (querySpotifyId != null && candSpotifyId != null && querySpotifyId == candSpotifyId) {
            reasons += "Exact Spotify Track ID match ($querySpotifyId)"
            val enriched = candidate.copy(
                score = 1.0f,
                matchConfidence = MatchConfidence.HIGH,
                recordingVersion = candidate.recordingVersion ?: normalizeTrackTitle(candidate.title).versionLabel,
            )
            return TrackMatchResult(enriched, MatchConfidence.HIGH, 1.0f, reasons)
        }

        val queryIsrc = query.isrc?.trim()?.uppercase()?.takeIf { it.isNotBlank() }
        val candIsrc = candidate.isrc?.trim()?.uppercase()?.takeIf { it.isNotBlank() }
        if (queryIsrc != null && candIsrc != null) {
            if (queryIsrc == candIsrc) {
                reasons += "Exact ISRC match ($queryIsrc)"
                val enriched = candidate.copy(
                    score = 1.0f,
                    matchConfidence = MatchConfidence.EXACT_ISRC,
                    recordingVersion = candidate.recordingVersion ?: normalizeTrackTitle(candidate.title).versionLabel,
                )
                return TrackMatchResult(enriched, MatchConfidence.EXACT_ISRC, 1.0f, reasons)
            } else {
                reasons += "ISRC mismatch ($candIsrc != $queryIsrc)"
                val enriched = candidate.copy(score = 0.05f, matchConfidence = MatchConfidence.REJECTED)
                return TrackMatchResult(enriched, MatchConfidence.REJECTED, 0.05f, reasons)
            }
        }

        val qTitle = normalizeTrackTitle(query.title)
        val cTitle = normalizeTrackTitle(candidate.title)
        val qArtists = normalizeArtistCredits(query.artist)
        val cArtists = normalizeArtistCredits(candidate.artist)

        val titleSimilarity = tokenJaccard(qTitle.core, cTitle.core)
        val artistSimilarity = artistOverlap(qArtists, cArtists)

        var score = (titleSimilarity * 0.55f) + (artistSimilarity * 0.35f)
        reasons += "Title overlap=${"%.2f".format(titleSimilarity)}, artist overlap=${"%.2f".format(artistSimilarity)}"

        // Alternate version protection: reject mismatches on remix/live/cover/karaoke/sped-up
        val unexpectedMarkers = cTitle.markers - qTitle.markers
        val missingMarkers = qTitle.markers - cTitle.markers
        val hardUnexpected = unexpectedMarkers.filter { lbl ->
            VersionMarker.entries.firstOrNull { it.label == lbl }?.hardMismatch == true
        }
        val hardMissing = missingMarkers.filter { lbl ->
            VersionMarker.entries.firstOrNull { it.label == lbl }?.hardMismatch == true
        }
        val softMismatch = (unexpectedMarkers + missingMarkers).any { lbl ->
            VersionMarker.entries.firstOrNull { it.label == lbl }?.hardMismatch == false
        }
        val hardVersionMismatch = hardUnexpected.isNotEmpty() || hardMissing.isNotEmpty()

        if (hardUnexpected.isNotEmpty()) {
            score -= 0.45f
            reasons += "Unexpected version markers: ${hardUnexpected.joinToString()}"
        }
        if (hardMissing.isNotEmpty()) {
            score -= 0.35f
            reasons += "Missing expected version markers: ${hardMissing.joinToString()}"
        }
        if (softMismatch) {
            score -= 0.08f
            reasons += "Variant edition difference (remaster/radio edit)"
        }

        // Clean vs explicit differentiation
        val explicitMismatch = when {
            query.preferExplicit == true && !candidate.explicit && cTitle.isCleanTagged -> true
            query.preferExplicit == false && (candidate.explicit || cTitle.isExplicitTagged) -> true
            qTitle.isCleanTagged && (candidate.explicit || cTitle.isExplicitTagged) -> true
            qTitle.isExplicitTagged && cTitle.isCleanTagged -> true
            else -> false
        }
        if (explicitMismatch) {
            score -= 0.15f
            reasons += "Explicit/Clean mismatch"
        }

        // Duration check (within 3s bonus, >15s penalty)
        var largeDurationMismatch = false
        if (query.durationMs != null && candidate.duration != null && query.durationMs > 0 && candidate.duration > 0) {
            val deltaMs = abs(query.durationMs - candidate.duration)
            when {
                deltaMs <= 3_000L -> {
                    score += 0.10f
                    reasons += "Duration delta ${deltaMs}ms (close)"
                }
                deltaMs <= 10_000L -> {
                    score += 0.03f
                }
                deltaMs > 15_000L -> {
                    score -= 0.25f
                    largeDurationMismatch = true
                    reasons += "Duration delta ${deltaMs}ms (mismatch)"
                }
            }
        }

        // Album confirmation bonus
        if (!query.album.isNullOrBlank() && !candidate.album.isNullOrBlank()) {
            val albumSim = tokenJaccard(
                query.album.normalizeForSearch().replace(UNICODE_PUNCT_REGEX, " ").replace(MULTI_SPACE_REGEX, " ").trim(),
                candidate.album.normalizeForSearch().replace(UNICODE_PUNCT_REGEX, " ").replace(MULTI_SPACE_REGEX, " ").trim(),
            )
            if (albumSim >= 0.7f) {
                score += 0.05f
                reasons += "Album match"
            }
        }

        val clamped = score.coerceIn(0f, 1f)
        val confidence = when {
            titleSimilarity < 0.35f || (artistSimilarity == 0f && qArtists.isNotEmpty()) -> MatchConfidence.REJECTED
            hardVersionMismatch && clamped < 0.7f -> MatchConfidence.REJECTED
            hardVersionMismatch || largeDurationMismatch || explicitMismatch -> MatchConfidence.CANDIDATE_UNCERTAIN
            clamped >= 0.85f && !softMismatch -> MatchConfidence.HIGH
            clamped >= 0.65f -> MatchConfidence.MEDIUM
            clamped >= 0.45f -> MatchConfidence.LOW
            else -> MatchConfidence.CANDIDATE_UNCERTAIN
        }

        val enriched = candidate.copy(
            score = clamped,
            matchConfidence = confidence,
            recordingVersion = candidate.recordingVersion ?: cTitle.versionLabel,
        )
        return TrackMatchResult(enriched, confidence, clamped, reasons)
    }

    fun rankAndFilter(
        query: TrackQuery,
        candidates: List<RemoteTrack>,
        includeUncertain: Boolean = true,
    ): List<TrackMatchResult> {
        return candidates
            .map { evaluate(query, it) }
            .filter { result ->
                result.confidence != MatchConfidence.REJECTED &&
                    (includeUncertain || (result.confidence != MatchConfidence.CANDIDATE_UNCERTAIN && result.confidence != MatchConfidence.LOW))
            }
            .sortedWith(
                compareByDescending<TrackMatchResult> { it.confidence == MatchConfidence.EXACT_ISRC }
                    .thenByDescending { it.confidence == MatchConfidence.HIGH }
                    .thenByDescending { it.score }
                    .thenByDescending { it.candidate.canDownload }
            )
    }

    private fun tokenJaccard(a: String, b: String): Float {
        if (a.isBlank() || b.isBlank()) return 0f
        if (a == b) return 1f
        val tokensA = a.split(' ').filter { it.isNotBlank() }.toSet()
        val tokensB = b.split(' ').filter { it.isNotBlank() }.toSet()
        if (tokensA.isEmpty() || tokensB.isEmpty()) return 0f
        val intersection = tokensA.intersect(tokensB).size
        val union = tokensA.union(tokensB).size
        return intersection.toFloat() / union.toFloat()
    }

    private fun artistOverlap(a: List<Set<String>>, b: List<Set<String>>): Float {
        if (a.isEmpty() || b.isEmpty()) return 0f
        var matchedCredits = 0
        for (qa in a) {
            if (b.any { cb -> qa.intersect(cb).isNotEmpty() }) {
                matchedCredits++
            }
        }
        if (matchedCredits > 0) {
            return (matchedCredits.toFloat() / minOf(a.size, b.size).toFloat()).coerceIn(0f, 1f)
        }
        val flatA = a.flatten()
        val flatB = b.flatten()
        val hasPartial = flatA.any { qa -> flatB.any { ca -> qa.contains(ca) || ca.contains(qa) } }
        return if (hasPartial) 0.7f else 0f
    }
}

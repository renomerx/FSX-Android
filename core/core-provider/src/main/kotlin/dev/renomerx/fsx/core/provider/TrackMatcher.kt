/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.provider

import dev.renomerx.fsx.core.common.extensions.normalizeForSearch
import java.text.Normalizer
import kotlin.math.abs

enum class MatchConfidence {
    EXACT_ISRC,
    EXACT_ID,
    HIGH,
    MEDIUM,
    LOW,
    CANDIDATE_UNCERTAIN,
    REJECTED,
    UNVERIFIED,
}

data class TrackMatchWeights(
    val titleWeight: Float = 0.48f,
    val artistWeight: Float = 0.34f,
    val durationWeight: Float = 0.12f,
    val albumWeight: Float = 0.06f,
) {
    init {
        require(titleWeight >= 0f && artistWeight >= 0f && durationWeight >= 0f && albumWeight >= 0f)
    }
}

data class TrackQuery(
    val title: String,
    val artist: String,
    val album: String? = null,
    val durationMs: Long? = null,
    val releaseYear: Int? = null,
    val isrc: String? = null,
    val spotifyTrackId: String? = null,
    val itunesTrackId: String? = null,
    val preferExplicit: Boolean? = null,
)

data class TrackMatchResult(
    val candidate: RemoteTrack,
    val confidence: MatchConfidence,
    val score: Float,
    val reasons: List<String>,
)

/**
 * Precision Unicode-aware metadata normalizer & deterministic recording matcher.
 *
 * - Separates verified identifiers (ISRC, Spotify Track ID, Catalog ID) from fuzzy text scores.
 * - Preserves Devanagari, Gurmukhi, Arabic/Urdu, Bengali, Latin diacritics, and CJK scripts
 *   while folding accents/transliteration aliases ONLY during internal similarity scoring.
 * - Rejects 30-second preview clips when matching full-length tracks.
 * - Isolates remixes, live recordings, covers, karaoke/instrumentals, and sped-up/slowed edits
 *   from original studio recordings unless explicitly requested.
 * - Never treats an unverified uploader/channel name alone as authoritative artist proof.
 */
object TrackMatcher {

    private enum class VersionMarker(val pattern: Regex, val label: String, val hardMismatch: Boolean) {
        REMIX(Regex("\\b(remix|rework|bootleg|edit|vip|club mix|dub|mashup|lofi|lo-fi)\\b", RegexOption.IGNORE_CASE), "remix", true),
        LIVE(Regex("\\b(live|concert|unplugged|session|tour)\\b", RegexOption.IGNORE_CASE), "live", true),
        COVER(Regex("\\b(cover|tribute|in the style of)\\b", RegexOption.IGNORE_CASE), "cover", true),
        ACOUSTIC(Regex("\\b(acoustic|piano version|stripped)\\b", RegexOption.IGNORE_CASE), "acoustic", true),
        INSTRUMENTAL(Regex("\\b(instrumental|karaoke|backing track|minus one)\\b", RegexOption.IGNORE_CASE), "instrumental", true),
        TEMPO_MOD(Regex("\\b(sped up|slowed|reverb|nightcore|8d|bass boosted)\\b", RegexOption.IGNORE_CASE), "tempo_mod", true),
        REMASTERED(Regex("\\b(remaster(?:ed)?(?:\\s+\\d{4})?)\\b", RegexOption.IGNORE_CASE), "remastered", false),
        RADIO_EDIT(Regex("\\b(radio edit|single version|album version)\\b", RegexOption.IGNORE_CASE), "radio_edit", false),
    }

    private val VIDEO_NOISE_REGEX = Regex(
        "\\s*[\\[(](official\\s*(audio|video|music video|lyric video|visualizer)?|hd|hq|4k|lyrics?|audio|full\\s*song|video\\s*song|mv)[)\\]]",
        RegexOption.IGNORE_CASE,
    )
    private val FEAT_SEGMENT_REGEX = Regex("\\s*[\\[(]?(feat\\.?|ft\\.?|featuring)\\s+[^\\])]+([)\\]]|$)", RegexOption.IGNORE_CASE)
    private val CLEAN_TAG_REGEX = Regex("\\b(clean|censored|edited)\\b", RegexOption.IGNORE_CASE)
    private val EXPLICIT_TAG_REGEX = Regex("\\b(explicit|uncensored)\\b", RegexOption.IGNORE_CASE)
    private val UNICODE_PUNCT_REGEX = Regex("[^\\p{L}\\p{N}\\s]")
    private val DIACRITICS_REGEX = Regex("\\p{M}+")
    private val MULTI_SPACE_REGEX = Regex("\\s+")

    // Common Latin alias / phonetic equivalence tokens for multi-script search
    private val TRANSLITERATION_EQUIVALENTS = mapOf(
        "तुम" to "tum", "ही" to "hi", "हो" to "ho",
        "अरिजीत" to "arijit", "सिंह" to "singh",
        "केसरिया" to "kesariya", "आशिकी" to "aashiqui",
        "शुभ" to "shubh", "कल्याणी" to "kalyani",
        "रूपोश" to "ruposh", "রুপোশ" to "ruposh",
        "কল্যাণী" to "kalyani",
        "দিল" to "dil", "তুমি" to "tumi",
    )

    data class NormalizedTitle(
        val core: String,
        val foldedCore: String,
        val markers: Set<String>,
        val versionLabel: String,
        val isExplicitTagged: Boolean,
        val isCleanTagged: Boolean,
    )

    fun foldForComparison(input: String): String {
        val nfd = Normalizer.normalize(input, Normalizer.Form.NFD)
        val noMarks = nfd.replace(DIACRITICS_REGEX, "")
        val tokens = noMarks.lowercase().split(' ').map { token ->
            TRANSLITERATION_EQUIVALENTS[token] ?: token
        }
        return tokens.joinToString(" ").replace(MULTI_SPACE_REGEX, " ").trim()
    }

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
            foldedCore = foldForComparison(core),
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
            .filter { it.isNotBlank() && it != "unknown artist" }

        return base.map { artist ->
            val variants = LinkedHashSet<String>()
            variants.add(artist)
            val folded = foldForComparison(artist)
            if (folded.isNotBlank()) variants.add(folded)
            val collapsedInitials = artist.replace(Regex("\\b([\\p{L}])\\s+([\\p{L}])\\b"), "$1$2")
            if (collapsedInitials != artist) variants.add(collapsedInitials)
            val compact = folded.replace(" ", "")
            if (compact.length >= 4 && folded.contains(' ')) variants.add(compact)
            variants
        }
    }

    fun evaluate(
        query: TrackQuery,
        candidate: RemoteTrack,
        weights: TrackMatchWeights = TrackMatchWeights(),
    ): TrackMatchResult {
        val reasons = mutableListOf<String>()

        // Strict preview rejection: never treat a 30s catalog preview as a full recording match
        if (candidate.isPreviewOnly ||
            (query.durationMs != null && query.durationMs >= 60_000L &&
                candidate.duration != null && candidate.duration in 15_000L..35_000L)
        ) {
            reasons += "Rejected 30s preview clip against full-length recording"
            val rejected = candidate.copy(score = 0.0f, matchConfidence = MatchConfidence.REJECTED)
            return TrackMatchResult(rejected, MatchConfidence.REJECTED, 0.0f, reasons)
        }

        // 1. Authoritative Identifier Precedence: ISRC > Spotify ID > iTunes Track ID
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
                val rejected = candidate.copy(score = 0.05f, matchConfidence = MatchConfidence.REJECTED)
                return TrackMatchResult(rejected, MatchConfidence.REJECTED, 0.05f, reasons)
            }
        }

        val querySpotifyId = query.spotifyTrackId?.trim()?.takeIf { it.isNotBlank() }
        val candSpotifyId = candidate.spotifyTrackId?.trim()?.takeIf { it.isNotBlank() }
        if (querySpotifyId != null && candSpotifyId != null && querySpotifyId == candSpotifyId) {
            reasons += "Exact Spotify Track ID ($querySpotifyId)"
            val enriched = candidate.copy(
                score = 1.0f,
                matchConfidence = MatchConfidence.EXACT_ID,
                recordingVersion = candidate.recordingVersion ?: normalizeTrackTitle(candidate.title).versionLabel,
            )
            return TrackMatchResult(enriched, MatchConfidence.EXACT_ID, 1.0f, reasons)
        }

        val queryItunesId = query.itunesTrackId?.trim()?.takeIf { it.isNotBlank() }
        val candItunesId = candidate.itunesTrackId?.trim()?.takeIf { it.isNotBlank() }
        if (queryItunesId != null && candItunesId != null && queryItunesId == candItunesId) {
            reasons += "Exact iTunes Catalog ID ($queryItunesId)"
            val enriched = candidate.copy(
                score = 1.0f,
                matchConfidence = MatchConfidence.EXACT_ID,
                recordingVersion = candidate.recordingVersion ?: normalizeTrackTitle(candidate.title).versionLabel,
            )
            return TrackMatchResult(enriched, MatchConfidence.EXACT_ID, 1.0f, reasons)
        }

        // 2. Multi-signal normalized scoring with configurable weights
        val qTitle = normalizeTrackTitle(query.title)
        val cTitle = normalizeTrackTitle(candidate.title)
        val qArtists = normalizeArtistCredits(query.artist)
        val candArtistPool = buildString {
            append(candidate.artist)
            if (candidate.contributingArtists.isNotEmpty()) {
                append(", ")
                append(candidate.contributingArtists.joinToString(", "))
            }
        }
        val cArtists = normalizeArtistCredits(candArtistPool)
        val isUploaderOnlyArtist = candidate.metadataSource == "uploader_channel"

        // Handle combined titles like "Artist - Song Title" on media platforms
        val titleSimDirect = maxOf(
            tokenJaccard(qTitle.core, cTitle.core),
            tokenJaccard(qTitle.foldedCore, cTitle.foldedCore),
        )
        val titleContainsQuery = qTitle.foldedCore.length >= 3 &&
            cTitle.foldedCore.contains(qTitle.foldedCore) &&
            qArtists.flatten().any { qa -> cTitle.foldedCore.contains(qa) || candArtistPool.lowercase().contains(qa) }
        val titleSimilarity = if (titleContainsQuery) maxOf(titleSimDirect, 0.85f) else titleSimDirect

        val rawArtistSim = if (qArtists.isEmpty()) 0.85f else artistOverlap(qArtists, cArtists)
        val artistMentionedInTitle = qArtists.isNotEmpty() && qArtists.any { group ->
            group.any { tok -> tok.length >= 3 && cTitle.foldedCore.contains(tok) }
        }
        val effectiveArtistSim = when {
            qArtists.isEmpty() -> 0.85f
            rawArtistSim > 0f -> if (isUploaderOnlyArtist) rawArtistSim * 0.85f else rawArtistSim
            artistMentionedInTitle -> 0.72f
            isUploaderOnlyArtist -> 0.35f // Channel/uploader differs from artist (e.g., record label channel) — treat as uncertain, never auto-confirm or auto-reject
            else -> 0f
        }

        var activeWeightSum = weights.titleWeight + weights.artistWeight
        var weightedScore = (titleSimilarity * weights.titleWeight) + (effectiveArtistSim * weights.artistWeight)
        reasons += buildString {
            append("Title=${"%.2f".format(titleSimilarity)}, Artist=${"%.2f".format(effectiveArtistSim)}")
            if (isUploaderOnlyArtist) append(" (uploader-only)")
        }

        // Duration scoring & mismatch guard
        var largeDurationMismatch = false
        var closeDurationMatch = false
        if (query.durationMs != null && candidate.duration != null && query.durationMs > 0 && candidate.duration > 0) {
            activeWeightSum += weights.durationWeight
            val deltaMs = abs(query.durationMs - candidate.duration)
            when {
                deltaMs <= 4_000L -> {
                    weightedScore += weights.durationWeight
                    closeDurationMatch = true
                    reasons += "Duration Δ=${deltaMs}ms"
                }
                deltaMs <= 12_000L -> {
                    weightedScore += weights.durationWeight * 0.5f
                }
                deltaMs > 15_000L -> {
                    largeDurationMismatch = true
                    reasons += "Duration mismatch Δ=${deltaMs / 1000}s"
                }
            }
        }

        // Album scoring
        if (!query.album.isNullOrBlank() && !candidate.album.isNullOrBlank()) {
            activeWeightSum += weights.albumWeight
            val albumSim = tokenJaccard(
                foldForComparison(query.album.normalizeForSearch().replace(UNICODE_PUNCT_REGEX, " ").replace(MULTI_SPACE_REGEX, " ")),
                foldForComparison(candidate.album.normalizeForSearch().replace(UNICODE_PUNCT_REGEX, " ").replace(MULTI_SPACE_REGEX, " ")),
            )
            weightedScore += weights.albumWeight * albumSim
            if (albumSim >= 0.7f) reasons += "Album match"
        }

        var normalizedScore = if (activeWeightSum > 0f) weightedScore / activeWeightSum else 0f

        // 3. Version & edition isolation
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
            normalizedScore -= 0.45f
            reasons += "Unexpected version: ${hardUnexpected.joinToString()}"
        }
        if (hardMissing.isNotEmpty()) {
            normalizedScore -= 0.35f
            reasons += "Missing version tag: ${hardMissing.joinToString()}"
        }
        if (softMismatch) {
            normalizedScore -= 0.08f
            reasons += "Variant edition (remaster/radio edit)"
        }

        val explicitMismatch = when {
            query.preferExplicit == true && !candidate.explicit && cTitle.isCleanTagged -> true
            query.preferExplicit == false && (candidate.explicit || cTitle.isExplicitTagged) -> true
            qTitle.isCleanTagged && (candidate.explicit || cTitle.isExplicitTagged) -> true
            qTitle.isExplicitTagged && cTitle.isCleanTagged -> true
            else -> false
        }
        if (explicitMismatch) {
            normalizedScore -= 0.15f
            reasons += "Explicit/Clean mismatch"
        }
        if (largeDurationMismatch) {
            normalizedScore -= 0.25f
        }

        val clamped = normalizedScore.coerceIn(0f, 1f)
        val uploaderOnlyNeedsConfirm = isUploaderOnlyArtist && !artistMentionedInTitle && rawArtistSim == 0f
        val confidence = when {
            titleSimilarity < 0.35f -> MatchConfidence.REJECTED
            !isUploaderOnlyArtist && !artistMentionedInTitle && rawArtistSim == 0f && qArtists.isNotEmpty() -> MatchConfidence.REJECTED
            hardVersionMismatch && clamped < 0.7f -> MatchConfidence.REJECTED
            hardVersionMismatch || largeDurationMismatch || explicitMismatch || uploaderOnlyNeedsConfirm ->
                MatchConfidence.CANDIDATE_UNCERTAIN
            clamped >= 0.85f && !softMismatch && (!isUploaderOnlyArtist || closeDurationMatch || artistMentionedInTitle) ->
                MatchConfidence.HIGH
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
        weights: TrackMatchWeights = TrackMatchWeights(),
    ): List<TrackMatchResult> {
        return candidates
            .map { evaluate(query, it, weights) }
            .filter { result ->
                result.confidence != MatchConfidence.REJECTED &&
                    (includeUncertain || (result.confidence != MatchConfidence.CANDIDATE_UNCERTAIN && result.confidence != MatchConfidence.LOW))
            }
            .sortedWith(
                compareByDescending<TrackMatchResult> { it.confidence == MatchConfidence.EXACT_ISRC || it.confidence == MatchConfidence.EXACT_ID }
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

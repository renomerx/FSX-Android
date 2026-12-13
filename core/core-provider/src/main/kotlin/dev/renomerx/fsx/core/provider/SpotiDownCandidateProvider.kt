/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * SpotiDown Configurable Provider Boundary & Adapter.
 *
 * Prioritizes SpotiDown as FSX's preferred configurable candidate when enabled.
 * All SpotiDown-specific HTTP handling, gateway integration, session state,
 * challenge/CAPTCHA detection, and response validation are isolated behind
 * [SpotiDownGateway]. No CAPTCHA solving, Turnstile bypassing, DRM circumvention,
 * or fabricated success states are ever performed.
 */
package dev.renomerx.fsx.core.provider

import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult

data class SpotiDownCandidateConfig(
    val enabled: Boolean = false,
    val authorizedEndpointBaseUrl: String? = null,
    val probePublicSiteWhenNoGateway: Boolean = false,
    val authorizationNotice: String =
        "SpotiDown is disabled. Enable it in Provider Settings and configure an authorized HTTPS gateway or probe mode.",
) {
    val hasValidEndpoint: Boolean
        get() = !authorizedEndpointBaseUrl.isNullOrBlank() &&
            authorizedEndpointBaseUrl.trim().startsWith("https://", ignoreCase = true)
}

/**
 * Abstraction representing an isolated SpotiDown adapter/gateway implementation.
 * Implementations are tested in isolation with mock gateways, live challenge probes,
 * or authorized HTTPS service endpoints.
 */
interface SpotiDownGateway {
    suspend fun checkAvailability(config: SpotiDownCandidateConfig): ProviderAvailability =
        if (!config.enabled) {
            ProviderAvailability.FeatureFlaggedOff("SPOTIDOWN_CANDIDATE", config.authorizationNotice)
        } else if (!config.hasValidEndpoint && !config.probePublicSiteWhenNoGateway) {
            ProviderAvailability.Unconfigured("SpotiDown requires an authorized HTTPS gateway URL in Provider Settings.")
        } else {
            ProviderAvailability.Available
        }

    suspend fun resolveSpotifyTrackUrl(spotifyUrlOrId: String): FsxResult<RemoteTrack>
    suspend fun fetchDownloadUrl(trackId: String): FsxResult<String>
}

class SpotiDownCandidateProvider(
    private val configProvider: () -> SpotiDownCandidateConfig,
    private val gateway: SpotiDownGateway? = null,
) : AudioSourceProvider {

    constructor(
        config: SpotiDownCandidateConfig = SpotiDownCandidateConfig(),
        gateway: SpotiDownGateway? = null,
    ) : this(configProvider = { config }, gateway = gateway)

    override val providerType: ProviderType = ProviderType.SPOTIDOWN
    override val displayName: String = "SpotiDown"
    override val supportsSearch: Boolean = false
    override val supportsStream: Boolean = false
    override val supportsDownload: Boolean = true

    override val capabilities = ProviderCapabilities(
        capabilities = setOf(
            ProviderCapability.LINK_RESOLUTION,
            ProviderCapability.DOWNLOAD,
            ProviderCapability.ARTWORK_RETRIEVAL,
        ),
        requiresAuthentication = false,
        requiresUserAuthorization = true,
        notes = "Preferred configurable Spotify-link acquisition adapter. Detects CAPTCHA/Turnstile challenges and auth gates honestly without bypassing them.",
    )

    override val isConfigured: Boolean
        get() {
            val cfg = configProvider()
            return cfg.enabled && gateway != null && (cfg.hasValidEndpoint || cfg.probePublicSiteWhenNoGateway)
        }

    override suspend fun availability(): ProviderAvailability {
        val cfg = configProvider()
        if (!cfg.enabled) {
            return ProviderAvailability.FeatureFlaggedOff(
                flagName = "SPOTIDOWN_CANDIDATE",
                reason = cfg.authorizationNotice,
            )
        }
        val activeGateway = gateway
            ?: return ProviderAvailability.Unconfigured(
                "SpotiDown adapter is missing a gateway implementation.",
            )
        if (!cfg.hasValidEndpoint && !cfg.probePublicSiteWhenNoGateway) {
            return ProviderAvailability.Unconfigured(
                "Configure an authorized SpotiDown HTTPS gateway URL in Provider Settings.",
            )
        }
        return activeGateway.checkAvailability(cfg)
    }

    override suspend fun search(
        query: String,
        offset: Int,
        limit: Int,
    ): FsxResult<RemoteSearchResults> = FsxResult.Error(
        message = "SpotiDown resolves Spotify track links rather than free-text searches.",
        code = ErrorCode.UNSUPPORTED_TRACK,
    )

    override suspend fun resolveIdentifier(identifier: ExternalTrackIdentifier): FsxResult<RemoteTrack> {
        val currentAvailability = availability()
        if (!currentAvailability.isUsable) {
            return FsxResult.Error(
                message = availabilityMessage(currentAvailability),
                code = availabilityErrorCode(currentAvailability),
            )
        }
        return when (identifier) {
            is ExternalTrackIdentifier.SpotifyTrack -> {
                val resolved = gateway!!.resolveSpotifyTrackUrl(identifier.rawUrl)
                validateTrackResult(resolved, identifier.trackId)
            }
            else -> FsxResult.Error(
                message = "SpotiDown only accepts Spotify track links or URIs.",
                code = ErrorCode.UNSUPPORTED_TRACK,
            )
        }
    }

    override suspend fun resolveTrack(trackId: String): FsxResult<RemoteTrack> {
        val currentAvailability = availability()
        if (!currentAvailability.isUsable) {
            return FsxResult.Error(
                message = availabilityMessage(currentAvailability),
                code = availabilityErrorCode(currentAvailability),
            )
        }
        val cleanId = trackId.trim()
        if (cleanId.isEmpty()) {
            return FsxResult.Error("Track ID is blank", code = ErrorCode.INVALID_FORMAT)
        }
        return validateTrackResult(gateway!!.resolveSpotifyTrackUrl(cleanId), spotifyTrackId = null)
    }

    override suspend fun getStreamUrl(trackId: String): FsxResult<String> =
        FsxResult.Error(
            message = "SpotiDown does not expose direct streaming.",
            code = ErrorCode.UNSUPPORTED_TRACK,
        )

    override suspend fun getDownloadUrl(trackId: String): FsxResult<String> {
        val currentAvailability = availability()
        if (!currentAvailability.isUsable) {
            return FsxResult.Error(
                message = availabilityMessage(currentAvailability),
                code = availabilityErrorCode(currentAvailability),
            )
        }
        return when (val result = gateway!!.fetchDownloadUrl(trackId)) {
            is FsxResult.Success -> {
                val url = result.data.trim()
                if (!url.startsWith("https://", ignoreCase = true)) {
                    FsxResult.Error(
                        message = "Rejected non-HTTPS download URL from SpotiDown gateway.",
                        code = ErrorCode.INVALID_URL,
                    )
                } else {
                    FsxResult.Success(url)
                }
            }
            is FsxResult.Error -> result
            is FsxResult.Loading -> FsxResult.Error("Gateway busy", code = ErrorCode.PROVIDER_UNAVAILABLE)
        }
    }

    private fun validateTrackResult(
        result: FsxResult<RemoteTrack>,
        spotifyTrackId: String?,
    ): FsxResult<RemoteTrack> {
        return when (result) {
            is FsxResult.Success -> {
                val track = result.data
                val dl = track.downloadUrl
                if (dl != null && !dl.startsWith("https://", ignoreCase = true)) {
                    FsxResult.Error(
                        message = "Rejected insecure non-HTTPS download URL from gateway.",
                        code = ErrorCode.INVALID_URL,
                    )
                } else {
                    FsxResult.Success(
                        track.copy(
                            provider = ProviderType.SPOTIDOWN,
                            spotifyTrackId = track.spotifyTrackId ?: spotifyTrackId,
                        )
                    )
                }
            }
            is FsxResult.Error -> result
            is FsxResult.Loading -> FsxResult.Error("Resolution pending", code = ErrorCode.PROVIDER_UNAVAILABLE)
        }
    }

    private fun availabilityMessage(availability: ProviderAvailability): String = when (availability) {
        is ProviderAvailability.FeatureFlaggedOff -> availability.reason
        is ProviderAvailability.Unconfigured -> availability.reason
        is ProviderAvailability.Disabled -> availability.reason
        is ProviderAvailability.RateLimited -> availability.reason
        is ProviderAvailability.ChallengeRequired -> availability.reason
        is ProviderAvailability.AuthRequired -> availability.reason
        is ProviderAvailability.Unavailable -> availability.reason
        ProviderAvailability.Available -> ""
    }

    private fun availabilityErrorCode(availability: ProviderAvailability): ErrorCode = when (availability) {
        is ProviderAvailability.ChallengeRequired -> ErrorCode.CHALLENGE_REQUIRED
        is ProviderAvailability.AuthRequired -> ErrorCode.UNAUTHORIZED
        is ProviderAvailability.RateLimited -> ErrorCode.RATE_LIMITED
        is ProviderAvailability.Unavailable -> availability.errorCode
        else -> ErrorCode.PROVIDER_UNAVAILABLE
    }
}

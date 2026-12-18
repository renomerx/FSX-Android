/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.provider.typetube

import dev.renomerx.fsx.core.provider.TypeTubeSourceUrlPolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.util.Locale

/** Strict, small parser for the SDK's JSON REST response types. Unknown fields are ignored. */
internal object TypeTubeJsonContract {
    val json = Json {
        ignoreUnknownKeys = true
        isLenient = false
        coerceInputValues = false
    }

    fun parseRoot(body: String): JsonObject? = runCatching {
        json.parseToJsonElement(body).jsonObject
    }.getOrNull()

    fun unwrapData(root: JsonObject): JsonObject? {
        val data = root["data"]
        return if (data is JsonObject) data else root
    }

    fun isFailureEnvelope(root: JsonObject): Boolean =
        root["success"].asBoolean() == false || root["ok"].asBoolean() == false

    fun error(
        root: JsonObject?,
        httpStatus: Int,
        rateLimit: TypeTubeRateLimitSnapshot,
        credential: TypeTubeCredential?,
    ): TypeTubeApiFailure {
        val error = root?.get("error") as? JsonObject
        val codeRaw = error?.get("code").asString()
            ?: root?.get("code").asString()
            ?: "HTTP_ERROR"
        val safeCode = codeRaw.takeIf { it.length in 1..64 && it.all { c -> c.isLetterOrDigit() || c in "._-" } }
            ?: "REMOTE_ERROR"
        val status = error?.get("status").asInt() ?: root?.get("status").asInt() ?: httpStatus
        val retry = error?.get("retryAfter").asLong()
            ?: root?.get("retryAfter").asLong()
            ?: rateLimit.retryAfterSeconds
        val rawMessage = error?.get("message").asString()
            ?: root?.get("message").asString()
            ?: when (status) {
                401 -> "TypeTube rejected the API key. Verify the key in Settings."
                403 -> "TypeTube denied this request for the configured account or plan."
                404 -> "The TypeTube REST route was not found."
                429 -> "TypeTube rate-limited this request. Wait before trying again."
                else -> "TypeTube request failed (HTTP $status)."
            }
        val message = TypeTubeRedactor.redact(rawMessage, credential)
            .ifBlank { "TypeTube request failed (HTTP $status)." }
        val kind = when {
            status == 401 -> TypeTubeFailureKind.INVALID_CREDENTIAL
            status == 403 -> TypeTubeFailureKind.FORBIDDEN
            status == 404 -> TypeTubeFailureKind.NOT_FOUND
            status == 429 -> TypeTubeFailureKind.RATE_LIMITED
            status >= 500 -> TypeTubeFailureKind.SERVER
            status in 300..399 -> TypeTubeFailureKind.REDIRECT_BLOCKED
            else -> TypeTubeFailureKind.SERVER
        }
        return TypeTubeApiFailure(
            kind,
            safeCode,
            status,
            message,
            retry?.coerceIn(0L, TypeTubeRequestBudget.MAX_SERVER_DELAY_SECONDS),
        )
    }

    fun quota(
        data: JsonObject,
        rateLimit: TypeTubeRateLimitSnapshot,
        budget: TypeTubeBudgetSnapshot,
    ): TypeTubeApiResult<TypeTubeQuotaSnapshot> {
        val tier = data["tier"].asString()?.takeIf { it.length <= 80 && it.none(Char::isISOControl) }
        val status = data["status"].asString()?.takeIf { it.length <= 80 && it.none(Char::isISOControl) }
        val planElement = data["plan"]
        val plan = when (planElement) {
            is JsonPrimitive -> planElement.contentOrNull?.takeIf { it.length <= 120 && it.none(Char::isISOControl) }
            is JsonObject -> planElement["name"].asString()?.takeIf { it.length <= 120 && it.none(Char::isISOControl) }
            else -> null
        }
        val scopes = (data["scopes"] as? JsonArray)
            ?.mapNotNull { it.asString()?.takeIf { scope -> scope.length <= 80 && scope.isNotBlank() && scope.none(Char::isISOControl) } }
            ?.distinct()
            ?.take(MAX_SCOPES)
            .orEmpty()
        if (tier == null && status == null && plan == null && scopes.isEmpty()) {
            return invalid("TypeTube quota response did not contain recognized account fields.")
        }
        return TypeTubeApiResult.Success(
            TypeTubeQuotaSnapshot(
                tier = tier,
                status = status,
                plan = plan,
                scopes = scopes,
                rateLimit = rateLimit,
                localBudget = budget,
                serverDailyQuotaDetailsUnmapped = true,
            ),
        )
    }

    fun music(data: JsonObject): TypeTubeApiResult<TypeTubeMusicItem> {
        val id = data["id"].asString()?.trim()?.takeIf {
            it.isNotEmpty() && it.length <= MAX_ID_CHARS && it.none(Char::isISOControl)
        } ?: return invalid("TypeTube response is missing a valid media id.")
        val title = data["title"].asString()?.trim()?.takeIf {
            it.isNotEmpty() && it.length <= MAX_TITLE_CHARS && it.none(Char::isISOControl)
        } ?: return invalid("TypeTube response is missing a valid title.")
        val platform = data["platform"].asString()?.trim()?.takeIf {
            it.isNotEmpty() && it.length <= MAX_PLATFORM_CHARS && it.none(Char::isISOControl)
        }
            ?: return invalid("TypeTube response is missing a valid platform.")
        val streamArray = data["audioStreams"] as? JsonArray
            ?: return invalid("TypeTube response is missing the SDK audioStreams array.")

        val streams = buildList {
            val bestAudio = data["bestAudio"]
            if (bestAudio is JsonObject) parseAudioStream(bestAudio)?.let(::add)
            streamArray.take(MAX_AUDIO_STREAMS)
                .forEach { (it as? JsonObject)?.let(::parseAudioStream)?.let(::add) }
        }.distinctBy { it.url }.take(MAX_AUDIO_STREAMS)

        val artists = (data["artists"] as? JsonArray)
            ?.mapNotNull { item ->
                item.asString()?.trim()?.takeIf { value ->
                    value.isNotEmpty() && value.none(Char::isISOControl)
                }?.take(MAX_METADATA_CHARS)
            }
            ?.distinct()
            ?.take(MAX_ARTISTS)
            .orEmpty()

        return TypeTubeApiResult.Success(
            TypeTubeMusicItem(
                id = id,
                title = title,
                platform = platform,
                artist = data["artist"].asString()?.trim()?.takeIf { it.isNotEmpty() && it.none(Char::isISOControl) }
                    ?.take(MAX_METADATA_CHARS),
                artists = artists,
                album = data["album"].asString()?.takeIf { it.isNotBlank() && it.none(Char::isISOControl) }
                    ?.take(MAX_METADATA_CHARS),
                uploader = data["uploader"].asString()?.takeIf { it.isNotBlank() && it.none(Char::isISOControl) }
                    ?.take(MAX_METADATA_CHARS),
                thumbnailUrl = data["thumbnail"].asString()?.let(TypeTubeSourceUrlPolicy::validateHttpsPublic),
                externalUrl = data["url"].asString()?.let(TypeTubeSourceUrlPolicy::validateHttpsPublic),
                audioStreams = streams,
            ),
        )
    }

    private fun parseAudioStream(objectValue: JsonObject): TypeTubeAudioStream? {
        val rawUrl = objectValue["url"].asString() ?: return null
        val safeUrl = TypeTubeSourceUrlPolicy.validateHttpsPublic(rawUrl) ?: return null
        val mime = objectValue["mimeType"].asString()?.trim()?.lowercase(Locale.ROOT) ?: return null
        if (!mime.startsWith("audio/") || mime.length > MAX_MIME_CHARS || mime.any(Char::isISOControl)) return null
        return TypeTubeAudioStream(
            url = safeUrl,
            mimeType = mime,
            qualityLabel = objectValue["quality"].asString()?.takeIf {
                it.length <= MAX_METADATA_CHARS && it.none(Char::isISOControl)
            },
            formatId = (objectValue["itag"].asString() ?: objectValue["itag"].asInt()?.toString())
                ?.takeIf { it.isNotEmpty() && it.length <= MAX_FORMAT_ID_CHARS && it.none(Char::isISOControl) },
        )
    }

    private fun JsonElement?.asString(): String? = (this as? JsonPrimitive)?.contentOrNull
    private fun JsonElement?.asBoolean(): Boolean? = (this as? JsonPrimitive)?.booleanOrNull
    private fun JsonElement?.asInt(): Int? = (this as? JsonPrimitive)?.intOrNull
    private fun JsonElement?.asLong(): Long? = (this as? JsonPrimitive)?.longOrNull

    private fun <T> invalid(message: String): TypeTubeApiResult<T> = TypeTubeApiResult.Failure(
        TypeTubeApiFailure(
            kind = TypeTubeFailureKind.INVALID_RESPONSE,
            code = "INVALID_RESPONSE",
            message = message,
        ),
    )

    private const val MAX_ID_CHARS = 512
    private const val MAX_TITLE_CHARS = 500
    private const val MAX_PLATFORM_CHARS = 80
    private const val MAX_METADATA_CHARS = 500
    private const val MAX_MIME_CHARS = 120
    private const val MAX_AUDIO_STREAMS = 64
    private const val MAX_FORMAT_ID_CHARS = 64
    private const val MAX_ARTISTS = 32
    private const val MAX_SCOPES = 64
}


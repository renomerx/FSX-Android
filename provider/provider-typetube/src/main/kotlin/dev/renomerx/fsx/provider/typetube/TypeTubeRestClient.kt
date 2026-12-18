/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.provider.typetube

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton
import javax.net.ssl.SSLException

/**
 * Native JSON REST client following the TypeScript v4 SDK's REST route and auth mapping.
 * RPC/NeatPack framing and client-side download helpers are deliberately not used.
 */
@Singleton
class TypeTubeRestClient @Inject constructor(
    @Named(TYPE_TUBE_HTTP_CLIENT) private val httpClient: HttpClient,
    private val credentialStore: TypeTubeCredentialStore,
    private val budget: TypeTubeRequestBudget,
) {
    suspend fun fetchQuota(): TypeTubeApiResult<TypeTubeQuotaSnapshot> {
        val request = execute(TypeTubeApiRoutes.ACCOUNT_QUOTA, query = null)
        if (request is TypeTubeApiResult.Failure) return request
        request as TypeTubeApiResult.Success
        val data = TypeTubeJsonContract.unwrapData(request.value.root)
            ?: return invalidResponse("TypeTube quota response must be a JSON object.")
        val currentBudget = try {
            budget.snapshot()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return budgetFailure()
        }
        return TypeTubeJsonContract.quota(data, request.value.rateLimit, currentBudget)
    }

    suspend fun searchMusic(query: String): TypeTubeApiResult<TypeTubeMusicItem> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty() || cleanQuery.length > MAX_QUERY_CHARS || cleanQuery.any(Char::isISOControl)) {
            return TypeTubeApiResult.Failure(
                TypeTubeApiFailure(
                    TypeTubeFailureKind.INVALID_RESPONSE,
                    "INVALID_QUERY",
                    message = "Enter a valid TypeTube search query.",
                ),
            )
        }
        val request = execute(TypeTubeApiRoutes.YOUTUBE_MUSIC, cleanQuery)
        if (request is TypeTubeApiResult.Failure) return request
        request as TypeTubeApiResult.Success
        val data = TypeTubeJsonContract.unwrapData(request.value.root)
            ?: return invalidResponse("TypeTube media response must be a JSON object.")
        return TypeTubeJsonContract.music(data)
    }

    private suspend fun execute(
        path: String,
        query: String?,
    ): TypeTubeApiResult<TypeTubeRestPayload> {
        val credential = try {
            credentialStore.activeCredential()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return TypeTubeApiResult.Failure(
                TypeTubeApiFailure(
                    kind = TypeTubeFailureKind.INVALID_CREDENTIAL,
                    code = "CREDENTIAL_UNAVAILABLE",
                    message = "Saved TypeTube credential is unavailable. Replace it in Settings.",
                ),
            )
        } ?: return TypeTubeApiResult.Failure(
            TypeTubeApiFailure(
                kind = TypeTubeFailureKind.INVALID_CREDENTIAL,
                code = "MISSING_CREDENTIAL",
                message = "Add a TypeTube API key in Settings before connecting.",
            ),
        )

        val reservation = try {
            budget.reserveRequest()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return budgetFailure()
        }
        if (reservation is TypeTubeBudgetDecision.Rejected) {
            val kind = reservation.kind
            val message = when (kind) {
                TypeTubeFailureKind.DAILY_QUOTA_EXHAUSTED ->
                    "FSX's local conservative budget of ${TypeTubeRequestBudget.DEFAULT_REQUESTS_PER_DAY} requests per UTC day is exhausted."
                TypeTubeFailureKind.CLOCK_ROLLBACK ->
                    "The device clock moved backwards; TypeTube requests are paused until the local budget can be checked safely."
                else -> "FSX's local conservative TypeTube minute limit has been reached. Wait before retrying."
            }
            return TypeTubeApiResult.Failure(
                TypeTubeApiFailure(
                    kind = kind,
                    code = kind.name,
                    message = message,
                    retryAfterSeconds = reservation.retryAfterSeconds,
                ),
            )
        }

        val (headerName, headerValue) = credential.authorizationHeader()
        return try {
            val response = httpClient.get("${TypeTubeApiRoutes.BASE_URL}$path") {
                header(headerName, headerValue)
                header(HttpHeaders.Accept, "application/x-neatpack, application/json")
                header("X-TypeTube-Format", "neatpack")
                header(HttpHeaders.CacheControl, "no-store")
                if (query != null) parameter("q", query)
            }
            val rateLimit = parseRateLimit(response)
            try {
                budget.recordRateLimit(rateLimit, response.status.value)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return budgetFailure()
            }

            if (response.status.value in 300..399) {
                return TypeTubeApiResult.Failure(
                    TypeTubeApiFailure(
                        kind = TypeTubeFailureKind.REDIRECT_BLOCKED,
                        code = "REDIRECT_BLOCKED",
                        httpStatus = response.status.value,
                        message = "TypeTube REST endpoint returned a redirect; FSX does not follow API redirects.",
                        retryAfterSeconds = rateLimit.retryAfterSeconds,
                    ),
                )
            }

            val contentType = response.headers[HttpHeaders.ContentType].orEmpty()
            val body = readBodyBounded(response)
            val mediaType = contentType.substringBefore(';').trim()
            val root = when {
                mediaType.contains("json", ignoreCase = true) ->
                    TypeTubeJsonContract.parseRoot(body.toString(Charsets.UTF_8))
                mediaType.equals("application/x-neatpack", ignoreCase = true) ->
                    TypeTubeNeatPackDecoder.decode(body)
                else -> null
            }

            when {
                response.status.value !in 200..299 -> TypeTubeApiResult.Failure(
                    TypeTubeJsonContract.error(root, response.status.value, rateLimit, credential),
                )
                root == null -> invalidResponse("TypeTube returned a non-JSON or malformed response.")
                TypeTubeJsonContract.isFailureEnvelope(root) -> TypeTubeApiResult.Failure(
                    TypeTubeJsonContract.error(root, response.status.value, rateLimit, credential),
                )
                else -> TypeTubeApiResult.Success(TypeTubeRestPayload(root, rateLimit))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: TypeTubeResponseTooLargeException) {
            invalidResponse("TypeTube response exceeded FSX's 1 MiB safety limit.")
        } catch (_: HttpRequestTimeoutException) {
            TypeTubeApiResult.Failure(
                TypeTubeApiFailure(TypeTubeFailureKind.TIMEOUT, "TIMEOUT", message = "TypeTube request timed out."),
            )
        } catch (_: SocketTimeoutException) {
            TypeTubeApiResult.Failure(
                TypeTubeApiFailure(TypeTubeFailureKind.TIMEOUT, "TIMEOUT", message = "TypeTube request timed out."),
            )
        } catch (_: UnknownHostException) {
            TypeTubeApiResult.Failure(
                TypeTubeApiFailure(TypeTubeFailureKind.NETWORK, "NETWORK", message = "TypeTube host could not be reached."),
            )
        } catch (_: SSLException) {
            TypeTubeApiResult.Failure(
                TypeTubeApiFailure(TypeTubeFailureKind.NETWORK, "TLS_FAILURE", message = "TypeTube TLS connection failed."),
            )
        } catch (_: ConnectException) {
            TypeTubeApiResult.Failure(
                TypeTubeApiFailure(TypeTubeFailureKind.NETWORK, "NETWORK", message = "Could not connect to TypeTube."),
            )
        } catch (_: IOException) {
            TypeTubeApiResult.Failure(
                TypeTubeApiFailure(TypeTubeFailureKind.NETWORK, "NETWORK", message = "TypeTube network request failed."),
            )
        } catch (_: Exception) {
            TypeTubeApiResult.Failure(
                TypeTubeApiFailure(TypeTubeFailureKind.INVALID_RESPONSE, "INVALID_RESPONSE", message = "TypeTube returned an unreadable response."),
            )
        }
    }

    private suspend fun readBodyBounded(response: HttpResponse): ByteArray {
        val declared = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (declared != null && declared > MAX_RESPONSE_BYTES) throw TypeTubeResponseTooLargeException()
        val channel = response.bodyAsChannel()
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (true) {
            val remaining = MAX_RESPONSE_BYTES + 1 - output.size()
            if (remaining <= 0) throw TypeTubeResponseTooLargeException()
            val read = channel.readAvailable(buffer, 0, minOf(buffer.size, remaining))
            if (read < 0) break
            if (read == 0) continue
            output.write(buffer, 0, read)
            if (output.size() > MAX_RESPONSE_BYTES) throw TypeTubeResponseTooLargeException()
        }
        return output.toByteArray()
    }

    private fun parseRateLimit(response: HttpResponse): TypeTubeRateLimitSnapshot {
        fun headerInt(name: String): Int? = response.headers[name]?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
        fun headerLong(name: String): Long? = response.headers[name]?.trim()?.toLongOrNull()
            ?.takeIf { it >= 0L }
            ?.coerceAtMost(TypeTubeRequestBudget.MAX_SERVER_DELAY_SECONDS)
        return TypeTubeRateLimitSnapshot(
            limitPerMinute = headerInt("x-ratelimit-limit"),
            remainingThisMinute = headerInt("x-ratelimit-remaining"),
            resetAfterSeconds = headerLong("x-ratelimit-reset"),
            retryAfterSeconds = headerLong(HttpHeaders.RetryAfter),
        )
    }

    private fun budgetFailure(): TypeTubeApiResult.Failure = TypeTubeApiResult.Failure(
        TypeTubeApiFailure(
            TypeTubeFailureKind.INVALID_RESPONSE,
            "LOCAL_BUDGET_UNAVAILABLE",
            message = "FSX could not safely read or update the local TypeTube request budget; no request was sent.",
        ),
    )

    private fun <T> invalidResponse(message: String): TypeTubeApiResult<T> = TypeTubeApiResult.Failure(
        TypeTubeApiFailure(TypeTubeFailureKind.INVALID_RESPONSE, "INVALID_RESPONSE", message = message),
    )

    private data class TypeTubeRestPayload(
        val root: kotlinx.serialization.json.JsonObject,
        val rateLimit: TypeTubeRateLimitSnapshot,
    )

    private class TypeTubeResponseTooLargeException : IOException()

    private companion object {
        const val MAX_QUERY_CHARS = 1_000
        const val MAX_RESPONSE_BYTES = 1_048_576
    }
}

package com.stambulo.tracker.network

import io.ktor.client.HttpClient
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.timeout
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.UUID

/** The caller owns persistence and retries. Each retry must reuse the original request values. */
class SyncClient(
    baseUrl: String,
    private val client: HttpClient = ApiClient.httpClient,
    private val timeoutMillis: Long = 15_000L,
) {
    private val endpoint = baseUrl.trimEnd('/') + "/api/v2/sync"
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    /** Uses the same serializer and encoding as the HTTP request. */
    fun payloadSize(request: SyncRequest): Int = json.encodeToString(request).toByteArray(Charsets.UTF_8).size

    suspend fun sync(request: SyncRequest): SyncOutcome {
        val ids = request.locations.map { it.id }
        val validation = validateIds(ids)
        return if (validation != null) validation else send(request, ids)
    }

    private fun validateIds(ids: List<String>): SyncOutcome.InvalidRequest? =
        when {
            ids.size > MAX_POINTS -> SyncOutcome.InvalidRequest("Batch exceeds 500 points")
            ids.size != ids.toSet().size || ids.any { !isCanonicalUuid(it) } ->
                SyncOutcome.InvalidRequest("Point IDs must be unique canonical lowercase UUIDs")
            else -> null
        }

    // Serialization errors can contain request values; return a sanitized typed failure instead.
    @Suppress("SwallowedException")
    private suspend fun send(request: SyncRequest, ids: List<String>): SyncOutcome {
        val payload =
            try {
                json.encodeToString(request)
            } catch (e: IllegalArgumentException) {
                return SyncOutcome.InvalidRequest("Request cannot be serialized")
            }
        return if (payload.toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
            SyncOutcome.InvalidRequest("Request exceeds 1 MiB")
        } else {
            post(payload, ids)
        }
    }

    private suspend fun post(payload: String, ids: List<String>): SyncOutcome =
        try {
            val response =
                client.post(endpoint) {
                    timeout { requestTimeoutMillis = timeoutMillis }
                    contentType(ContentType.Application.Json)
                    setBody(payload)
                }
            if (!response.status.isSuccess()) {
                SyncOutcome.HttpError(response.status.value)
            } else {
                decodeResponse(response.bodyAsText(), ids)
            }
        } catch (e: HttpRequestTimeoutException) {
            SyncOutcome.Timeout(e)
        } catch (e: ConnectTimeoutException) {
            SyncOutcome.Timeout(e)
        } catch (e: SocketTimeoutException) {
            SyncOutcome.Timeout(e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            SyncOutcome.NetworkError(e)
        }

    // Parser exceptions can contain server payloads; expose only the stable error category.
    @Suppress("SwallowedException")
    private fun decodeResponse(body: String, ids: List<String>): SyncOutcome =
        try {
            interpret(json.decodeFromString<SyncResponse>(body), ids)
        } catch (e: SerializationException) {
            SyncOutcome.InvalidResponse("Invalid sync response JSON")
        } catch (e: IllegalArgumentException) {
            SyncOutcome.InvalidResponse("Invalid sync response JSON")
        }

    private fun interpret(result: SyncResponse, ids: List<String>): SyncOutcome {
        val acknowledged = result.acknowledged.toSet()
        val rejected = result.rejected.keys
        return if (acknowledged.size != result.acknowledged.size ||
            acknowledged.intersect(rejected).isNotEmpty() ||
            acknowledged + rejected != ids.toSet()
        ) {
            SyncOutcome.InvalidResponse("Response IDs do not match the submitted batch")
        } else {
            SyncOutcome.Success(acknowledged, result.rejected.mapValues { SyncRejection.from(it.value) })
        }
    }

    // Invalid identifiers are validation failures, not diagnostic exceptions.
    @Suppress("SwallowedException")
    private fun isCanonicalUuid(value: String): Boolean =
        try {
            UUID.fromString(value).toString() == value
        } catch (e: IllegalArgumentException) {
            false
        }

    private companion object {
        const val MAX_POINTS = 500
        const val MAX_BYTES = 1_048_576
    }
}

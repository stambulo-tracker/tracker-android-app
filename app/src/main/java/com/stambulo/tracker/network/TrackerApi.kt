package com.stambulo.tracker.network

import com.stambulo.tracker.model.CommandAck
import com.stambulo.tracker.model.LocationPoint
import com.stambulo.tracker.model.TrackerCommand
import com.stambulo.tracker.model.TrackerHeartbeat
import io.ktor.client.call.body
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess

object TrackerApi {

    private const val BASE_URL = "https://api.stambulo.com"
    private const val HEARTBEAT_TIMEOUT_MILLIS = 15_000L

    suspend fun getHealth(): String {
        val response: HttpResponse =
            ApiClient.httpClient.get("$BASE_URL/health")

        return if (response.status.isSuccess()) {
            response.body()
        } else {
            "HTTP ${response.status.value}"
        }
    }

    suspend fun getCommand(deviceId: String): TrackerCommand? {
        val response: HttpResponse =
            ApiClient.httpClient.get("$BASE_URL/tracker/$deviceId/command")

        return when (response.status) {
            HttpStatusCode.OK -> response.body()
            HttpStatusCode.NoContent -> null
            else -> error("Unexpected HTTP status: ${response.status}")
        }
    }

    suspend fun acknowledgeCommand(
        commandId: Long,
        success: Boolean
    ) {
        val response: HttpResponse =
            ApiClient.httpClient.post("$BASE_URL/tracker/command/ack") {
                contentType(ContentType.Application.Json)
                setBody(
                    CommandAck(
                        commandId = commandId,
                        success = success
                    )
                )
            }

        if (!response.status.isSuccess()) {
            error("Command ACK failed: ${response.status}")
        }
    }

    suspend fun sendHeartbeat(heartbeat: TrackerHeartbeat) {
        val response: HttpResponse =
            ApiClient.httpClient.post("$BASE_URL/tracker/heartbeat") {
                timeout { requestTimeoutMillis = HEARTBEAT_TIMEOUT_MILLIS }
                contentType(ContentType.Application.Json)
                setBody(heartbeat)
            }

        if (!response.status.isSuccess()) {
            error("Heartbeat failed: ${response.status}")
        }
    }

    suspend fun sendLocation(point: LocationPoint) {
        val response: HttpResponse =
            ApiClient.httpClient.post("$BASE_URL/location") {
                contentType(ContentType.Application.Json)
                setBody(point)
            }

        if (!response.status.isSuccess()) {
            error("Location send failed: ${response.status}")
        }
    }
}

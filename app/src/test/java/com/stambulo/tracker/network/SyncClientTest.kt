package com.stambulo.tracker.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.UUID

class SyncClientTest {
    private val id = "4eec12be-6e13-4b68-a8bd-41a835a28731"
    private val point = SyncPoint(id, 47.0, 28.8, 10f, "2026-11-24T12:00:00.123000Z")
    private val request = SyncRequest("device-1", "Phone", 80, listOf(point))

    private fun client(engine: MockEngine) = HttpClient(engine) { install(HttpTimeout) }

    @Test fun `request and mixed response follow server contract`() =
        runBlocking {
            val other = point.copy(id = "4eec12be-6e13-4b68-a8bd-41a835a28732")
            val engine =
                MockEngine { http ->
                    assertEquals("/api/v2/sync", http.url.encodedPath)
                    assertEquals("POST", http.method.value)
                    assertTrue(
                        http.headers[HttpHeaders.ContentType]?.startsWith("application/json") == true ||
                            (http.body as TextContent).contentType.toString().startsWith("application/json"),
                    )
                    val sent = Json.decodeFromString<SyncRequest>((http.body as TextContent).text)
                    assertEquals(request.copy(locations = listOf(point, other)), sent)
                    respond(
                        """{"acknowledged":["$id"],"rejected":{"${other.id}":"future_timestamp"}}""",
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            client(engine).use { http ->
                val result =
                    SyncClient("https://test.invalid/", http).sync(request.copy(locations = listOf(point, other)))
                        as SyncOutcome.Success
                assertEquals(setOf(id), result.acknowledged)
                assertEquals(RejectionKind.FUTURE_TIMESTAMP, result.rejected[other.id]?.kind)
            }
        }

    @Test fun `empty batch sends state and accepts empty response`() =
        runBlocking {
            val engine = MockEngine { respond("""{"acknowledged":[],"rejected":{}}""") }
            client(
                engine,
            ).use {
                val result = SyncClient("https://test.invalid", it).sync(request.copy(locations = emptyList()))
                assertTrue(result is SyncOutcome.Success)
            }
        }

    @Test fun `retry preserves exact uuid and measuredAt`() =
        runBlocking {
            val bodies = mutableListOf<String>()
            val engine =
                MockEngine { http ->
                    bodies += (http.body as TextContent).text
                    if (bodies.size == 1) throw IOException("lost response")
                    respond("""{"acknowledged":["$id"],"rejected":{}}""")
                }
            client(engine).use {
                val api = SyncClient("https://test.invalid", it)
                assertTrue(api.sync(request) is SyncOutcome.NetworkError)
                assertTrue(api.sync(request) is SyncOutcome.Success)
                assertEquals(bodies[0], bodies[1])
                assertTrue(bodies[0].contains(point.measuredAt))
            }
        }

    @Test fun `invalid and contradictory responses never confirm points`() =
        runBlocking {
            val bodies =
                listOf(
                    "invalid",
                    "{}",
                    """{"acknowledged":[],"rejected":{}}""",
                    """{"acknowledged":["$id","$id"],"rejected":{}}""",
                    """{"acknowledged":["$id"],"rejected":{"$id":"expired"}}""",
                    """{"acknowledged":["00000000-0000-0000-0000-000000000000"],"rejected":{}}""",
                )
            for (body in bodies) {
                client(MockEngine { respond(body) }).use {
                    val result = SyncClient("https://test.invalid", it).sync(request)
                    assertTrue(body, result is SyncOutcome.InvalidResponse)
                }
            }
        }

    @Test fun `http timeout network and cancellation are distinguished`() =
        runBlocking {
            client(MockEngine { respond("error", HttpStatusCode.ServiceUnavailable) }).use {
                assertEquals(SyncOutcome.HttpError(503), SyncClient("https://test.invalid", it).sync(request))
            }
            client(MockEngine { throw HttpRequestTimeoutException("https://test.invalid", 1) }).use {
                assertTrue(SyncClient("https://test.invalid", it).sync(request) is SyncOutcome.Timeout)
            }
            client(MockEngine { throw ConnectTimeoutException("connect timeout") }).use {
                assertTrue(SyncClient("https://test.invalid", it).sync(request) is SyncOutcome.Timeout)
            }
            client(MockEngine { throw CancellationException("cancelled") }).use {
                try {
                    SyncClient("https://test.invalid", it).sync(request)
                    fail("Expected cancellation")
                } catch (_: CancellationException) {
                }
            }
        }

    @Test fun `batch of 500 points is accepted`() =
        runBlocking {
            val points = (0 until 500).map { point.copy(id = UUID(0, it.toLong()).toString()) }
            val response = SyncResponse(points.map { it.id }, emptyMap())
            client(MockEngine { respond(Json.encodeToString(SyncResponse.serializer(), response)) }).use {
                val result = SyncClient("https://test.invalid", it).sync(request.copy(locations = points))
                assertTrue(result is SyncOutcome.Success)
            }
        }

    @Test fun `batch limits count bytes and reject invalid ids before network`() =
        runBlocking {
            var calls = 0
            client(
                MockEngine {
                    calls++
                    respond("""{"acknowledged":[],"rejected":{}}""")
                },
            ).use {
                val api = SyncClient("https://test.invalid", it)
                val many = (0..500).map { n -> point.copy(id = UUID(0, n.toLong()).toString()) }
                assertTrue(api.sync(request.copy(locations = many)) is SyncOutcome.InvalidRequest)
                assertTrue(api.sync(request.copy(defaultName = "я".repeat(524_288))) is SyncOutcome.InvalidRequest)
                assertTrue(api.sync(request.copy(locations = listOf(point, point))) is SyncOutcome.InvalidRequest)
                val invalidId = request.copy(locations = listOf(point.copy(id = "bad")))
                assertTrue(api.sync(invalidId) is SyncOutcome.InvalidRequest)
                assertEquals(0, calls)
            }
        }

    @Test fun `unknown rejection is preserved`() {
        assertEquals(SyncRejection("new_reason", RejectionKind.UNKNOWN), SyncRejection.from("new_reason"))
    }
}

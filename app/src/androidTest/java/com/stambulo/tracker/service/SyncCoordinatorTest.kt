package com.stambulo.tracker.service

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.stambulo.tracker.data.local.QueuedLocation
import com.stambulo.tracker.data.local.TrackerDatabase
import com.stambulo.tracker.network.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.time.Instant

@RunWith(AndroidJUnit4::class)
class SyncCoordinatorTest {
    private lateinit var db: TrackerDatabase
    private val state = SyncDeviceState("test-device", "Test", 80)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    @Before fun setup() { db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), TrackerDatabase::class.java).build() }
    @After fun close() = db.close()
    private fun point() = QueuedLocation.create(47.0, 28.0, 5f, Instant.parse("2026-11-24T12:00:00.123456Z"))
    private fun http(handler: suspend (SyncRequest) -> String) = HttpClient(MockEngine { request ->
        respond(handler(json.decodeFromString((request.body as TextContent).text)))
    }) { install(HttpTimeout) }
    private fun response(ack: List<String>, rejected: Map<String, String> = emptyMap()) =
        json.encodeToString(SyncResponse.serializer(), SyncResponse(ack, rejected))
    private fun coordinator(client: HttpClient) = SyncCoordinator(db.locationQueueDao(), SyncClient("https://test.invalid", client), { 100 }, { 50 })

    @Test fun partialAcknowledgementConflictExpiredAndTemporary() = runBlocking {
        val points = List(4) { point() }; points.forEach { db.locationQueueDao().insert(it) }
        http { response(listOf(points[0].id), mapOf(points[1].id to "id_conflict", points[2].id to "expired", points[3].id to "future_timestamp")) }.use {
            assertEquals(SyncCycleResult.Deferred, coordinator(it).sync(state))
        }
        assertEquals(listOf(points[3].id), db.locationQueueDao().batch().map { it.id })
        assertEquals("id_conflict", db.locationQueueDao().rejected(10).single().rejectionReason)
        assertEquals(setOf("SERVER_EXPIRED", "REJECTED"), db.diagnosticEventDao().latest(10).map { it.event }.toSet())
    }

    @Test fun lostResponseAndOfflineRecoveryPreserveIds() = runBlocking {
        val point = point(); db.locationQueueDao().insert(point)
        val bodies = mutableListOf<SyncRequest>(); var calls = 0
        http { request -> bodies += request; if (calls++ == 0) throw IOException("offline or lost response"); response(request.locations.map { it.id }) }.use {
            val sync = coordinator(it)
            assertTrue(sync.sync(state) is SyncCycleResult.Failed)
            assertEquals(point, db.locationQueueDao().batch().single())
            assertEquals(SyncCycleResult.Complete, sync.sync(state))
        }
        assertEquals(bodies[0], bodies[1])
        assertEquals(point.id, bodies[1].locations.single().id)
        assertEquals(point.measuredAt(), bodies[1].locations.single().measuredAt)
        assertTrue(db.locationQueueDao().batch().isEmpty())
    }

    @Test fun emptyStateAndMoreThan500() = runBlocking {
        val sizes = mutableListOf<Int>()
        http { request -> sizes += request.locations.size; assertEquals(80, request.batteryLevel); response(request.locations.map { it.id }) }.use {
            val sync = coordinator(it)
            assertEquals(SyncCycleResult.Complete, sync.sync(state))
            repeat(501) { db.locationQueueDao().insert(point()) }
            assertEquals(SyncCycleResult.Complete, sync.sync(state))
        }
        assertEquals(listOf(0, 500, 1), sizes)
        assertTrue(db.locationQueueDao().batch().isEmpty())
    }

    @Test fun splitsByUtf8BytesAndRejectsOversizedState() = runBlocking {
        val p1 = point(); val p2 = point(); listOf(p1, p2).forEach { db.locationQueueDao().insert(it) }
        val sizes = mutableListOf<Int>()
        http { request -> sizes += request.locations.size; assertTrue(json.encodeToString(SyncRequest.serializer(), request).toByteArray(Charsets.UTF_8).size <= 1_048_576); response(request.locations.map { it.id }) }.use {
            val client = SyncClient("https://test.invalid", it)
            val sp = SyncPoint(p1.id, p1.latitude, p1.longitude, p1.accuracy, p1.measuredAt())
            val base = SyncRequest(state.deviceId, "", 80)
            val oneSize = client.payloadSize(base.copy(locations = listOf(sp)))
            val padding = 1_048_576 - oneSize - 20
            val huge = state.copy(defaultName = "x".repeat(padding))
            assertEquals(SyncCycleResult.Complete, coordinator(it).sync(huge))
            assertEquals(listOf(1, 1), sizes)
            db.locationQueueDao().insert(point())
            assertTrue(coordinator(it).sync(state.copy(defaultName = "x".repeat(1_048_576))) is SyncCycleResult.Failed)
            assertEquals(1, db.locationQueueDao().batch().size)
        }
    }

    @Test fun concurrentCyclesDoNotOverlap() = runBlocking {
        db.locationQueueDao().insert(point())
        var active = 0; var maximum = 0
        http { request -> active++; maximum = maxOf(maximum, active); delay(100); active--; response(request.locations.map { it.id }) }.use {
            val first = async { coordinator(it).sync(state) }
            val second = async { coordinator(it).sync(state) }
            assertEquals(SyncCycleResult.Complete, first.await())
            assertEquals(SyncCycleResult.Complete, second.await())
        }
        assertEquals(1, maximum)
    }

    @Test fun httpAndInvalidResponseDoNotDelete() = runBlocking {
        val p = point(); db.locationQueueDao().insert(p)
        HttpClient(MockEngine { respond("unavailable", HttpStatusCode.ServiceUnavailable) }) { install(HttpTimeout) }.use {
            assertTrue(coordinator(it).sync(state) is SyncCycleResult.Failed)
        }
        http { "{}" }.use { assertTrue(coordinator(it).sync(state) is SyncCycleResult.Failed) }
        assertEquals(p, db.locationQueueDao().batch().single())
    }

    @Test fun transientAndInvalidPointsDoNotBlockLaterPages() = runBlocking {
        val future = point().copy(measuredAtMicros = point().measuredAtMicros - 3)
        val unknown = point().copy(measuredAtMicros = point().measuredAtMicros - 2)
        val invalid = point().copy(id = "invalid-uuid", measuredAtMicros = point().measuredAtMicros - 1)
        listOf(future, unknown, invalid).forEach { db.locationQueueDao().insert(it) }
        repeat(501) { db.locationQueueDao().insert(point()) }
        var calls = 0
        val attempts = mutableListOf<SyncRequest>()
        var retry = false
        http { request ->
            calls++
            attempts.add(request)
            val rejected = if (retry) emptyMap() else request.locations.mapNotNull {
                when (it.id) {
                    future.id -> it.id to "future_timestamp"
                    unknown.id -> it.id to "new_temporary_reason"
                    else -> null
                }
            }.toMap()
            response(request.locations.map { it.id }.filterNot { it in rejected }, rejected)
        }.use {
            val sync = coordinator(it)
            assertEquals(SyncCycleResult.Deferred, sync.sync(state))
            assertEquals(2, calls)
            assertEquals(setOf(future.id, unknown.id), db.locationQueueDao().batch().map { it.id }.toSet())
            assertEquals("invalid_id", db.locationQueueDao().rejected(10).single().rejectionReason)
            val firstFuture = attempts.flatMap { it.locations }.single { it.id == future.id }
            retry = true
            assertEquals(SyncCycleResult.Complete, sync.sync(state))
            val retriedFuture = attempts.last().locations.single { it.id == future.id }
            assertEquals(firstFuture, retriedFuture)
            assertTrue(db.locationQueueDao().batch().isEmpty())
        }
    }

    @Test fun failedAcknowledgementDeleteRetainsPointForRetry() = runBlocking {
        val point = point()
        db.locationQueueDao().insert(point)
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER fail_ack BEFORE DELETE ON location_queue BEGIN SELECT RAISE(ABORT, 'storage full'); END",
        )
        val requests = mutableListOf<SyncRequest>()
        http { request -> requests.add(request); response(request.locations.map { it.id }) }.use {
            val sync = coordinator(it)
            try { sync.sync(state); fail("expected database failure") } catch (_: android.database.SQLException) { }
            assertEquals(point, db.locationQueueDao().batch().single())
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_ack")
            assertEquals(SyncCycleResult.Complete, sync.sync(state))
            assertEquals(requests[0].locations, requests[1].locations)
            assertTrue(db.locationQueueDao().batch().isEmpty())
        }
    }

    @Test fun expiredPointsArePrunedBeforeSending() = runBlocking {
        val current = point()
        val now = current.measuredAtMicros / 1_000
        val cutoff = com.stambulo.tracker.data.local.LocationQueueDao.cutoffMicros(now * 1_000)
        val expired = point().copy(measuredAtMicros = cutoff - 1)
        db.locationQueueDao().insert(expired)
        db.locationQueueDao().insert(current)
        http { request ->
            assertEquals(listOf(current.id), request.locations.map { it.id })
            response(request.locations.map { it.id })
        }.use {
            val sync = SyncCoordinator(db.locationQueueDao(), SyncClient("https://test.invalid", it), { now }, { 1 })
            assertEquals(SyncCycleResult.Complete, sync.sync(state))
        }
        assertEquals("EXPIRED", db.diagnosticEventDao().latest(1).single().event)
    }
}

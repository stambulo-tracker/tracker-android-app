package com.stambulo.tracker.service

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.stambulo.tracker.data.local.LocationQueueDao
import com.stambulo.tracker.data.local.QueuedLocation
import com.stambulo.tracker.data.local.TrackerDatabase
import com.stambulo.tracker.location.FreshLocationResult
import com.stambulo.tracker.location.LocationFix
import com.stambulo.tracker.network.SyncClient
import com.stambulo.tracker.network.SyncRequest
import com.stambulo.tracker.network.SyncResponse
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.content.TextContent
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
class TrackingCycleIntegrationTest {
    private lateinit var db: TrackerDatabase
    private val state = SyncDeviceState("device", "Phone", 80)
    private val now = Instant.parse("2026-11-24T12:00:00Z").toEpochMilli()
    private val fix = FreshLocationResult.Success(LocationFix(47.0, 28.0, 5f, now, 500))
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    @Before fun setup() { db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), TrackerDatabase::class.java).build() }
    @After fun close() = db.close()

    private fun client(handler: suspend (SyncRequest) -> String) = HttpClient(MockEngine { request ->
        respond(handler(json.decodeFromString((request.body as TextContent).text)))
    }) { install(HttpTimeout) }
    private fun response(ids: List<String>) = json.encodeToString(SyncResponse.serializer(), SyncResponse(ids, emptyMap()))
    private fun cycle(gps: suspend () -> FreshLocationResult, http: HttpClient): TrackingCycle {
        val dao = db.locationQueueDao()
        val sync = SyncCoordinator(dao, SyncClient("https://test.invalid", http), { now }, { 10 })
        return TrackingCycle({ state }, gps, { dao.insert(it) }, { sync.sync(it) },
            { dao.pruneExpired(now * 1000, now, 10) })
    }

    @Test fun freshLocationIsStoredBeforeAck() = runBlocking {
        client { request ->
            assertEquals(request.locations.single().id, db.locationQueueDao().batch().single().id)
            response(request.locations.map { it.id })
        }.use {
            val result = cycle({ fix }, it).run() as TrackingCycleResult.Completed
            assertNotNull(result.queuedId); assertEquals(SyncCycleResult.Complete, result.sync)
            assertTrue(db.locationQueueDao().batch().isEmpty())
        }
    }

    @Test fun failedFixInsertStillSendsExistingQueue() = runBlocking {
        val saved = QueuedLocation.create(47.0, 28.0, 5f, Instant.ofEpochMilli(now))
        db.locationQueueDao().insert(saved)
        var reported = false
        client { request ->
            assertEquals(listOf(saved.id), request.locations.map { it.id })
            response(request.locations.map { it.id })
        }.use {
            val sync = SyncCoordinator(db.locationQueueDao(), SyncClient("https://test.invalid", it), { now }, { 1 })
            val cycle = TrackingCycle({ state }, { fix }, { error("disk full") }, { sync.sync(it) }, { 0 },
                onPersistFailure = { reported = true })
            val result = cycle.run() as TrackingCycleResult.Failed
            assertEquals(TrackingCycleStage.PERSIST, result.stage)
            assertNull(result.queuedId)
            assertEquals(SyncCycleResult.Complete, result.sync)
            assertTrue(reported)
            assertTrue(db.locationQueueDao().batch().isEmpty())
        }
    }

    @Test fun offlineThenOnlineReplaysBothIdenticalFixes() = runBlocking {
        var online = false; val requests = mutableListOf<SyncRequest>()
        client { request -> requests.add(request); if (!online) throw IOException("offline"); response(request.locations.map { it.id }) }.use {
            val tracking = cycle({ fix }, it)
            assertTrue((tracking.run() as TrackingCycleResult.Completed).sync is SyncCycleResult.Failed)
            assertTrue((tracking.run() as TrackingCycleResult.Completed).sync is SyncCycleResult.Failed)
            val queued = db.locationQueueDao().batch()
            assertEquals(2, queued.size); assertNotEquals(queued[0].id, queued[1].id)
            online = true
            val result = cycle({ FreshLocationResult.Timeout }, it).run() as TrackingCycleResult.Completed
            assertEquals(SyncCycleResult.Complete, result.sync); assertNull(result.queuedId)
            assertEquals(queued.map { it.id }.toSet(), requests.last().locations.map { it.id }.toSet())
            assertTrue(db.locationQueueDao().batch().isEmpty())
        }
    }

    @Test fun emptyStateAndRetentionAfterNetworkFailure() = runBlocking {
        val dao = db.locationQueueDao()
        val old = QueuedLocation.create(47.0, 28.0, null, Instant.ofEpochMilli(now))
        val boundary = QueuedLocation.create(47.0, 28.0, null, Instant.ofEpochMilli(now))
        val cutoff = LocationQueueDao.cutoffMicros(now * 1000)
        dao.insert(old.copy(measuredAtMicros = cutoff - 1)); dao.insert(boundary.copy(measuredAtMicros = cutoff))
        client { throw IOException("offline") }.use {
            val result = cycle({ FreshLocationResult.PermissionDenied }, it).run() as TrackingCycleResult.Completed
            assertEquals(0, result.expiredCount); assertTrue(result.sync is SyncCycleResult.Failed)
            assertEquals(boundary.id, dao.batch().single().id)
            assertEquals("EXPIRED", db.diagnosticEventDao().latest(1).single().event)
        }
        dao.deleteAcknowledged(setOf(boundary.id))
        client { request -> assertTrue(request.locations.isEmpty()); assertEquals(80, request.batteryLevel); response(emptyList()) }.use {
            assertEquals(SyncCycleResult.Complete, (cycle({ FreshLocationResult.Timeout }, it).run() as TrackingCycleResult.Completed).sync)
        }
    }

    @Test fun futureTimestampIsDeferredWithoutDeletingPoint() = runBlocking {
        client { request ->
            json.encodeToString(SyncResponse.serializer(), SyncResponse(emptyList(),
                mapOf(request.locations.single().id to "future_timestamp")))
        }.use {
            val result = cycle({ fix.copy(fix = fix.fix.copy(measuredAtMillis = now + 600_000)) }, it).run()
                as TrackingCycleResult.Completed
            assertEquals(SyncCycleResult.Deferred, result.sync)
            assertEquals(result.queuedId, db.locationQueueDao().batch().single().id)
        }
    }
}

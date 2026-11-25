package com.stambulo.tracker.data.local

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant

@RunWith(AndroidJUnit4::class)
class LocationQueueTest {
    private lateinit var db: TrackerDatabase
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val name = "queue-fresh-install-test.db"
    private val time = Instant.parse("2026-11-24T12:00:00.123456Z")

    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(ctx, TrackerDatabase::class.java).build()
    }

    @After fun close() {
        db.close()
        ctx.deleteDatabase(name)
    }

    private fun point(at: Instant = time) = QueuedLocation.create(47.0, 28.0, 5f, at)

    @Test fun persistenceOrderAcknowledgementsAndRejection() = runBlocking {
        val dao = db.locationQueueDao()
        val first = point(time.minusSeconds(1))
        val sameA = point()
        val sameB = point()
        assertNotEquals(sameA.id, sameB.id)
        dao.insert(sameB)
        dao.insert(first)
        dao.insert(sameA)
        val expected = listOf(first) + listOf(sameA, sameB).sortedBy { it.id }
        assertEquals(expected, dao.batch())
        assertEquals("2026-11-24T12:00:00.123456Z", dao.batch().last().measuredAt())
        assertEquals(expected.take(2), dao.batch(2))
        assertEquals(1, dao.deleteAcknowledged(setOf(first.id)))
        assertEquals(expected.drop(1), dao.batch())
        assertTrue(dao.quarantine(sameA.id, "id_conflict", 100, 50))
        assertEquals(listOf(sameB), dao.batch())
        assertEquals(listOf(sameA.id), dao.rejected(10).map { it.id })
        assertEquals("REJECTED", db.diagnosticEventDao().latest(1).single().event)
        assertEquals(1, dao.retryRejected(sameA.id))
        assertEquals(expected.drop(1), dao.batch())
        try { dao.batch(501); fail("expected batch limit") } catch (_: IllegalArgumentException) { }
    }

    @Test fun retentionBoundaryAndDiagnostics() = runBlocking {
        val dao = db.locationQueueDao()
        val now = point().measuredAtMicros
        val cutoff = LocationQueueDao.cutoffMicros(now)
        val old = point().copy(measuredAtMicros = cutoff - 1)
        val boundary = point().copy(measuredAtMicros = cutoff)
        val fresh = point()
        listOf(old, boundary, fresh).forEach { dao.insert(it) }
        assertEquals(1, dao.pruneExpired(now, 100, 50))
        assertEquals(listOf(boundary, fresh), dao.batch())
        val event = db.diagnosticEventDao().latest(1).single()
        assertEquals("EXPIRED", event.event)
        assertEquals("count=1", event.details)
        assertEquals(0, dao.pruneExpired(now, 101, 51))
        assertEquals(1, db.diagnosticEventDao().latest(10).size)
    }

    @Test fun concurrentInsertAndDelete() = runBlocking {
        val dao = db.locationQueueDao()
        val points = (0 until 100).map { point() }
        points.map { p -> async(Dispatchers.IO) { dao.insert(p) } }.awaitAll()
        assertEquals(points.map { it.id }.toSet(), dao.batch().map { it.id }.toSet())
        points.chunked(10).map { chunk -> async(Dispatchers.IO) {
            dao.deleteAcknowledged(chunk.map { it.id }.toSet())
        } }.awaitAll()
        assertTrue(dao.batch().isEmpty())
    }

    @Test fun queueEventsAlsoTrimDiagnostics() = runBlocking {
        repeat(1_005) {
            db.diagnosticEventDao().insert(DiagnosticEventEntity(timestamp = it.toLong(), elapsedRealtime = it.toLong(),
                category = "test", event = "old", details = ""))
        }
        val p = point()
        db.locationQueueDao().insert(p)
        assertTrue(db.locationQueueDao().quarantine(p.id, "id_conflict", 2_000, 2_000))
        val rows = db.diagnosticEventDao().latest(2_000)
        assertEquals(1_000, rows.size)
        assertEquals("REJECTED", rows.first().event)
    }

    @Test fun freshDatabaseCreatesSchemaAndPersistsAcrossReopen() = runBlocking {
        ctx.deleteDatabase(name)
        val created = point()
        val initial = Room.databaseBuilder(ctx, TrackerDatabase::class.java, name).build()
        try {
            assertTrue(initial.locationQueueDao().batch().isEmpty())
            initial.locationQueueDao().insert(created)
            initial.diagnosticEventDao().insert(DiagnosticEventEntity(timestamp = 1, elapsedRealtime = 2,
                category = "test", event = "created", details = ""))
            val tables = mutableSetOf<String>()
            initial.openHelper.readableDatabase.query("SELECT name FROM sqlite_master WHERE type = 'table'").use {
                while (it.moveToNext()) tables.add(it.getString(0))
            }
            assertTrue(tables.containsAll(setOf("location_queue", "diagnostic_events")))
            assertFalse(tables.contains("pending_locations"))
            assertFalse(tables.contains("location_queue_v2"))
        } finally { initial.close() }
        val reopened = Room.databaseBuilder(ctx, TrackerDatabase::class.java, name).build()
        try {
            assertEquals(created, reopened.locationQueueDao().batch().single())
            assertEquals("created", reopened.diagnosticEventDao().latest(10).single().event)
        } finally { reopened.close() }
    }
}

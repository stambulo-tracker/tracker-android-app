package com.stambulo.tracker.service

import com.stambulo.tracker.model.LocationPoint
import com.stambulo.tracker.model.TrackingMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LocationStartSchedulerTest {
    @Test
    fun `missing location starts immediately`() = runTest {
        val fixture = Fixture(this)
        fixture.scheduler.setMode(TrackingMode.COARSE)
        runCurrent()
        assertEquals(listOf(1_800_000L), fixture.intervals)
        fixture.close()
    }

    @Test
    fun `fresh location waits only remaining time`() = runTest {
        val fixture = Fixture(this, MemoryStore(point(BASE_TIME - 10_000)))
        fixture.scheduler.setMode(TrackingMode.PRECISE)
        runCurrent()
        advanceTimeBy(19_999)
        runCurrent()
        assertTrue(fixture.intervals.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(30_000L), fixture.intervals)
        fixture.close()
    }

    @Test
    fun `old and exactly due locations start immediately`() = runTest {
        for (age in listOf(30_000L, 30_001L)) {
            val fixture = Fixture(this, MemoryStore(point(BASE_TIME + testScheduler.currentTime - age)))
            fixture.scheduler.setMode(TrackingMode.PRECISE)
            runCurrent()
            assertEquals(listOf(30_000L), fixture.intervals)
            fixture.close()
            runCurrent()
        }
    }

    @Test
    fun `coarse to precise cancels long wait and requests immediately`() = runTest {
        val fixture = Fixture(this, MemoryStore(point(BASE_TIME - 10_000)))
        fixture.scheduler.setMode(TrackingMode.COARSE)
        runCurrent()
        assertTrue(fixture.intervals.isEmpty())
        fixture.scheduler.setMode(TrackingMode.PRECISE)
        runCurrent()
        assertEquals(listOf(30_000L), fixture.intervals)
        assertTrue(fixture.delivered.isEmpty())
        val freshPoint = point(BASE_TIME)
        fixture.callbacks.single()(freshPoint)
        assertEquals(listOf(freshPoint), fixture.delivered)
        fixture.close()
    }

    @Test
    fun `precise to coarse recalculates remaining wait from acquisition`() = runTest {
        val fixture = Fixture(this, MemoryStore(point(BASE_TIME - 10_000)))
        fixture.scheduler.setMode(TrackingMode.PRECISE)
        runCurrent()
        advanceTimeBy(5_000)
        fixture.scheduler.setMode(TrackingMode.COARSE)
        runCurrent()
        advanceTimeBy(1_784_999)
        runCurrent()
        assertTrue(fixture.intervals.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(1_800_000L), fixture.intervals)
        fixture.close()
    }

    @Test
    fun `same mode resets neither waiting timer nor active subscription`() = runTest {
        val fixture = Fixture(this, MemoryStore(point(BASE_TIME)))
        fixture.scheduler.setMode(TrackingMode.PRECISE)
        runCurrent()
        advanceTimeBy(10_000)
        fixture.scheduler.setMode(TrackingMode.PRECISE)
        runCurrent()
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(1, fixture.intervals.size)
        fixture.scheduler.setMode(TrackingMode.PRECISE)
        runCurrent()
        assertEquals(1, fixture.intervals.size)
        assertEquals(1, fixture.active)
        fixture.close()
    }

    @Test
    fun `restart uses acquired timestamp saved before delivery independently of upload`() = runTest {
        val store = MemoryStore()
        val first = Fixture(this, store)
        first.scheduler.setMode(TrackingMode.PRECISE)
        runCurrent()
        val acquired = point(BASE_TIME)
        first.callbacks.single()(acquired)
        assertEquals(listOf(acquired), first.delivered)
        first.close()
        runCurrent()
        advanceTimeBy(10_000)
        val restarted = Fixture(this, store)
        restarted.scheduler.setMode(TrackingMode.PRECISE)
        runCurrent()
        advanceTimeBy(19_999)
        runCurrent()
        assertTrue(restarted.intervals.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, restarted.intervals.size)
        restarted.close()
    }

    @Test
    fun `cancellation and idle during wait never request location or report failure`() = runTest {
        val fixture = Fixture(this, MemoryStore(point(BASE_TIME)))
        fixture.scheduler.setMode(TrackingMode.PRECISE)
        runCurrent()
        fixture.scheduler.setMode(TrackingMode.IDLE)
        runCurrent()
        advanceTimeBy(30_000)
        runCurrent()
        assertTrue(fixture.intervals.isEmpty())
        fixture.scheduler.setMode(TrackingMode.COARSE)
        runCurrent()
        fixture.close()
        runCurrent()
        advanceTimeBy(1_800_000)
        runCurrent()
        assertTrue(fixture.intervals.isEmpty())
        assertTrue(fixture.failures.isEmpty())
    }

    @Test
    fun `mode switch waits for cleanup and ignores late old callbacks`() = runTest {
        val fixture = Fixture(this, cleanupDelay = 100)
        fixture.scheduler.setMode(TrackingMode.COARSE)
        runCurrent()
        val oldCallback = fixture.callbacks.single()
        fixture.scheduler.setMode(TrackingMode.PRECISE)
        runCurrent()
        oldCallback(point(BASE_TIME))
        assertTrue(fixture.delivered.isEmpty())
        assertEquals(1, fixture.intervals.size)
        advanceTimeBy(100)
        runCurrent()
        assertEquals(listOf(1_800_000L, 30_000L), fixture.intervals)
        assertEquals(1, fixture.maxActive)
        fixture.close()
    }

    @Test
    fun `duplicate or out of order fixes are not delivered as new`() = runTest {
        val fixture = Fixture(this)
        fixture.scheduler.setMode(TrackingMode.PRECISE)
        runCurrent()
        val callback = fixture.callbacks.single()
        callback(point(BASE_TIME - 1))
        callback(point(BASE_TIME - 1))
        callback(point(BASE_TIME - 2))
        assertEquals(listOf(point(BASE_TIME - 1)), fixture.delivered)
        fixture.close()
    }

    @Test
    fun `invalid or future stored timestamp does not defer first request`() {
        assertEquals(0L, firstLocationDelay(BASE_TIME, null, 30_000))
        assertEquals(0L, firstLocationDelay(BASE_TIME, 0, 30_000))
        assertEquals(0L, firstLocationDelay(BASE_TIME, BASE_TIME + 1, 30_000))
    }

    private class MemoryStore(var point: LocationPoint? = null) : LastLocationStore {
        override fun read() = point
        override fun save(point: LocationPoint) { this.point = point }
    }

    private class Fixture(
        testScope: TestScope,
        val store: MemoryStore = MemoryStore(),
        cleanupDelay: Long = 0
    ) {
        private val scope = CoroutineScope(testScope.coroutineContext + SupervisorJob())
        val intervals = mutableListOf<Long>()
        val callbacks = mutableListOf<(LocationPoint) -> Unit>()
        val delivered = mutableListOf<LocationPoint>()
        val failures = mutableListOf<Exception>()
        var active = 0
        var maxActive = 0
        val scheduler = LocationStartScheduler(
            scope, store, { BASE_TIME + testScope.testScheduler.currentTime },
            subscribe = { interval, callback ->
                intervals += interval
                callbacks += callback
                active++
                maxActive = maxOf(maxActive, active)
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { delay(cleanupDelay) }
                    active--
                }
            },
            onLocation = { point ->
                assertEquals(point, store.point)
                delivered += point
            },
            onFailure = failures::add
        )
        fun close() = scope.cancel()
    }

    private companion object {
        const val BASE_TIME = 1_790_000_000_000L
        fun point(timestamp: Long) = LocationPoint("device", 47.0, 28.0, 4f, timestamp)
    }
}

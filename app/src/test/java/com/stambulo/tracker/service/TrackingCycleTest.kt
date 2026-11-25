package com.stambulo.tracker.service

import com.stambulo.tracker.data.local.QueuedLocation
import com.stambulo.tracker.location.FreshLocationResult
import com.stambulo.tracker.location.LocationFix
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TrackingCycleTest {
    private val state = SyncDeviceState("device", "phone", 80)
    private val gps = FreshLocationResult.Success(LocationFix(47.0, 28.0, 5f, 1_700_000_000_123, 100))

    @Test fun `save precedes sync and cleanup`() =
        runTest {
            val events = mutableListOf<String>()
            var saved: QueuedLocation? = null
            val cycle =
                TrackingCycle(
                    {
                        events += "state"
                        state
                    },
                    {
                        events += "gps"
                        gps
                    },
                    {
                        events += "save"
                        saved = it
                    },
                    {
                        events += "sync"
                        assertNotNull(saved)
                        SyncCycleResult.Complete
                    },
                    {
                        events += "cleanup"
                        0
                    },
                )
            val result = cycle.run() as TrackingCycleResult.Completed
            assertEquals(listOf("state", "gps", "save", "sync", "cleanup"), events)
            assertEquals(saved?.id, result.queuedId)
            assertEquals(1_700_000_000_123_000L, saved?.measuredAtMicros)
        }

    @Test fun `no location still syncs state and cleanup`() =
        runTest {
            for (failure in listOf(FreshLocationResult.Timeout, FreshLocationResult.PermissionDenied)) {
                var sent = false
                val cycle =
                    TrackingCycle(
                        { state },
                        { failure },
                        { fail("unexpected point") },
                        {
                            assertEquals(state, it)
                            sent = true
                            SyncCycleResult.Complete
                        },
                        { 1 },
                    )
                val result = cycle.run() as TrackingCycleResult.Completed
                assertEquals(failure, result.location)
                assertNull(result.queuedId)
                assertTrue(sent)
                assertEquals(1, result.expiredCount)
            }
        }

    @Test fun `persistence failure still synchronizes stored queue`() =
        runTest {
            var sent = false
            val cycle =
                TrackingCycle(
                    { state },
                    { gps },
                    { error("db error") },
                    {
                        sent = true
                        SyncCycleResult.Complete
                    },
                    { 0 },
                )
            val result = cycle.run() as TrackingCycleResult.Failed
            assertEquals(TrackingCycleStage.PERSIST, result.stage)
            assertNull(result.queuedId)
            assertEquals(SyncCycleResult.Complete, result.sync)
            assertTrue(sent)
        }

    @Test fun `identical measurements create separate uuids`() =
        runTest {
            val stored = mutableListOf<QueuedLocation>()
            val cycle = TrackingCycle({ state }, { gps }, { stored += it }, { SyncCycleResult.Complete }, { 0 })
            cycle.run()
            cycle.run()
            assertEquals(2, stored.size)
            assertNotEquals(stored[0].id, stored[1].id)
            assertEquals(stored[0].latitude, stored[1].latitude, 0.0)
        }

    @Test fun `overlapping instances run sequentially`() =
        runTest {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var calls = 0
            val cycle =
                TrackingCycle(
                    { state },
                    {
                        calls++
                        if (calls == 1) {
                            entered.complete(Unit)
                            release.await()
                        }
                        gps
                    },
                    {},
                    { SyncCycleResult.Complete },
                    { 0 },
                )
            val first = async { cycle.run() }
            entered.await()
            val second = async { cycle.run() }
            runCurrent()
            assertEquals(1, calls)
            release.complete(Unit)
            first.await()
            second.await()
            assertEquals(2, calls)
        }

    @Test fun `cancellation during gps or sync propagates`() =
        runTest {
            for (cancelInSync in listOf(false, true)) {
                var released = false
                var saved = false

                suspend fun waitForever(): Nothing =
                    try {
                        awaitCancellation()
                    } finally {
                        released = true
                    }
                val cycle =
                    TrackingCycle(
                        { state },
                        {
                            if (!cancelInSync) waitForever()
                            gps
                        },
                        { saved = true },
                        {
                            if (cancelInSync) waitForever()
                            SyncCycleResult.Complete
                        },
                        {
                            fail("cleanup after cancel")
                            0
                        },
                    )
                val job = async { cycle.run() }
                runCurrent()
                job.cancelAndJoin()
                assertTrue(released)
                assertEquals(cancelInSync, saved)
            }
        }
}

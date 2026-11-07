package com.stambulo.tracker.service

import com.stambulo.tracker.model.TrackingMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TrackingWorkTest {
    @Test
    fun `active modes are delegated to the location scheduler without an intermediate idle`() {
        val events = mutableListOf<String>()

        applyTrackingMode(TrackingMode.COARSE, { events += "stop" }, { events += "start:$it" })
        applyTrackingMode(TrackingMode.PRECISE, { events += "stop" }, { events += "start:$it" })

        assertEquals(listOf("start:COARSE", "start:PRECISE"), events)
    }

    @Test
    fun `idle stops location updates without starting another request`() {
        val events = mutableListOf<String>()

        applyTrackingMode(TrackingMode.IDLE, { events += "stop" }, { events += "start:$it" })

        assertEquals(listOf("stop"), events)
    }

    @Test
    fun `heartbeat runs on schedule independently of tracking mode`() = runTest {
        var trackingMode = TrackingMode.IDLE
        var heartbeatCount = 0
        val job = backgroundScope.launchHeartbeatLoop(
            nowMillis = { testScheduler.currentTime },
            sendHeartbeat = { heartbeatCount++ },
            onFailure = { throw it }
        )

        runCurrent()
        assertEquals(1, heartbeatCount)

        trackingMode = TrackingMode.COARSE
        advanceTimeBy(120_000L)
        runCurrent()
        assertEquals(2, heartbeatCount)

        trackingMode = TrackingMode.PRECISE
        advanceTimeBy(120_000L)
        runCurrent()
        assertEquals(3, heartbeatCount)
        job.cancel()
        assertEquals(TrackingMode.PRECISE, trackingMode)
    }

    @Test
    fun `heartbeat retries after a failed send`() = runTest {
        var attempts = 0
        val failures = mutableListOf<Exception>()
        backgroundScope.launchHeartbeatLoop(
            nowMillis = { testScheduler.currentTime },
            sendHeartbeat = {
                attempts++
                if (attempts == 1) error("temporary network failure")
            },
            onFailure = failures::add
        )

        runCurrent()
        advanceTimeBy(20_000L)
        runCurrent()

        assertEquals(2, attempts)
        assertEquals(1, failures.size)
    }

    @Test
    fun `heartbeat cancellation is rethrown and is not reported as a send failure`() = runTest {
        val failures = mutableListOf<Exception>()
        val job = backgroundScope.launchHeartbeatLoop(
            nowMillis = { testScheduler.currentTime },
            sendHeartbeat = { throw CancellationException("service stopped") },
            onFailure = failures::add
        )

        runCurrent()

        assertTrue(job.isCancelled)
        assertTrue(failures.isEmpty())
    }
}

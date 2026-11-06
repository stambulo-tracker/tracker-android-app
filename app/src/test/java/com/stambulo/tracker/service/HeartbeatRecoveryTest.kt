package com.stambulo.tracker.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HeartbeatRecoveryTest {
    @Test
    fun `continuous failure follows all retry windows and logs only transitions`() = runTest {
        val times = mutableListOf<Long>()
        val transitions = mutableListOf<Boolean>()
        backgroundScope.launchHeartbeatLoop(
            nowMillis = { testScheduler.currentTime },
            sendHeartbeat = { times += testScheduler.currentTime; error("offline") },
            onFailure = {},
            onRecoveryChanged = transitions::add
        )
        runCurrent()
        assertEquals(listOf(0L), times)
        advanceTimeBy(600_000)
        runCurrent()
        val expected = (0L..120_000L step 20_000L).toList() + (150_000L..600_000L step 30_000L).toList()
        assertEquals(expected, times)
        advanceTimeBy(119_999)
        runCurrent()
        assertEquals(600_000L, times.last())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(720_000L, times.last())
        assertEquals(listOf(true), transitions)
    }

    @Test
    fun `success clears outage and a later failure starts a fresh fast window`() = runTest {
        val times = mutableListOf<Long>()
        val transitions = mutableListOf<Boolean>()
        backgroundScope.launchHeartbeatLoop(
            nowMillis = { testScheduler.currentTime },
            sendHeartbeat = {
                times += testScheduler.currentTime
                if (times.size != 8) error("offline")
            },
            onFailure = {},
            onRecoveryChanged = transitions::add
        )
        runCurrent()
        advanceTimeBy(150_000)
        runCurrent()
        assertEquals(150_000L, times.last())
        advanceTimeBy(119_999)
        runCurrent()
        assertEquals(8, times.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(270_000L, times.last())
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(290_000L, times.last())
        assertEquals(listOf(true, false, true), transitions)
    }

    @Test
    fun `interval is measured from completion and outage starts at first failure completion`() = runTest {
        val times = mutableListOf<Long>()
        backgroundScope.launchHeartbeatLoop(
            nowMillis = { testScheduler.currentTime },
            sendHeartbeat = { times += testScheduler.currentTime; delay(10_000); error("offline") },
            onFailure = {}
        )
        runCurrent()
        advanceTimeBy(29_999)
        runCurrent()
        assertEquals(listOf(0L), times)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(0L, 30_000L), times)
    }

    @Test
    fun `network recovery interrupts normal wait then returns to normal interval`() = runTest {
        val source = FakeNetworkRecoverySource()
        val times = mutableListOf<Long>()
        backgroundScope.launchHeartbeatLoop(
            nowMillis = { testScheduler.currentTime },
            sendHeartbeat = { times += testScheduler.currentTime },
            onFailure = { throw it },
            networkRecovery = source
        )
        runCurrent()
        advanceTimeBy(10_000)
        source.recover()
        runCurrent()
        assertEquals(listOf(0L, 10_000L), times)
        advanceTimeBy(119_999)
        runCurrent()
        assertEquals(2, times.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(130_000L, times.last())
    }

    @Test
    fun `failed network attempt keeps adaptive recovery schedule`() = runTest {
        val source = FakeNetworkRecoverySource()
        val times = mutableListOf<Long>()
        backgroundScope.launchHeartbeatLoop(
            nowMillis = { testScheduler.currentTime },
            sendHeartbeat = { times += testScheduler.currentTime; error("backend down") },
            onFailure = {},
            networkRecovery = source
        )
        runCurrent()
        advanceTimeBy(5_000)
        source.recover()
        runCurrent()
        advanceTimeBy(20_000)
        runCurrent()
        assertEquals(listOf(0L, 5_000L, 25_000L), times)
    }

    @Test
    fun `network events during send are retained and coalesced without parallel requests`() = runTest {
        val source = FakeNetworkRecoverySource()
        val release = CompletableDeferred<Unit>()
        var attempts = 0
        var active = 0
        var maxActive = 0
        backgroundScope.launchHeartbeatLoop(
            nowMillis = { testScheduler.currentTime },
            sendHeartbeat = {
                attempts++
                active++
                maxActive = maxOf(maxActive, active)
                if (attempts == 1) release.await()
                active--
            },
            onFailure = { throw it },
            networkRecovery = source
        )
        runCurrent()
        repeat(100) { source.recover() }
        runCurrent()
        assertEquals(1, attempts)
        release.complete(Unit)
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(1, maxActive)
        advanceTimeBy(119_999)
        runCurrent()
        assertEquals(2, attempts)
    }

    @Test
    fun `frequent network requests are rate limited and pending request is kept`() = runTest {
        val source = FakeNetworkRecoverySource()
        val times = mutableListOf<Long>()
        backgroundScope.launchHeartbeatLoop(
            nowMillis = { testScheduler.currentTime },
            sendHeartbeat = { times += testScheduler.currentTime },
            onFailure = { throw it },
            networkRecovery = source
        )
        runCurrent()
        source.recover()
        runCurrent()
        advanceTimeBy(1_000)
        repeat(100) { source.recover() }
        runCurrent()
        advanceTimeBy(3_999)
        runCurrent()
        assertEquals(listOf(0L, 0L), times)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(0L, 0L, 5_000L), times)
    }

    @Test
    fun `service scope cancellation cancels in flight send and releases callback`() = runTest {
        val source = FakeNetworkRecoverySource()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val failures = mutableListOf<Exception>()
        var sendCancelled = false
        var attempts = 0
        val job = scope.launchHeartbeatLoop(
            nowMillis = { testScheduler.currentTime },
            sendHeartbeat = {
                attempts++
                try { CompletableDeferred<Unit>().await() } finally { sendCancelled = true }
            },
            onFailure = failures::add,
            networkRecovery = source
        )
        runCurrent()
        assertEquals(1, source.registrations)
        scope.cancel()
        runCurrent()
        assertTrue(job.isCancelled)
        assertTrue(sendCancelled)
        assertTrue(failures.isEmpty())
        assertEquals(1, source.closes)
        source.recover()
        advanceTimeBy(1_000_000)
        runCurrent()
        assertEquals(1, attempts)
    }

    @Test
    fun `cancellation exception releases callback without reporting network failure`() = runTest {
        val source = FakeNetworkRecoverySource()
        val failures = mutableListOf<Exception>()
        val job = backgroundScope.launchHeartbeatLoop(
            nowMillis = { testScheduler.currentTime },
            sendHeartbeat = { throw CancellationException("stopped") },
            onFailure = failures::add,
            networkRecovery = source
        )
        runCurrent()
        assertTrue(job.isCancelled)
        assertTrue(failures.isEmpty())
        assertEquals(1, source.closes)
    }

    @Test
    fun `stopping during interval releases callback and stops future attempts`() = runTest {
        val source = FakeNetworkRecoverySource()
        var attempts = 0
        val job = backgroundScope.launchHeartbeatLoop(
            nowMillis = { testScheduler.currentTime },
            sendHeartbeat = { attempts++ },
            onFailure = { throw it },
            networkRecovery = source
        )
        runCurrent()
        job.cancel()
        runCurrent()
        source.recover()
        advanceTimeBy(240_000)
        runCurrent()
        assertEquals(1, attempts)
        assertEquals(1, source.closes)
        assertFalse(job.isActive)
    }

    private class FakeNetworkRecoverySource : NetworkRecoverySource {
        private var callback: (() -> Unit)? = null
        var registrations = 0
        var closes = 0

        override fun subscribe(onRecovery: () -> Unit): AutoCloseable {
            registrations++
            callback = onRecovery
            // Keep the callback to simulate a late OS event after unregistration.
            return AutoCloseable { closes++ }
        }

        fun recover() { callback?.invoke() }
    }
}

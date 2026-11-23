package com.stambulo.tracker.service

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HeartbeatDiagnosticsTest {
    @Test
    fun `diagnostic callbacks observe attempts and waits without changing interval`() = runTest {
        val attempts = mutableListOf<Long>()
        val waits = mutableListOf<Pair<Long, Long>>()
        backgroundScope.launchHeartbeatLoop(
            nowMillis = { testScheduler.currentTime },
            sendHeartbeat = {},
            onFailure = { throw it },
            onAttempt = { _, now -> attempts += now },
            onWaitCompleted = { planned, actual -> waits += planned to actual }
        )
        runCurrent()
        assertEquals(listOf(0L), attempts)
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(listOf(0L, 120_000L), attempts)
        assertEquals(listOf(120_000L to 120_000L), waits)
    }
}

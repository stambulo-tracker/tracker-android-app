package com.stambulo.tracker.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeartbeatRetryPolicyTest {
    @Test
    fun `retry window boundaries are relative to first failed completion`() {
        var now = 50_000L
        val policy = HeartbeatRetryPolicy { now }
        assertEquals(120_000L, policy.nextDelayMillis())
        assertFalse(policy.isRecovering)
        policy.failed()
        assertTrue(policy.isRecovering)
        assertEquals(20_000L, policy.nextDelayMillis())
        now += 119_999
        policy.failed()
        assertEquals(20_000L, policy.nextDelayMillis())
        now++
        assertEquals(30_000L, policy.nextDelayMillis())
        now = 649_999
        assertEquals(30_000L, policy.nextDelayMillis())
        now++
        assertEquals(120_000L, policy.nextDelayMillis())
        policy.succeeded()
        assertFalse(policy.isRecovering)
        assertEquals(120_000L, policy.nextDelayMillis())
        policy.failed()
        assertEquals(20_000L, policy.nextDelayMillis())
    }
}

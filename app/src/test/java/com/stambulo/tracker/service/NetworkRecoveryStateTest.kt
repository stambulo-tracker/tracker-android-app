package com.stambulo.tracker.service

import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkRecoveryStateTest {
    @Test
    fun `initial usable network and duplicate callbacks do not trigger extra heartbeat`() {
        var recoveries = 0
        val state = NetworkRecoveryState(1, true) { recoveries++ }
        state.available(1)
        repeat(10) {
            state.capabilitiesChanged(1, true)
            state.blockedChanged(1, false)
        }
        assertEquals(0, recoveries)
    }

    @Test
    fun `new network needs validated capabilities and unblocked access`() {
        var recoveries = 0
        val state = NetworkRecoveryState<Int>(null, false) { recoveries++ }
        state.available(1)
        state.capabilitiesChanged(1, false)
        state.blockedChanged(1, false)
        assertEquals(0, recoveries)
        state.capabilitiesChanged(1, true)
        assertEquals(1, recoveries)
        state.capabilitiesChanged(1, true)
        assertEquals(1, recoveries)
        state.blockedChanged(1, true)
        state.blockedChanged(1, false)
        assertEquals(2, recoveries)
    }

    @Test
    fun `validation before unblock waits and old network callbacks are ignored`() {
        var recoveries = 0
        val state = NetworkRecoveryState(1, true) { recoveries++ }
        state.available(2)
        state.capabilitiesChanged(2, true)
        assertEquals(0, recoveries)
        state.lost(1)
        state.blockedChanged(1, false)
        state.capabilitiesChanged(1, true)
        assertEquals(0, recoveries)
        state.blockedChanged(2, false)
        assertEquals(1, recoveries)
        state.capabilitiesChanged(2, false)
        state.capabilitiesChanged(2, true)
        assertEquals(2, recoveries)
        state.lost(2)
        state.capabilitiesChanged(2, true)
        assertEquals(2, recoveries)
        state.available(3)
        state.blockedChanged(3, false)
        state.capabilitiesChanged(3, true)
        assertEquals(3, recoveries)
    }
}

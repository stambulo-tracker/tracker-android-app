package com.stambulo.tracker.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class AlarmPolicyTest {
    @Test fun `next deadline stays on grid and skips missed cycles`() {
        assertEquals(600L, nextScheduledTime(600, 400, 600))
        assertEquals(1200L, nextScheduledTime(600, 600, 600))
        assertEquals(2400L, nextScheduledTime(600, 2050, 600))
    }

    @Test fun `exact alarm needs preference and access`() {
        assertTrue(useExactAlarm(true, true))
        assertFalse(useExactAlarm(true, false))
        assertFalse(useExactAlarm(false, true))
    }

    @Test fun `early and duplicate signals produce at most one cycle per deadline`() {
        val early = decideAlarmSignal(plannedDue = 600, savedDue = 600, actualAlarmReceivedAt = 570, interval = 600)
        assertFalse(early.accepted)
        assertEquals("early", early.reason)
        assertEquals(600L, early.nextDue)

        val repeatedEarly = decideAlarmSignal(
            plannedDue = 600, savedDue = early.nextDue, actualAlarmReceivedAt = 590, interval = 600,
        )
        assertFalse(repeatedEarly.accepted)
        assertEquals(600L, repeatedEarly.nextDue)

        val accepted = decideAlarmSignal(
            plannedDue = 600, savedDue = repeatedEarly.nextDue, actualAlarmReceivedAt = 600, interval = 600,
        )
        assertTrue(accepted.accepted)
        assertEquals("accepted", accepted.reason)
        assertEquals(1200L, accepted.nextDue)

        val duplicate = decideAlarmSignal(
            plannedDue = 600, savedDue = accepted.nextDue, actualAlarmReceivedAt = 900, interval = 600,
        )
        assertFalse(duplicate.accepted)
        assertEquals("stale_or_duplicate", duplicate.reason)
        assertEquals(1200L, duplicate.nextDue)
    }

    @Test fun `overdue signal skips missed intervals without catch up cycles`() {
        val decision = decideAlarmSignal(
            plannedDue = 600, savedDue = 600, actualAlarmReceivedAt = 2_050, interval = 600,
        )
        assertTrue(decision.accepted)
        assertEquals(2_400L, decision.nextDue)
    }

    @Test fun `background startup exceptions are classified`() {
        assertNull(startServiceSafely {})
        assertEquals("security", startServiceSafely { throw SecurityException() })
        assertEquals("IllegalStateException", startServiceSafely { throw IllegalStateException() })
    }
}

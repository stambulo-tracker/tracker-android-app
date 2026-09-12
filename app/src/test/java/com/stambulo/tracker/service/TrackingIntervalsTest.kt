package com.stambulo.tracker.service

import com.stambulo.tracker.model.TrackingMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrackingIntervalsTest {
    @Test
    fun `coarse tracking interval is ten minutes`() {
        assertEquals(600_000L, trackingIntervalFor(TrackingMode.COARSE))
    }

    @Test
    fun `medium tracking interval is five minutes`() {
        assertEquals(300_000L, trackingIntervalFor(TrackingMode.MEDIUM))
    }

    @Test
    fun `precise tracking interval is one minute`() {
        assertEquals(60_000L, trackingIntervalFor(TrackingMode.PRECISE))
    }

    @Test
    fun `idle tracking has no location update interval`() {
        assertNull(trackingIntervalFor(TrackingMode.IDLE))
    }
}

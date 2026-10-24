package com.stambulo.tracker.service

import com.stambulo.tracker.model.TrackingMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrackingIntervalsTest {
    @Test
    fun `coarse tracking interval is thirty minutes`() {
        assertEquals(1_800_000L, trackingIntervalFor(TrackingMode.COARSE))
    }

    @Test
    fun `medium tracking interval is five minutes`() {
        assertEquals(300_000L, trackingIntervalFor(TrackingMode.MEDIUM))
    }

    @Test
    fun `precise tracking interval is thirty seconds`() {
        assertEquals(30_000L, trackingIntervalFor(TrackingMode.PRECISE))
    }

    @Test
    fun `idle tracking has no location update interval`() {
        assertNull(trackingIntervalFor(TrackingMode.IDLE))
    }
}

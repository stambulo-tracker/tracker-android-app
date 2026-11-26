package com.stambulo.tracker.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrackingStartupTest {
    @Test
    fun `background startup exceptions are classified`() {
        assertNull(startServiceSafely {})
        assertEquals("security", startServiceSafely { throw SecurityException() })
        assertEquals("IllegalStateException", startServiceSafely { throw IllegalStateException() })
    }
}

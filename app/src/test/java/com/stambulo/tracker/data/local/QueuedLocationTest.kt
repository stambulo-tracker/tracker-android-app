package com.stambulo.tracker.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.Instant

class QueuedLocationTest {
    @Test fun `independent fixes have stable distinct ids and exact microseconds`() {
        val time = Instant.parse("1969-12-31T23:59:59.123456Z")
        val first = QueuedLocation.create(47.0, 28.0, null, time)
        val second = QueuedLocation.create(47.0, 28.0, null, time)
        assertNotEquals(first.id, second.id)
        assertEquals(first.id, first.copy().id)
        assertEquals(time.toString(), first.measuredAt())
        assertEquals(-876544L, first.measuredAtMicros)
    }

    @Test fun `unsupported precision and invalid coordinates are rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            QueuedLocation.create(0.0, 0.0, null, Instant.parse("2026-01-01T00:00:00.123456789Z"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            QueuedLocation.create(Double.NaN, 0.0, null, Instant.EPOCH)
        }
    }
}

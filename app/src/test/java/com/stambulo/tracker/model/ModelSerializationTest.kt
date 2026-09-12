package com.stambulo.tracker.model

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class ModelSerializationTest {
    private val json = Json

    @Test
    fun `tracker command round trip preserves nullable delivery and execution timestamps`() {
        val command = TrackerCommand(
            id = 7,
            deviceId = "device",
            type = "COARSE",
            status = "PENDING",
            createdAt = 100,
            deliveredAt = null,
            executedAt = null
        )

        assertEquals(command, json.decodeFromString<TrackerCommand>(json.encodeToString(command)))
    }

    @Test
    fun `heartbeat round trip preserves nullable battery level`() {
        val heartbeat = TrackerHeartbeat(
            deviceId = "device",
            name = "Tracker phone",
            batteryLevel = null,
            appVersion = "1.0"
        )

        assertEquals(heartbeat, json.decodeFromString<TrackerHeartbeat>(json.encodeToString(heartbeat)))
    }

    @Test
    fun `location point round trip preserves nullable accuracy`() {
        val point = LocationPoint(
            deviceId = "device",
            latitude = 47.01,
            longitude = 28.86,
            accuracy = null,
            timestamp = 123
        )

        assertEquals(point, json.decodeFromString<LocationPoint>(json.encodeToString(point)))
    }
}

package com.stambulo.tracker.service

import com.stambulo.tracker.model.TrackerCommand
import com.stambulo.tracker.model.TrackingMode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerCommandProcessorTest {
    @Test
    fun `valid command applies mode before it is acknowledged`() = runTest {
        val events = mutableListOf<String>()
        val processor = processor(events)

        val processed = processor.process(command(type = "MEDIUM"))

        assertTrue(processed)
        assertEquals(listOf("mode:MEDIUM", "ack:7"), events)
    }

    @Test
    fun `unknown command is neither applied nor acknowledged`() = runTest {
        val events = mutableListOf<String>()
        val processor = processor(events)

        val processed = processor.process(command(type = "UNKNOWN"))

        assertFalse(processed)
        assertTrue(events.isEmpty())
    }

    @Test
    fun `acknowledgement failure does not undo applied mode`() = runTest {
        val appliedModes = mutableListOf<TrackingMode>()
        val processor = ServerCommandProcessor(
            commandHandler = CommandHandler(),
            applyTrackingMode = { _, mode -> appliedModes += mode },
            acknowledgeCommand = { error("ack failed") }
        )

        runCatching { processor.process(command(type = "PRECISE")) }

        assertEquals(listOf(TrackingMode.PRECISE), appliedModes)
    }

    @Test
    fun `repeated valid delivery remains safe`() = runTest {
        val events = mutableListOf<String>()
        val processor = processor(events)
        val command = command(type = "COARSE")

        processor.process(command)
        processor.process(command)

        assertEquals(listOf("mode:COARSE", "ack:7", "mode:COARSE", "ack:7"), events)
    }

    private fun processor(events: MutableList<String>) = ServerCommandProcessor(
        commandHandler = CommandHandler(),
        applyTrackingMode = { _, mode -> events += "mode:$mode" },
        acknowledgeCommand = { commandId -> events += "ack:$commandId" }
    )

    private fun command(type: String) = TrackerCommand(
        id = 7,
        deviceId = "device",
        type = type,
        status = "PENDING",
        createdAt = 100
    )
}

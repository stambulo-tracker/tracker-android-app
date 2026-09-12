package com.stambulo.tracker.service

import com.stambulo.tracker.model.TrackingMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CommandHandlerTest {
    private val commandHandler = CommandHandler()

    @Test
    fun `maps COARSE command to coarse tracking`() {
        assertEquals(TrackingMode.COARSE, commandHandler.mapTrackingMode("COARSE"))
    }

    @Test
    fun `maps MEDIUM command to medium tracking`() {
        assertEquals(TrackingMode.MEDIUM, commandHandler.mapTrackingMode("MEDIUM"))
    }

    @Test
    fun `maps PRECISE command to precise tracking`() {
        assertEquals(TrackingMode.PRECISE, commandHandler.mapTrackingMode("PRECISE"))
    }

    @Test
    fun `maps STOP command to idle tracking`() {
        assertEquals(TrackingMode.IDLE, commandHandler.mapTrackingMode("STOP"))
    }

    @Test
    fun `returns null for unknown command`() {
        assertNull(commandHandler.mapTrackingMode("UNKNOWN"))
    }

    @Test
    fun `returns null for empty command`() {
        assertNull(commandHandler.mapTrackingMode(""))
    }

    @Test
    fun `returns null for lowercase command`() {
        assertNull(commandHandler.mapTrackingMode("coarse"))
    }

    @Test
    fun `returns null for command with surrounding spaces`() {
        assertNull(commandHandler.mapTrackingMode(" COARSE "))
    }
}

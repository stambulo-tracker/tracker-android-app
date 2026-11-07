package com.stambulo.tracker.service

import com.stambulo.tracker.model.TrackerCommand
import com.stambulo.tracker.model.TrackingMode

internal class ServerCommandProcessor(
    private val commandHandler: CommandHandler,
    private val applyTrackingMode: suspend (TrackerCommand, TrackingMode) -> Unit,
    private val acknowledgeCommand: suspend (Long) -> Unit
) {
    suspend fun process(command: TrackerCommand): Boolean {
        val mode = commandHandler.mapTrackingMode(command.type) ?: return false

        applyTrackingMode(command, mode)
        acknowledgeCommand(command.id)
        return true
    }
}

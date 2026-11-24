package com.july.assistant

import android.content.Intent
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile: shows whether July is listening and toggles the service.
 * Starting from the tile counts as user interaction, so the microphone
 * foreground service is allowed to start.
 */
class JulyTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onClick() {
        super.onClick()
        if (AssistantState.serviceRunning.value) {
            stopService(Intent(this, AssistantService::class.java))
        } else {
            startForegroundService(Intent(this, AssistantService::class.java))
        }
        refresh()
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val running = AssistantState.serviceRunning.value
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (running) "July is listening" else "July is off"
        runCatching { tile.icon = Icon.createWithResource(this, R.drawable.ic_july_tile) }
        tile.updateTile()
    }
}

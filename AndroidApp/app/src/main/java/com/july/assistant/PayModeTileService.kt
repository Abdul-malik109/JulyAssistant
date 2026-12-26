package com.july.assistant

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.provider.Settings as AndroidSettings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile for one-tap Pay Mode.
 *
 * - When Accessibility is ON: calls `disableSelf()` inside
 *   [JulyAccessibilityService] for instant turn-off before opening UPI/banking apps.
 * - When Accessibility is OFF: opens `Settings.ACTION_ACCESSIBILITY_SETTINGS`
 *   directly so the user can re-enable quickly when finished.
 */
class PayModeTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onClick() {
        super.onClick()
        val a11yEnabled = JulyAccessibilityService.instance != null ||
            AssistantState.accessibilityConnected.value
        when (PayMode.tileAction(a11yEnabled)) {
            PayModeTileAction.DISABLE_SELF -> {
                PayMode.markEntered()
                JulyAccessibilityService.disableForPayMode()
            }
            PayModeTileAction.OPEN_ACCESSIBILITY_SETTINGS -> {
                openAccessibilitySettings()
            }
        }
        refresh()
    }

    private fun openAccessibilitySettings() {
        val intent = Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refresh() {
        val tile = qsTile ?: return
        val payModeOn = PayMode.active.value || JulyAccessibilityService.instance == null
        tile.state = if (payModeOn) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (payModeOn) "Pay Mode ON" else "Pay Mode"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (payModeOn) "Tap to re-enable" else "Disable Access"
        }
        runCatching { tile.icon = Icon.createWithResource(this, R.drawable.ic_july_tile) }
        tile.updateTile()
    }
}

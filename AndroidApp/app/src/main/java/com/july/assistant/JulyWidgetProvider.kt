package com.july.assistant

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.RemoteViews

/**
 * Small home-screen widget: shows whether July is listening and starts/stops
 * the service without opening the app. Android 14+ does not allow a microphone
 * foreground service to start by itself after boot, so a visible tap like this
 * is the supported launch path.
 */
class JulyWidgetProvider : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        // Exported only so the launcher can deliver widget updates. Ignore any
        // other action that another app might try to send.
        if (intent.action != AppWidgetManager.ACTION_APPWIDGET_UPDATE) return
        super.onReceive(context, intent)
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        appWidgetIds.forEach { id ->
            appWidgetManager.updateAppWidget(id, buildViews(context))
        }
    }

    companion object {
        private fun buildViews(context: Context): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_july)
            val running = AssistantState.serviceRunning.value
            views.setTextViewText(
                R.id.widget_status,
                context.getString(
                    if (running) R.string.widget_status_listening else R.string.widget_status_off
                )
            )
            views.setTextViewText(R.id.widget_start, context.getString(R.string.widget_start))
            views.setTextViewText(R.id.widget_stop, context.getString(R.string.widget_stop))
            views.setOnClickPendingIntent(R.id.widget_start, startIntent(context))
            views.setOnClickPendingIntent(R.id.widget_stop, stopIntent(context))
            return views
        }

        private fun startIntent(context: Context): PendingIntent {
            val intent = Intent(context, AssistantService::class.java)
            return if (Build.VERSION.SDK_INT >= 26) {
                PendingIntent.getForegroundService(
                    context, 10, intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            } else {
                PendingIntent.getService(
                    context, 10, intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            }
        }

        private fun stopIntent(context: Context): PendingIntent = PendingIntent.getService(
            context, 11,
            Intent(context, AssistantService::class.java).setAction(AssistantService.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        /** Redraws every placed widget (called when the service starts/stops). */
        fun refresh(context: Context) {
            runCatching {
                val mgr = AppWidgetManager.getInstance(context)
                val ids = mgr.getAppWidgetIds(
                    ComponentName(context, JulyWidgetProvider::class.java)
                )
                ids.forEach { id -> mgr.updateAppWidget(id, buildViews(context)) }
            }
        }
    }
}

package com.july.assistant

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.BatteryManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A tiny snapshot of harmless, local device state added to the system prompt so
 * July can answer "is my phone charging?" or pick a quieter tone at night.
 *
 * Only the values below are ever sent with the command text. There are no
 * contact names, profile values, locations or screen contents here.
 */
object DeviceContext {

    @Volatile private var time: String = ""
    @Volatile private var batteryPercent: Int = -1
    @Volatile private var charging: Boolean = false
    @Volatile private var headphones: Boolean = false

    fun refresh(context: Context, now: Long = System.currentTimeMillis()) {
        time = runCatching {
            SimpleDateFormat("EEEE d MMMM yyyy, HH:mm", Locale.US).format(Date(now))
        }.getOrDefault("")
        batteryPercent = runCatching {
            val bm = context.getSystemService(BatteryManager::class.java)
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        }.getOrDefault(-1)
        charging = runCatching {
            val status = context.registerReceiver(
                null,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            )?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
        }.getOrDefault(false)
        headphones = runCatching {
            val am = context.getSystemService(AudioManager::class.java) ?: return@runCatching false
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { device ->
                when (device.type) {
                    AudioDeviceInfo.TYPE_WIRED_HEADSET,
                    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                    AudioDeviceInfo.TYPE_USB_HEADSET -> true
                    else -> false
                }
            }
        }.getOrDefault(false)
    }

    /** One line for the prompt; empty fields are simply omitted. */
    fun promptLine(): String {
        val parts = mutableListOf<String>()
        if (time.isNotBlank()) parts += time
        if (batteryPercent in 0..100) {
            parts += if (charging) "battery $batteryPercent% and charging"
            else "battery $batteryPercent%"
        }
        if (headphones) parts += "headphones connected"
        return if (parts.isEmpty()) "" else "Phone now: " + parts.joinToString("; ") + "."
    }
}

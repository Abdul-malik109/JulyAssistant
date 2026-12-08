package com.july.assistant

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.StatFs
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * A tiny snapshot of harmless, local device state added to the system prompt so
 * July can answer "is my phone charging?" or "how much battery is left?".
 *
 * Only the values below are ever sent with the command text. There are no
 * contact names, profile values, locations or screen contents here.
 */
object DeviceContext {

    @Volatile private var time: String = ""
    @Volatile private var batteryPercent: Int = -1
    @Volatile private var charging: Boolean = false
    @Volatile private var headphones: Boolean = false
    @Volatile private var freeRamBytes: Long = -1
    @Volatile private var freeStorageBytes: Long = -1
    @Volatile private var model: String = ""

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
        freeRamBytes = runCatching {
            val am = context.getSystemService(ActivityManager::class.java) ?: return@runCatching -1L
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            info.availMem
        }.getOrDefault(-1)
        freeStorageBytes = runCatching {
            val stat = StatFs(context.filesDir.absolutePath)
            stat.availableBytes
        }.getOrDefault(-1)
        model = runCatching {
            listOf(Build.MANUFACTURER, Build.MODEL)
                .filter { it.isNotBlank() }
                .joinToString(" ") { it.trim() }
                .replaceFirstChar { it.uppercase() }
        }.getOrDefault("")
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

    /**
     * A direct spoken answer for get_device_status. [field] may be "battery",
     * "storage", "ram", "time", "model" or blank for a short summary.
     */
    fun spoken(field: String = ""): String {
        val f = field.lowercase(Locale.US)
        val battery = if (batteryPercent in 0..100) {
            if (charging) "Battery is $batteryPercent percent and charging, sir."
            else "Battery is $batteryPercent percent, sir."
        } else {
            "I couldn't read the battery level, sir."
        }
        val storage = if (freeStorageBytes >= 0) {
            "There is ${gigabytes(freeStorageBytes)} of free storage, sir."
        } else {
            "I couldn't read the storage, sir."
        }
        val ram = if (freeRamBytes >= 0) {
            "There is ${gigabytes(freeRamBytes)} of free RAM, sir."
        } else {
            "I couldn't read the memory, sir."
        }
        return when {
            f.contains("battery") || f.contains("charge") -> battery
            f.contains("storage") || f.contains("space") -> storage
            f.contains("ram") || f.contains("memory") -> ram
            f.contains("time") || f.contains("date") -> "It is $time, sir."
            f.contains("model") || f.contains("phone") ->
                if (model.isBlank()) "I couldn't read the phone model, sir."
                else "This is a $model, sir."
            else -> listOf(battery, ram, storage).joinToString(" ")
        }
    }

    private fun gigabytes(bytes: Long): String {
        if (bytes <= 0) return "0 gigabytes"
        val gb = bytes / 1_073_741_824.0
        return if (gb >= 10) "${gb.roundToInt()} gigabytes"
        else String.format(Locale.US, "%.1f gigabytes", gb)
    }
}

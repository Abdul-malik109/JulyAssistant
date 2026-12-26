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
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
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
    @Volatile private var spokenClock: String = ""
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
        spokenClock = runCatching { formatSpokenTime(now) }.getOrDefault("")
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
            val percent = numberToWords(batteryPercent)
            if (charging) "Battery is $percent percent and charging, sir."
            else "Battery is $percent percent, sir."
        } else {
            "I couldn't read the battery level, sir."
        }
        val storage = if (freeStorageBytes >= 0) {
            "There is ${gigabytesWords(freeStorageBytes)} of free storage, sir."
        } else {
            "I couldn't read the storage, sir."
        }
        val ram = if (freeRamBytes >= 0) {
            "There is ${gigabytesWords(freeRamBytes)} of free RAM, sir."
        } else {
            "I couldn't read the memory, sir."
        }
        return when {
            f.contains("battery") || f.contains("charge") -> battery
            f.contains("storage") || f.contains("space") -> storage
            f.contains("ram") || f.contains("memory") -> ram
            f.contains("time") || f.contains("date") ->
                spokenClock.ifBlank { "It is $time, sir." }
            f.contains("model") || f.contains("phone") ->
                if (model.isBlank()) "I couldn't read the phone model, sir."
                else "This is a $model, sir."
            else -> listOf(battery, ram, storage).joinToString(" ")
        }
    }

    private fun gigabytesWords(bytes: Long): String {
        if (bytes <= 0) return "zero gigabytes"
        val gb = bytes / 1_073_741_824.0
        return if (gb >= 10) {
            "${numberToWords(gb.roundToInt())} gigabytes"
        } else {
            val tenths = (gb * 10).roundToInt()
            val whole = tenths / 10
            val frac = tenths % 10
            if (frac == 0) "${numberToWords(whole)} gigabytes"
            else "${numberToWords(whole)} point ${numberToWords(frac)} gigabytes"
        }
    }

    private val ONES = arrayOf(
        "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
        "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen",
        "seventeen", "eighteen", "nineteen"
    )
    private val TENS = arrayOf(
        "", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety"
    )

    /** Spoken-form cardinal number for TTS (digits are normalized before Pocket TTS). */
    fun numberToWords(value: Int): String {
        val n = value.coerceAtLeast(0)
        if (n < 20) return ONES[n]
        if (n < 100) {
            val t = n / 10
            val r = n % 10
            return TENS[t] + if (r > 0) "-" + ONES[r] else ""
        }
        if (n < 1000) {
            val h = n / 100
            val r = n % 100
            return ONES[h] + " hundred" + if (r > 0) " " + numberToWords(r) else ""
        }
        val th = n / 1000
        val r = n % 1000
        return numberToWords(th) + " thousand" + if (r > 0) " " + numberToWords(r) else ""
    }

    private fun ordinalWords(n: Int): String {
        val words = numberToWords(n)
        val cut = words.lastIndexOf(' ')
        val prefix = if (cut >= 0) words.substring(0, cut + 1) else ""
        val last = if (cut >= 0) words.substring(cut + 1) else words
        val irregular = mapOf(
            "one" to "first", "two" to "second", "three" to "third",
            "five" to "fifth", "eight" to "eighth", "nine" to "ninth",
            "twelve" to "twelfth"
        )
        val ord = irregular[last] ?: when {
            last.endsWith("y") -> last.dropLast(1) + "ieth"
            last.endsWith("e") -> last.dropLast(1) + "th"
            else -> last + "th"
        }
        return prefix + ord
    }

    private fun yearWords(year: Int): String {
        if (year <= 0) return numberToWords(year)
        if (year in 2000..2099) {
            val rest = year % 100
            return when {
                rest == 0 -> "two thousand"
                rest < 10 -> "two thousand ${numberToWords(rest)}"
                else -> "twenty ${numberToWords(rest)}"
            }
        }
        if (year < 1000) return numberToWords(year)
        val century = year / 100
        val rest = year % 100
        return when {
            rest == 0 -> "${numberToWords(century)} hundred"
            rest < 10 -> "${numberToWords(century)} oh ${numberToWords(rest)}"
            else -> "${numberToWords(century)} ${numberToWords(rest)}"
        }
    }

    /** Formats the clock reply in words so offline TTS never has to vocalize digits. */
    fun formatSpokenTime(now: Long = System.currentTimeMillis()): String {
        val cal = Calendar.getInstance(TimeZone.getDefault(), Locale.US).apply { timeInMillis = now }
        val weekday = SimpleDateFormat("EEEE", Locale.US).format(Date(now))
        val month = SimpleDateFormat("MMMM", Locale.US).format(Date(now))
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val year = cal.get(Calendar.YEAR)
        val hour24 = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val hour12 = if (hour24 % 12 == 0) 12 else hour24 % 12
        val minuteWords = when {
            minute == 0 -> "o'clock"
            minute < 10 -> "oh ${numberToWords(minute)}"
            else -> numberToWords(minute)
        }
        val period = when (hour24) {
            in 0..4 -> "at night"
            in 5..11 -> "in the morning"
            12 -> "in the afternoon"
            in 13..16 -> "in the afternoon"
            in 17..20 -> "in the evening"
            else -> "at night"
        }
        // Keep the month next to the day (not "the Xth of Month, ... Month-ish year")
        // so TTS never produces a repeated-sounding date phrase.
        return "It is $weekday, $month the ${ordinalWords(day)}, in the year ${yearWords(year)}, " +
            "at ${numberToWords(hour12)} $minuteWords $period, sir."
    }
}

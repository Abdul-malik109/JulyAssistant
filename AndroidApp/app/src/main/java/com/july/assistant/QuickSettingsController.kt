package com.july.assistant

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.LocationManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import java.util.Locale

/**
 * Two-tier control for every Android Quick Settings tile and hardware parameter.
 *
 * **Tier A** writes through a direct system API / Settings write in a few
 * milliseconds when the platform allows it. **Tier B** opens the exact Android
 * Settings screen or the Quick Settings panel and taps the matching tile or
 * switch through [JulyAccessibilityService] when the platform restricts
 * background writes (Wi-Fi, hotspot, mobile data, NFC and friends on modern
 * Android).
 *
 * Every method blocks, so callers run them on `Dispatchers.IO`. Nothing here
 * bypasses [ActionPolicy]; typing a Wi-Fi password is always left to the user.
 */
class QuickSettingsController(private val context: Context) {

    data class Outcome(val ok: Boolean, val message: String)

    private val svc: JulyAccessibilityService? get() = JulyAccessibilityService.instance
    private val audio: AudioManager?
        get() = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val notifications: NotificationManager?
        get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
    private val wifi: WifiManager?
        get() = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    // ------------------------------------------------------------------ Wi-Fi

    fun wifi(action: String, networkName: String? = null): Outcome {
        val out = when (action.lowercase(Locale.US)) {
            "status" -> wifiStatus()
            "on", "enable" -> setWifi(true)
            "off", "disable" -> setWifi(false)
            "connect" -> connectWifi(networkName.orEmpty())
            "disconnect" -> disconnectWifi()
            else -> Outcome(false, "I can turn Wi-Fi on or off, check it, connect or disconnect, sir.")
        }
        DiagnosticLogger.action(
            DiagnosticLogger.current, "wifi_control",
            target = "wifi $action", matched = out.ok, reason = out.message
        )
        return out
    }

    private fun wifiStatus(): Outcome {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val on = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true ||
            wifi?.isWifiEnabled == true
        if (!on) return Outcome(true, "Wi-Fi is off, sir.")
        val ssid = runCatching { wifi?.connectionInfo?.ssid }
            .getOrNull()
            ?.trim('"')
            ?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
        return if (ssid != null) Outcome(true, "You're connected to $ssid, sir.")
        else Outcome(true, "Wi-Fi is on, sir.")
    }

    private fun setWifi(on: Boolean): Outcome {
        // Tier A: direct toggle only works on older Android versions.
        val direct = runCatching { wifi?.isWifiEnabled = on }.isSuccess &&
            runCatching { wifi?.isWifiEnabled == on }.getOrDefault(false)
        if (direct) return Outcome(true, "Wi-Fi ${if (on) "on" else "off"}, sir.")

        // Tier B: open Settings and flip the master switch via accessibility.
        val service = svc ?: return Outcome(false, "Turn on the accessibility service so I can flip the Wi-Fi switch, sir.")
        if (!service.openSettings(AndroidSettings.ACTION_WIFI_SETTINGS)) {
            return Outcome(false, "I couldn't open Wi-Fi settings, sir.")
        }
        Thread.sleep(800)
        service.waitForScreenSettle(2_500)
        val flipped = service.toggleSettingsSwitch(listOf("Use Wi-Fi", "Wi-Fi", "Wi‑Fi"), on)
        Thread.sleep(800)
        // Only claim success when WifiManager agrees (or the switch is gone but
        // the switch itself verified the new state).
        val actual = wifi?.isWifiEnabled
        if (actual == on || (flipped && actual == null)) {
            return Outcome(true, "Wi-Fi ${if (on) "on" else "off"}, sir.")
        }
        return Outcome(false, "I couldn't change the Wi-Fi switch, sir.")
    }

    /** Connects, or when no network is named, disconnects the current network. */
    private fun disconnectWifi(): Outcome {
        val service = svc ?: return Outcome(false, "Turn on the accessibility service first, sir.")
        if (!service.openSettings(AndroidSettings.ACTION_WIFI_SETTINGS)) {
            return Outcome(false, "I couldn't open Wi-Fi settings, sir.")
        }
        Thread.sleep(900)
        service.waitForScreenSettle(2_500)
        val disconnected = service.clickOnTextBlocking("Disconnect", maxScrolls = 2, allowRisky = true) ||
            service.clickDescriptionBlocking("Disconnect", tries = 3)
        if (disconnected) {
            Thread.sleep(700)
            return Outcome(true, "Disconnected from Wi-Fi, sir.")
        }
        // No separate Disconnect button: turn Wi-Fi off instead.
        if (wifi?.isWifiEnabled == true) {
            val off = setWifi(false)
            return if (off.ok) Outcome(true, "Disconnected from Wi-Fi, sir.") else off
        }
        return Outcome(true, "Wi-Fi is already disconnected, sir.")
    }

    private fun connectWifi(name: String): Outcome {
        val wanted = name.trim()
        if (wanted.isEmpty()) return Outcome(false, "Which Wi-Fi network should I connect to, sir?")
        val service = svc ?: return Outcome(false, "Turn on the accessibility service first, sir.")
        if (!service.openSettings(AndroidSettings.ACTION_WIFI_SETTINGS)) {
            return Outcome(false, "I couldn't open Wi-Fi settings, sir.")
        }
        Thread.sleep(900)
        service.waitForScreenSettle(2_500)

        // Make sure Wi-Fi is on before scanning the list.
        if (wifi?.isWifiEnabled != true) {
            service.toggleSettingsSwitch(listOf("Use Wi-Fi", "Wi-Fi", "Wi‑Fi"), true)
            Thread.sleep(2_500)
        }

        // The nearby list often starts scrolled down; look up before searching.
        var tapped = false
        for (attempt in 0..4) {
            if (service.clickOnTextBlocking(wanted, maxScrolls = 0, allowRisky = true)) {
                tapped = true
                break
            }
            if (attempt < 4) service.scrollUp()
            Thread.sleep(400)
        }
        if (!tapped) {
            tapped = service.clickOnTextBlocking(wanted, maxScrolls = 4, allowRisky = true)
        }
        if (!tapped) return Outcome(false, "I couldn't find $wanted in the Wi-Fi list, sir.")
        Thread.sleep(1_000)

        val facts = service.facts()
        val hay = facts.texts.joinToString(" ").lowercase(Locale.US)
        val passwordPrompt = facts.hasPasswordField ||
            hay.contains("password") || hay.contains("passphrase") || hay.contains("wpa")
        if (passwordPrompt) {
            return Outcome(
                false,
                "Please enter the Wi-Fi password for $wanted on screen, sir. I won't type it."
            )
        }
        // Saved network: a Connect button may appear.
        for (label in listOf("Connect", "CONNECT")) {
            if (service.clickOnTextBlocking(label, maxScrolls = 0, allowRisky = true)) break
        }
        return Outcome(true, "Connecting to $wanted, sir.")
    }

    // ------------------------------------------------------------------ hotspot

    fun hotspot(
        action: String,
        password: String? = null,
        maxConnections: Int? = null
    ): Outcome {
        val out = when (action.lowercase(Locale.US)) {
            "on", "enable" -> setHotspot(true)
            "off", "disable" -> setHotspot(false)
            "set_password" -> setHotspotPassword(password.orEmpty())
            "set_limit", "set_max", "set_connections" -> setHotspotLimit(maxConnections ?: 0)
            "configure", "open", "status" -> openHotspotSettings()
            else -> Outcome(false, "I can turn the hotspot on or off, change its password or set a device limit, sir.")
        }
        DiagnosticLogger.action(
            DiagnosticLogger.current, "hotspot_control",
            target = "hotspot $action", matched = out.ok, reason = out.message
        )
        return out
    }

    private fun openHotspotSettings(): Outcome {
        val service = svc ?: return Outcome(false, "Turn on the accessibility service first, sir.")
        val opened = service.openSettings("android.settings.TETHER_SETTINGS") ||
            service.openSettings("com.android.settings.TetherSettings") ||
            service.openSettings(AndroidSettings.ACTION_WIRELESS_SETTINGS)
        if (!opened) return Outcome(false, "I couldn't open hotspot settings, sir.")
        Thread.sleep(900)
        service.waitForScreenSettle(2_500)
        // Some OEMs land on Wireless settings; drill into tethering.
        if (!service.screenTexts().joinToString(" ").contains("hotspot", ignoreCase = true)) {
            for (label in listOf("Hotspot & tethering", "Personal hotspot", "Hotspot and tethering")) {
                if (service.clickOnTextBlocking(label, maxScrolls = 2, allowRisky = true)) {
                    Thread.sleep(800)
                    break
                }
            }
        }
        return Outcome(true, "")
    }

    private fun setHotspot(on: Boolean): Outcome {
        val service = svc ?: return Outcome(false, "Turn on the accessibility service first, sir.")
        val open = openHotspotSettings()
        if (!open.ok) return open
        val tweaked = service.toggleSettingsSwitch(HOTSPOT_LABELS, on)
        return if (tweaked) Outcome(true, "Hotspot ${if (on) "on" else "off"}, sir.")
        else Outcome(false, "I couldn't reach the hotspot switch, sir.")
    }

    private fun setHotspotPassword(password: String): Outcome {
        val pwd = password.trim()
        if (pwd.length < 8) {
            return Outcome(false, "A hotspot password needs at least eight characters, sir.")
        }
        val service = svc ?: return Outcome(false, "Turn on the accessibility service first, sir.")
        val open = openHotspotSettings()
        if (!open.ok) return open

        val openedEditor = listOf(
            "Hotspot password", "Set up portable hotspot", "Configure hotspot",
            "Hotspot configuration", "Password", "Configure"
        ).any { service.clickOnTextBlocking(it, maxScrolls = 2, allowRisky = true) }
        if (!openedEditor) return Outcome(false, "I couldn't open the hotspot configuration, sir.")
        Thread.sleep(900)

        val decision = ActionPolicy.classifySettingsCredentialTyping(
            service.currentPackage(),
            service.screenTexts(),
            isHotspot = ActionPolicy.isHotspotSettingsScreen(
                service.currentPackage(), service.screenTexts()
            )
        )
        if (decision.risk != Risk.AUTO) {
            return Outcome(false, decision.reason.ifBlank { "Please set the hotspot password on screen, sir." })
        }
        if (!service.setHotspotPasswordBlocking(pwd)) {
            return Outcome(false, "I couldn't save the new hotspot password, sir.")
        }
        return Outcome(true, "Hotspot password changed, sir.")
    }

    private fun setHotspotLimit(max: Int): Outcome {
        if (max <= 0) return Outcome(false, "How many devices should be allowed on the hotspot, sir?")
        val service = svc ?: return Outcome(false, "Turn on the accessibility service first, sir.")
        val open = openHotspotSettings()
        if (!open.ok) return open

        val opened = listOf(
            "Manage devices", "Maximum connections", "Device limit", "Connected devices", "Advanced"
        ).any { service.clickOnTextBlocking(it, maxScrolls = 3, allowRisky = true) }
        if (!opened) return Outcome(false, "I couldn't find the device limit setting, sir.")
        Thread.sleep(800)

        val candidates = listOf(
            max.toString(), "$max devices", "$max device", "Maximum $max"
        )
        val picked = candidates.any {
            service.clickOnTextBlocking(it, maxScrolls = 1, allowRisky = true)
        }
        if (!picked) return Outcome(false, "I couldn't select $max devices, sir.")
        for (label in listOf("Save", "OK", "Done")) {
            service.clickOnTextBlocking(label, maxScrolls = 0, allowRisky = true)
        }
        return Outcome(true, "Hotspot device limit set to $max, sir.")
    }

    // ------------------------------------------------------------------ audio

    fun audio(
        mode: String? = null,
        stream: String? = null,
        levelPercent: Int? = null,
        delta: String? = null
    ): Outcome {
        val am = audio ?: return Outcome(false, "Audio is unavailable right now, sir.")
        val desiredMode = mode?.lowercase(Locale.US)
        if (!desiredMode.isNullOrBlank() && desiredMode != "status") {
            return setRingerMode(am, desiredMode)
        }
        if (desiredMode == "status") return describeRinger(am)

        val target = if (levelPercent != null || delta != null) {
            setStream(am, stream, levelPercent, delta)
        } else {
            describeVolume(am, stream)
        }
        return target
    }

    private fun setRingerMode(am: AudioManager, mode: String): Outcome {
        val ringer = when (mode) {
            "ring", "normal", "loud" -> AudioManager.RINGER_MODE_NORMAL
            "vibrate", "vibration" -> AudioManager.RINGER_MODE_VIBRATE
            "silent", "mute", "muted" -> AudioManager.RINGER_MODE_SILENT
            else -> return Outcome(false, "I can switch between ring, vibrate and silent, sir.")
        }
        if (ringer == AudioManager.RINGER_MODE_SILENT) {
            val nm = notifications
            val granted = if (Build.VERSION.SDK_INT >= 23) {
                nm?.isNotificationPolicyAccessGranted == true
            } else true
            if (!granted) {
                openSettings(AndroidSettings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                return Outcome(
                    false,
                    "Please enable Do Not Disturb access for July once so I can mute your phone, sir."
                )
            }
        }
        val ok = runCatching { am.ringerMode = ringer; true }.getOrDefault(false)
        if (!ok) return Outcome(false, "I couldn't change the sound profile, sir.")
        val label = when (ringer) {
            AudioManager.RINGER_MODE_NORMAL -> "Ring mode"
            AudioManager.RINGER_MODE_VIBRATE -> "Vibrate mode"
            else -> "Silent mode"
        }
        return Outcome(true, "$label on, sir.")
    }

    private fun describeRinger(am: AudioManager): Outcome {
        val label = when (am.ringerMode) {
            AudioManager.RINGER_MODE_NORMAL -> "ring"
            AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
            else -> "silent"
        }
        return Outcome(true, "The phone is on $label, sir.")
    }

    private fun streamType(name: String?): Int {
        return when (name?.lowercase(Locale.US)) {
            "ring", "ringer", "ringtone" -> AudioManager.STREAM_RING
            "alarm" -> AudioManager.STREAM_ALARM
            "notification", "notifications" -> AudioManager.STREAM_NOTIFICATION
            "call", "voice", "in_call", "in-call" -> AudioManager.STREAM_VOICE_CALL
            else -> AudioManager.STREAM_MUSIC
        }
    }

    private fun streamLabel(name: String?): String = when (name?.lowercase(Locale.US)) {
        "ring", "ringer", "ringtone" -> "ringtone"
        "alarm" -> "alarm"
        "notification", "notifications" -> "notification"
        "call", "voice", "in_call", "in-call" -> "call"
        else -> "media"
    }

    private fun describeVolume(am: AudioManager, stream: String?): Outcome {
        val type = streamType(stream)
        val level = (am.getStreamVolume(type) * 100f / am.getStreamMaxVolume(type)).toInt()
        return Outcome(true, "${streamLabel(stream)} volume is $level percent, sir.")
    }

    private fun setStream(
        am: AudioManager,
        stream: String?,
        levelPercent: Int?,
        delta: String?
    ): Outcome {
        val type = streamType(stream)
        val max = am.getStreamMaxVolume(type)
        val current = am.getStreamVolume(type)
        val target = when {
            delta != null -> when (delta.lowercase(Locale.US)) {
                "up", "increase" -> current + (max / 6).coerceAtLeast(1)
                "down", "decrease" -> current - (max / 6).coerceAtLeast(1)
                "mute", "zero" -> 0
                "max", "full" -> max
                else -> return Outcome(false, "Say up, down, mute or max, sir.")
            }
            levelPercent != null -> (max * levelPercent / 100f).toInt()
            else -> current
        }.coerceIn(0, max)
        val ok = runCatching {
            am.setStreamVolume(type, target, AudioManager.FLAG_SHOW_UI)
            true
        }.getOrDefault(false)
        if (!ok) return Outcome(false, "I couldn't change the ${streamLabel(stream)} volume, sir.")
        val shown = (target * 100f / max).toInt()
        return Outcome(
            true,
            "${streamLabel(stream).replaceFirstChar { it.uppercase() }} volume set to $shown percent, sir."
        )
    }

    // ------------------------------------------------------------------ brightness

    fun brightness(levelPercent: Int? = null, delta: String? = null, auto: Boolean? = null): Outcome {
        val out = brightnessInternal(levelPercent, delta, auto)
        DiagnosticLogger.action(
            DiagnosticLogger.current, "brightness_control",
            target = "brightness", matched = out.ok, reason = out.message
        )
        return out
    }

    private fun brightnessInternal(
        levelPercent: Int? = null,
        delta: String? = null,
        auto: Boolean? = null
    ): Outcome {
        val canWrite = AndroidSettings.System.canWrite(context)
        if (auto != null) {
            if (!canWrite) return brightnessTierB(null, null, auto)
            val mode = if (auto) {
                AndroidSettings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
            } else {
                AndroidSettings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            }
            val ok = runCatching {
                AndroidSettings.System.putInt(
                    context.contentResolver,
                    AndroidSettings.System.SCREEN_BRIGHTNESS_MODE,
                    mode
                )
                true
            }.getOrDefault(false)
            val applied = runCatching {
                AndroidSettings.System.getInt(
                    context.contentResolver,
                    AndroidSettings.System.SCREEN_BRIGHTNESS_MODE
                ) == mode
            }.getOrDefault(false)
            return if (ok && applied) {
                Outcome(true, "Adaptive brightness ${if (auto) "on" else "off"}, sir.")
            } else {
                brightnessTierB(null, null, auto)
            }
        }

        val current = AndroidSettings.System.getInt(
            context.contentResolver,
            AndroidSettings.System.SCREEN_BRIGHTNESS,
            128
        )
        val target = when {
            delta != null -> when (delta.lowercase(Locale.US)) {
                "up", "increase" -> current + 30
                "down", "decrease", "dim" -> current - 30
                "min", "minimum" -> 0
                "max", "full" -> 255
                else -> return Outcome(false, "Say up, down, min or max, sir.")
            }
            levelPercent != null -> BrightnessCurve.toSystem(levelPercent)
            else -> current
        }.coerceIn(0, 255)

        if (!canWrite) return brightnessTierB(target, levelPercent, null)
        val ok = runCatching {
            AndroidSettings.System.putInt(
                context.contentResolver,
                AndroidSettings.System.SCREEN_BRIGHTNESS_MODE,
                AndroidSettings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
            )
            AndroidSettings.System.putInt(
                context.contentResolver,
                AndroidSettings.System.SCREEN_BRIGHTNESS,
                target
            )
            true
        }.getOrDefault(false)
        val applied = runCatching {
            kotlin.math.abs(
                AndroidSettings.System.getInt(
                    context.contentResolver,
                    AndroidSettings.System.SCREEN_BRIGHTNESS,
                    target
                ) - target
            ) <= 5
        }.getOrDefault(false)
        return if (ok && applied) {
            val reported = levelPercent?.coerceIn(0, 100) ?: BrightnessCurve.toPercent(target)
            Outcome(true, "Brightness set to $reported percent, sir.")
        } else {
            brightnessTierB(target, levelPercent, null)
        }
    }

    private fun brightnessTierB(target: Int?, levelPercent: Int?, auto: Boolean?): Outcome {
        val service = svc ?: return Outcome(
            false,
            "Grant July write-settings access, or turn on accessibility, so I can adjust brightness."
        )
        service.openQuickSettingsPanel()
        Thread.sleep(900)
        if (auto != null) {
            val label = "Adaptive brightness"
            val ok = service.quickSettingsTileBlocking(listOf(label), auto)
            service.dismissNotificationShadeAfter(400)
            return if (ok) Outcome(true, "Adaptive brightness ${if (auto) "on" else "off"}, sir.")
            else Outcome(false, "I couldn't find the adaptive brightness tile, sir.")
        }
        val percent = levelPercent ?: ((target ?: 128) * 100 / 255)
        val ok = service.setSeekBarBlocking(percent, "Brightness")
            || service.setSeekBarBlocking(percent, "brightness")
            || service.setSeekBarBlocking(percent)
        // Close the Quick Settings panel completely once the slider has moved.
        service.dismissNotificationShadeAfter(400)
        return if (ok) Outcome(true, "Brightness set to $percent percent, sir.")
        else Outcome(false, "Grant write-settings access so I can set exact brightness, sir.")
    }

    // ------------------------------------------------------------------ QR scanner

    fun openQrScanner(): Outcome {
        val direct = listOf(
            Intent("com.google.android.gms.mlkit.docscan.ui.DocumentScanningActivity")
        )
        for (intent in direct) {
            if (launch(intent)) return Outcome(true, "Opening the QR scanner, sir.")
        }

        val scannerPackages = listOf(
            "com.miui.scanner", "com.xiaomi.scanner",
            "com.coloros.ocrscanner", "com.oppo.ocrscanner"
        )
        for (pkg in scannerPackages) {
            val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: continue
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (launch(intent)) return Outcome(true, "Opening the QR scanner, sir.")
        }

        val service = svc
        if (service != null && service.quickSettingsTileBlocking(
                listOf("Scan QR code", "QR code scanner", "Scan QR", "QR scanner", "QR code"),
                targetOn = null,
                pages = 3,
                dismissAfter = false
            )
        ) {
            return Outcome(true, "Opening the QR scanner, sir.")
        }

        val fallbackIntents = listOf(
            Intent(Intent.ACTION_VIEW, Uri.parse("googleapp://lens")),
            Intent(Intent.ACTION_VIEW, Uri.parse("google://lens"))
        )
        for (intent in fallbackIntents) {
            if (launch(intent)) return Outcome(true, "Opening the QR scanner, sir.")
        }
        val lens = context.packageManager.getLaunchIntentForPackage("com.google.android.apps.lens")
        if (lens != null && launch(lens)) {
            return Outcome(true, "Opening the QR scanner, sir.")
        }
        return Outcome(false, "I couldn't find a QR scanner on this phone, sir.")
    }

    // ------------------------------------------------------------------ tiles

    fun quickTile(tile: String, state: String, value: Int? = null): Outcome {
        val key = tile.lowercase(Locale.US).trim()
        val targetOn = when (state.lowercase(Locale.US)) {
            "on", "enable", "enabled" -> true
            "off", "disable", "disabled" -> false
            else -> null
        }
        return when (key) {
            "torch", "flashlight" -> torch(targetOn)
            "screenshot" -> screenshot()
            "dnd", "do_not_disturb", "do not disturb" -> doNotDisturb(targetOn)
            "auto_rotate", "rotation", "auto-rotate" -> autoRotate(targetOn)
            "screen_timeout", "timeout" -> screenTimeout(value)
            "location", "gps" -> settingsTile(
                AndroidSettings.ACTION_LOCATION_SOURCE_SETTINGS,
                listOf("Use location", "Location access", "Access my location", "Location"),
                listOf("Location", "GPS"),
                targetOn, state, key,
                readState = { isLocationEnabled() }
            )
            "bluetooth" -> settingsTile(
                AndroidSettings.ACTION_BLUETOOTH_SETTINGS,
                listOf("Bluetooth"),
                listOf("Bluetooth"),
                targetOn, state, key
            )
            "mobile_data", "data", "5g", "4g" -> settingsTile(
                AndroidSettings.ACTION_NETWORK_OPERATOR_SETTINGS,
                listOf("Mobile data", "Mobile Data", "Use mobile data"),
                listOf("Mobile data", "Data"),
                targetOn, state, key
            )
            "airplane_mode", "airplane", "flight_mode" -> settingsTile(
                AndroidSettings.ACTION_AIRPLANE_MODE_SETTINGS,
                listOf("Airplane mode", "Airplane Mode"),
                listOf("Airplane mode", "Airplane"),
                targetOn, state, key,
                readState = { isAirplaneModeEnabled() }
            )
            "battery_saver", "power_saving", "battery" -> settingsTile(
                AndroidSettings.ACTION_BATTERY_SAVER_SETTINGS,
                listOf("Use Battery Saver", "Battery Saver", "Battery saver", "Power saving", "Power saving mode"),
                listOf("Battery Saver", "Battery saver", "Power saving"),
                targetOn, state, key,
                readState = { isBatterySaverEnabled() }
            )
            "dark_mode", "dark_theme", "dark" -> toggleDarkMode(targetOn, state)
            "night_light", "eye_comfort", "blue_light" -> settingsTile(
                AndroidSettings.ACTION_NIGHT_DISPLAY_SETTINGS,
                listOf("Night Light", "Night light", "Eye comfort shield", "Eye comfort"),
                listOf("Night Light", "Night light", "Eye comfort"),
                targetOn, state, key
            )
            "nfc" -> settingsTile(
                AndroidSettings.ACTION_NFC_SETTINGS,
                listOf("NFC"),
                listOf("NFC"),
                targetOn, state, key
            )
            "wifi", "wi-fi" -> wifi(if (targetOn == false) "off" else "on")
            "hotspot", "tether" -> when {
                targetOn == true -> hotspot("on")
                targetOn == false -> hotspot("off")
                // "open hotspot", "show hotspot settings" and a bare toggle must
                // never flip the switch; navigate to the settings screen only.
                else -> hotspot("open")
            }
            else -> Outcome(false, "I don't know the ${SpokenLabels.tile(tile)} toggle yet, sir.")
        }
    }

    private fun isLocationEnabled(): Boolean? {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        return if (Build.VERSION.SDK_INT >= 28) {
            runCatching { lm.isLocationEnabled }.getOrNull()
        } else {
            runCatching {
                lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            }.getOrNull()
        }
    }

    private fun isBatterySaverEnabled(): Boolean? {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
        return runCatching { pm.isPowerSaveMode }.getOrNull()
    }

    private fun isDarkModeEnabled(): Boolean =
        (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun isAirplaneModeEnabled(): Boolean = runCatching {
        AndroidSettings.Global.getInt(
            context.contentResolver,
            AndroidSettings.Global.AIRPLANE_MODE_ON,
            0
        ) != 0
    }.getOrDefault(false)

    private fun toggleDarkMode(targetOn: Boolean?, rawState: String): Outcome {
        val readable = SpokenLabels.tile("dark_mode")
        val service = svc ?: return Outcome(false, "Turn on the accessibility service first, sir.")
        if (rawState.equals("open", true)) {
            return if (service.openSettings(AndroidSettings.ACTION_DISPLAY_SETTINGS)) {
                Outcome(true, "Opening $readable settings, sir.")
            } else {
                Outcome(false, "I couldn't open $readable settings, sir.")
            }
        }
        val desired = targetOn ?: !isDarkModeEnabled()
        if (targetOn != null && isDarkModeEnabled() == desired) {
            return Outcome(true, "$readable is already ${if (desired) "on" else "off"}, sir.")
        }
        if (service.openSettings(AndroidSettings.ACTION_DISPLAY_SETTINGS)) {
            Thread.sleep(800)
            service.waitForScreenSettle(2_500)
            var switched = service.toggleSettingsSwitch(
                listOf("Dark theme", "Dark mode", "Dark Theme", "Dark Mode"),
                desired
            )
            if (!switched) {
                // Many OEM Display Settings show side-by-side "Light mode" / "Dark mode" cards.
                val modeLabels = if (desired) {
                    listOf("Dark mode", "Dark theme", "Dark")
                } else {
                    listOf("Light mode", "Light theme", "Light")
                }
                switched = modeLabels.any {
                    service.clickOnTextBlocking(it, maxScrolls = 1, allowRisky = true)
                }
            }
            if (switched) {
                Thread.sleep(600)
                if (isDarkModeEnabled() == desired) {
                    service.pressBack()
                    return Outcome(true, "$readable ${if (desired) "on" else "off"}, sir.")
                }
            }
        }
        val qsOk = service.quickSettingsTileBlocking(
            listOf("Dark theme", "Dark mode", "Dark Theme"),
            targetOn = desired,
            pages = 3
        )
        Thread.sleep(500)
        if (isDarkModeEnabled() == desired) {
            return Outcome(true, "$readable ${if (desired) "on" else "off"}, sir.")
        }
        return if (qsOk && targetOn == null) {
            Outcome(true, "Toggled $readable, sir.")
        } else {
            Outcome(false, "I couldn't switch $readable ${if (desired) "on" else "off"}, sir.")
        }
    }

    private fun settingsTile(
        action: String,
        settingLabels: List<String>,
        qsLabels: List<String>,
        targetOn: Boolean?,
        rawState: String,
        tile: String,
        readState: (() -> Boolean?)? = null
    ): Outcome {
        val readable = SpokenLabels.tile(tile)
        val service = svc ?: return Outcome(false, "Turn on the accessibility service first, sir.")
        if (rawState.equals("open", true)) {
            return if (service.openSettings(action)) Outcome(true, "Opening $readable settings, sir.")
            else Outcome(false, "I couldn't open $readable settings, sir.")
        }
        if (targetOn != null && readState != null && readState() == targetOn) {
            return Outcome(true, "$readable is already ${if (targetOn) "on" else "off"}, sir.")
        }
        if (service.openSettings(action)) {
            Thread.sleep(800)
            service.waitForScreenSettle(2_500)
            if (targetOn == null) {
                // "toggle" has no known target: use the Quick Settings tile.
                return qsToggle(service, qsLabels, tile, null, readState)
            }
            val flipped = service.toggleSettingsSwitch(settingLabels, targetOn)
            Thread.sleep(500)
            val actual = readState?.invoke()
            if (actual == targetOn || (actual == null && flipped)) {
                return Outcome(true, "$readable ${if (targetOn) "on" else "off"}, sir.")
            }
        }
        return qsToggle(service, qsLabels, tile, targetOn, readState)
    }

    private fun qsToggle(
        service: JulyAccessibilityService,
        labels: List<String>,
        tile: String,
        targetOn: Boolean? = null,
        readState: (() -> Boolean?)? = null
    ): Outcome {
        val readable = SpokenLabels.tile(tile)
        val ok = service.quickSettingsTileBlocking(labels, targetOn = targetOn, pages = 3)
        Thread.sleep(450)
        val actual = readState?.invoke()
        if (targetOn != null) {
            if (actual == targetOn) {
                return Outcome(true, "$readable ${if (targetOn) "on" else "off"}, sir.")
            }
            if (actual == null && ok) {
                return Outcome(true, "$readable ${if (targetOn) "on" else "off"}, sir.")
            }
            return Outcome(false, "I couldn't turn $readable ${if (targetOn) "on" else "off"}, sir.")
        }
        return if (ok) Outcome(true, "Toggled $readable, sir.")
        else Outcome(false, "I couldn't find the $readable tile, sir.")
    }

    // ------------------------------------------------------------------ individual tiles

    private fun torch(targetOn: Boolean?): Outcome {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return Outcome(false, "The flashlight is unavailable, sir.")
        val id = runCatching {
            cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        }.getOrNull() ?: return Outcome(false, "This phone has no flashlight, sir.")
        val on = targetOn ?: true
        val ok = runCatching { cm.setTorchMode(id, on); true }.getOrDefault(false)
        return if (ok) Outcome(true, "Torch ${if (on) "on" else "off"}, sir.")
        else Outcome(false, "I couldn't switch the torch, sir.")
    }

    private fun screenshot(): Outcome {
        if (Build.VERSION.SDK_INT < 28) {
            return Outcome(false, "Screenshots need Android 9 or newer, sir.")
        }
        val service = svc ?: return Outcome(false, "Turn on the accessibility service first, sir.")
        val ok = service.takeScreenshotNow()
        return if (ok) Outcome(true, "Screenshot taken, sir.")
        else Outcome(false, "I couldn't take a screenshot, sir.")
    }

    private fun doNotDisturb(targetOn: Boolean?): Outcome {
        val nm = notifications ?: return Outcome(false, "Do Not Disturb is unavailable, sir.")
        val granted = if (Build.VERSION.SDK_INT >= 23) {
            nm.isNotificationPolicyAccessGranted
        } else true
        if (granted) {
            val current = nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_ALL
            val on = targetOn ?: !current
            val filter = if (on) {
                NotificationManager.INTERRUPTION_FILTER_PRIORITY
            } else {
                NotificationManager.INTERRUPTION_FILTER_ALL
            }
            val ok = runCatching { nm.setInterruptionFilter(filter); true }.getOrDefault(false)
            if (ok) return Outcome(true, "Do Not Disturb ${if (on) "on" else "off"}, sir.")
        } else {
            openSettings(AndroidSettings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            return Outcome(false, "Allow July notification access for Do Not Disturb, sir.")
        }
        return qsToggle(svc ?: return Outcome(false, "Turn on accessibility first, sir."),
            listOf("Do Not Disturb"), "Do Not Disturb")
    }

    private fun autoRotate(targetOn: Boolean?): Outcome {
        val canWrite = AndroidSettings.System.canWrite(context)
        if (targetOn != null && canWrite) {
            val ok = runCatching {
                AndroidSettings.System.putInt(
                    context.contentResolver,
                    AndroidSettings.System.ACCELEROMETER_ROTATION,
                    if (targetOn) 1 else 0
                )
                true
            }.getOrDefault(false)
            if (ok) {
                return Outcome(
                    true,
                    if (targetOn) "Auto-rotate on, sir." else "Portrait lock on, sir."
                )
            }
        }
        val service = svc ?: return Outcome(false, "Turn on the accessibility service first, sir.")
        val ok = service.quickSettingsTileBlocking(
            listOf("Auto-rotate", "Auto-rotate screen", "Rotation"),
            targetOn
        )
        return if (ok) Outcome(true, "Updated auto-rotate, sir.")
        else Outcome(false, "I couldn't change auto-rotate, sir.")
    }

    private fun screenTimeout(value: Int?): Outcome {
        if (value == null || value <= 0) {
            openSettings(AndroidSettings.ACTION_DISPLAY_SETTINGS)
            return Outcome(true, "Opening display settings for screen timeout, sir.")
        }
        if (!AndroidSettings.System.canWrite(context)) {
            openSettings(AndroidSettings.ACTION_DISPLAY_SETTINGS)
            return Outcome(false, "Grant write-settings access so I can set the screen timeout, sir.")
        }
        val ok = runCatching {
            AndroidSettings.System.putInt(
                context.contentResolver,
                AndroidSettings.System.SCREEN_OFF_TIMEOUT,
                value.coerceIn(15_000, 30 * 60_000)
            )
            true
        }.getOrDefault(false)
        return if (ok) Outcome(true, "Screen timeout set to ${value / 60_000} minutes, sir.")
        else Outcome(false, "I couldn't set the screen timeout, sir.")
    }

    // ------------------------------------------------------------------ helpers

    private fun openSettings(action: String): Boolean {
        val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    private fun launch(intent: Intent): Boolean {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val resolved = intent.resolveActivity(context.packageManager) != null
        if (!resolved) return false
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    private companion object {
        val HOTSPOT_LABELS = listOf(
            "Wi-Fi hotspot", "Wi‑Fi hotspot", "Portable hotspot", "Personal hotspot", "Hotspot"
        )
    }
}

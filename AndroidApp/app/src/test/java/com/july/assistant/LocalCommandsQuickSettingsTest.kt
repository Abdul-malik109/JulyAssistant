package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class LocalCommandsQuickSettingsTest {

    private fun call(text: String) =
        LocalCommands.parse(text)?.getJSONArray("function_calls")?.getJSONObject(0)

    private fun args(text: String) = call(text)?.getJSONObject("arguments")

    // ---------------------------------------------------------------- sound

    @Test
    fun routesSoundProfilesToAudioControl() {
        assertEquals("vibrate", args("put phone on vibrate")!!.getString("mode"))
        assertEquals("silent", args("silent mode")!!.getString("mode"))
        assertEquals("ring", args("switch to ring mode")!!.getString("mode"))
        for (phrase in listOf("put phone on vibrate", "silent mode", "switch to ring mode")) {
            assertEquals("audio_control", call(phrase)!!.getString("name"))
        }
    }

    @Test
    fun keepsRingtoneVolumeAsGranularVolume() {
        val a = args("set ringtone volume to 30")!!
        assertEquals("ring", a.getString("stream"))
        assertEquals(30, a.getInt("level"))
    }

    // ---------------------------------------------------------------- brightness

    @Test
    fun parsesBrightnessPercentAndDirection() {
        assertEquals(40, args("set brightness to 40%")!!.getInt("level_percent"))
        assertEquals("up", args("brightness up")!!.getString("delta"))
        assertEquals("down", args("dim the screen")!!.getString("delta"))
        assertEquals("max", args("full brightness")!!.getString("delta"))
        for (phrase in listOf("set brightness to 40%", "brightness up")) {
            assertEquals("brightness_control", call(phrase)!!.getString("name"))
        }
    }

    @Test
    fun parsesAdaptiveBrightness() {
        assertEquals(true, args("turn on auto brightness")!!.getBoolean("auto"))
        assertEquals(false, args("turn off adaptive brightness")!!.getBoolean("auto"))
    }

    // ---------------------------------------------------------------- QR

    @Test
    fun opensQrScannerDeterministically() {
        for (phrase in listOf("scan QR", "open QR scanner", "scan a qr code")) {
            val parsed = call(phrase)
            assertNotNull("$phrase should parse", parsed)
            assertEquals("open_qr_scanner", parsed!!.getString("name"))
        }
    }

    // ---------------------------------------------------------------- tiles

    @Test
    fun routesTilesToQuickTileControl() {
        val location = args("turn on location")!!
        assertEquals("location", location.getString("tile"))
        assertEquals("on", location.getString("state"))

        val dark = args("turn on dark mode")!!
        assertEquals("dark_mode", dark.getString("tile"))

        val saver = args("turn on battery saver")!!
        assertEquals("battery_saver", saver.getString("tile"))

        val airplane = args("turn on airplane mode")!!
        assertEquals("airplane_mode", airplane.getString("tile"))
        assertEquals("on", airplane.getString("state"))

        val rotate = args("turn off auto rotate")!!
        assertEquals("auto_rotate", rotate.getString("tile"))
        assertEquals("off", rotate.getString("state"))

        val nfc = args("turn on nfc")!!
        assertEquals("nfc", nfc.getString("tile"))
    }

    @Test
    fun extractsScreenTimeout() {
        val a = args("set screen timeout to 2 minutes")!!
        assertEquals("screen_timeout", a.getString("tile"))
        assertEquals(120_000, a.getInt("value"))
    }

    @Test
    fun takesScreenshotLocally() {
        assertEquals("quick_tile_control", call("take a screenshot")!!.getString("name"))
        assertEquals("screenshot", args("take a screenshot")!!.getString("tile"))
    }

    // ---------------------------------------------------------------- wifi

    @Test
    fun routesWifiOnOffAndConnect() {
        val off = args("turn off wifi")!!
        assertEquals("wifi_control", call("turn off wifi")!!.getString("name"))
        assertEquals("off", off.getString("action"))

        val connect = args("connect to Home_5G wifi")!!
        assertEquals("connect", connect.getString("action"))
        assertEquals("home_5g", connect.getString("network_name"))
    }

    // ---------------------------------------------------------------- hotspot

    @Test
    fun routesHotspotOnOffPasswordAndLimit() {
        assertEquals("hotspot_control", call("turn on hotspot")!!.getString("name"))
        assertEquals("on", args("turn on hotspot")!!.getString("action"))
        assertEquals("off", args("turn off hotspot")!!.getString("action"))

        val password = args("change my hotspot password to bluebird99")!!
        assertEquals("set_password", password.getString("action"))
        assertEquals("bluebird99", password.getString("password"))

        val limit = args("limit hotspot to 4 people")!!
        assertEquals("set_limit", limit.getString("action"))
        assertEquals(4, limit.getInt("max_connections"))
    }
}

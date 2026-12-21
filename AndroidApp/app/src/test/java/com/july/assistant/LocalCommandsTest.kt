package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalCommandsTest {

    private fun args(text: String) =
        LocalCommands.parse(text)?.getJSONArray("function_calls")?.getJSONObject(0)

    @Test
    fun parsesAlarmWithAmPmAndTomorrow() {
        val call = args("set an alarm for tomorrow 11.30 am")
        assertNotNull(call)
        assertEquals("set_alarm", call!!.getString("name"))
        val a = call.getJSONObject("arguments")
        assertEquals(11, a.getInt("hour"))
        assertEquals(30, a.getInt("minute"))
    }

    @Test
    fun parsesAlarmInTheEvening() {
        val a = args("set an alarm for 7.05 pm")!!.getJSONObject("arguments")
        assertEquals(19, a.getInt("hour"))
        assertEquals(5, a.getInt("minute"))
    }

    @Test
    fun parsesBareHourWithMorning() {
        val a = args("set an alarm at 6 in the morning")!!.getJSONObject("arguments")
        assertEquals(6, a.getInt("hour"))
        assertEquals(0, a.getInt("minute"))
    }

    @Test
    fun parsesMinutesTimer() {
        val a = args("set a timer for 10 minutes")!!.getJSONObject("arguments")
        assertEquals(600, a.getInt("seconds"))
    }

    @Test
    fun parsesHoursAndMinutesTimer() {
        val a = args("start a timer for 1 hour 30 minutes")!!.getJSONObject("arguments")
        assertEquals(5400, a.getInt("seconds"))
    }

    @Test
    fun ignoresComplexCommands() {
        assertNull(LocalCommands.parse("message Arun saying I will be late"))
        assertNull(LocalCommands.parse("open Instagram and search for wallpapers"))
        assertNull(LocalCommands.parse("navigate to the nearest petrol pump"))
        assertNull(LocalCommands.parse("send a message to Priya on WhatsApp"))
    }

    @Test
    fun turnsTorchOnAndOffLocally() {
        val on = args("turn on the torch")!!
        assertEquals("system_control", on.getString("name"))
        assertEquals("flashlight", on.getJSONObject("arguments").getString("target"))
        assertEquals("on", on.getJSONObject("arguments").getString("action"))

        val off = args("turn off the flashlight")!!.getJSONObject("arguments")
        assertEquals("flashlight", off.getString("target"))
        assertEquals("off", off.getString("action"))
    }

    @Test
    fun opensAppsLocally() {
        val call = args("open WhatsApp")!!
        assertEquals("open_app", call.getString("name"))
        assertEquals("whatsapp", call.getJSONObject("arguments").getString("app_name"))
    }

    @Test
    fun controlsQuickSettingsPanelsLocally() {
        val wifi = args("turn off wifi")!!
        assertEquals("wifi_control", wifi.getString("name"))
        assertEquals("off", wifi.getJSONObject("arguments").getString("action"))

        val panel = args("open wifi settings")!!.getJSONObject("arguments")
        assertEquals("wifi", panel.getString("target"))
        assertEquals("open", panel.getString("action"))

        val dnd = args("turn on do not disturb")!!.getJSONObject("arguments")
        assertEquals("dnd", dnd.getString("target"))
        assertEquals("on", dnd.getString("action"))
    }

    @Test
    fun controlsMediaAndVolumeLocally() {
        assertEquals(
            "next",
            args("next song")!!.getJSONObject("arguments").getString("action")
        )
        assertEquals(
            40,
            args("set volume to 40")!!.getJSONObject("arguments").getInt("level")
        )
        assertEquals(
            0,
            args("mute")!!.getJSONObject("arguments").getInt("level")
        )
    }

    @Test
    fun navigatesWithoutTheModel() {
        assertEquals("go_home", args("go home")!!.getString("name"))
        assertEquals("press_back", args("go back")!!.getString("name"))
        assertEquals("scroll_down", args("scroll down")!!.getString("name"))
        assertEquals("scroll_up", args("scroll up")!!.getString("name"))
        assertEquals("scroll_up", args("go up")!!.getString("name"))
    }

    @Test
    fun dismissesTimersLocally() {
        for (phrase in listOf(
            "dismiss timer", "cancel timer", "stop timer", "turn off timer"
        )) {
            val call = args(phrase)
            assertNotNull("$phrase should parse", call)
            assertEquals("dismiss_timer", call!!.getString("name"))
        }
        // A genuine timer request must still be a set_timer.
        assertEquals("set_timer", args("set a timer for 5 minutes")!!.getString("name"))
    }

    @Test
    fun routesRecordingPlaybackToTheRecorderNotMusic() {
        for (phrase in listOf(
            "play recent recording",
            "play my last recording",
            "play the latest voice note"
        )) {
            val call = args(phrase)
            assertNotNull("$phrase should parse", call)
            assertEquals("control_voice_recorder", call!!.getString("name"))
            assertEquals(
                "play_recent",
                call.getJSONObject("arguments").getString("action")
            )
        }
    }

    @Test
    fun controlsRecorderWithLocalIntents() {
        fun action(phrase: String): String? =
            args(phrase)?.takeIf { it.getString("name") == "control_voice_recorder" }
                ?.getJSONObject("arguments")?.getString("action")

        assertEquals("pause", action("pause recording"))
        assertEquals("resume", action("resume the recording"))
        assertEquals("save", action("save my recording"))
        assertEquals("list", action("show my recordings"))
        assertEquals("delete", action("delete the recording"))
        assertEquals("favorite", action("favorite recording"))
        assertEquals("stop", action("stop recording"))
    }

    @Test
    fun savesRecordingWithFileName() {
        val call = args("save recording as morning notes")!!
        assertEquals("control_voice_recorder", call.getString("name"))
        assertEquals("save", call.getJSONObject("arguments").getString("action"))
        assertEquals(
            "morning notes",
            call.getJSONObject("arguments").getString("file_name")
        )
    }

    @Test
    fun closesSingleAppFromRecents() {
        val call = args("close YouTube from recent apps")!!
        assertEquals("clear_recent_apps", call.getString("name"))
        assertEquals("youtube", call.getJSONObject("arguments").getString("app_name"))

        val all = args("clear all recent apps")!!
        assertEquals("clear_recent_apps", all.getString("name"))
        assertFalse(all.getJSONObject("arguments").has("app_name"))
    }

    @Test
    fun answersDeviceStatusLocally() {
        val battery = args("how much battery is left")!!.getJSONObject("arguments")
        assertEquals("get_device_status", args("how much battery is left")!!.getString("name"))
        assertEquals("battery", battery.getString("field"))
        assertEquals(
            "read_notifications",
            args("read my notifications")!!.getString("name")
        )
    }

    @Test
    fun callsContactsLocallyButKeepsConfirmation() {
        val call = args("call Priya")!!
        assertEquals("call_contact", call.getString("name"))
        assertEquals("priya", call.getJSONObject("arguments").getString("name_or_number"))
    }

    @Test
    fun shutdownPhrasesNameJulyOrMeanSleep() {
        assertTrue(LocalCommands.isShutdown("stop July"))
        assertTrue(LocalCommands.isShutdown("turn off July"))
        assertTrue(LocalCommands.isShutdown("shut down July"))
        assertTrue(LocalCommands.isShutdown("exit July"))
        assertTrue(LocalCommands.isShutdown("quit July"))
        assertTrue(LocalCommands.isShutdown("go to sleep"))
        assertFalse(LocalCommands.isShutdown("turn off the torch"))
        assertFalse(LocalCommands.isShutdown("stop"))
    }

    @Test
    fun interruptPhrasesKeepJulyRunning() {
        assertTrue(LocalCommands.isInterrupt("stop"))
        assertTrue(LocalCommands.isInterrupt("be quiet"))
        assertTrue(LocalCommands.isInterrupt("cancel"))
        assertFalse(LocalCommands.isInterrupt("stop July"))
        assertFalse(LocalCommands.isShutdown("be quiet"))
    }
}

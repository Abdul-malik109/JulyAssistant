package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression tests for the ten real-device fixes. */
class RealDeviceFixesTest {

    private fun call(text: String) =
        LocalCommands.parse(text)?.getJSONArray("function_calls")?.getJSONObject(0)

    @Test
    fun recentAppsParsesTwoNames() {
        assertEquals(
            listOf("Settings", "Drive"),
            RecentApps.parse("clear Settings and Drive from recent apps")
        )
    }

    @Test
    fun recentAppsParsesCommaListAndClearAll() {
        assertEquals(
            listOf("YouTube", "Chrome", "Maps"),
            RecentApps.parse("close YouTube, Chrome and Maps in recents")
        )
        assertTrue(RecentApps.parse("clear all recent apps")!!.isEmpty())
        assertEquals(null, RecentApps.parse("open Instagram"))
    }

    @Test
    fun routesMultipleRecentAppsWithAppNames() {
        val c = call("clear Settings and Drive from recent apps")!!
        assertEquals("clear_recent_apps", c.getString("name"))
        val names = c.getJSONObject("arguments").getJSONArray("app_names")
        assertEquals(2, names.length())
        assertEquals("settings", names.getString(0))
        assertEquals("drive", names.getString(1))
    }

    @Test
    fun routesDeleteAllAlarms() {
        val c = call("delete all alarms")!!
        assertEquals("delete_alarm", c.getString("name"))
        assertTrue(c.getJSONObject("arguments").getBoolean("delete_all"))
    }

    @Test
    fun routesNamedAlarmDeletion() {
        val a = call("delete the alarm named July alarm")!!.getJSONObject("arguments")
        assertEquals("july alarm", a.getString("label"))
        assertFalse(a.optBoolean("delete_all", false))
    }

    @Test
    fun routesTimerDismissal() {
        assertEquals("dismiss_timer", call("dismiss the timer")!!.getString("name"))
    }

    @Test
    fun spokenTileLabelsAreNaturalEnglish() {
        assertEquals("battery saver", SpokenLabels.tile("battery_saver"))
        assertEquals("dark mode", SpokenLabels.tile("dark_mode"))
        assertEquals("auto-rotate", SpokenLabels.tile("auto_rotate"))
        assertEquals("mobile data", SpokenLabels.tile("mobile_data"))
        assertEquals("airplane mode", SpokenLabels.tile("airplane_mode"))
        // Nothing should ever be spoken with an underscore.
        listOf(
            "battery_saver", "dark_mode", "auto_rotate", "mobile_data",
            "airplane_mode", "night_light", "screen_timeout"
        ).forEach { assertFalse(SpokenLabels.tile(it).contains('_')) }
    }

    @Test
    fun registryExposesNewArgumentsAndTool() {
        assertNotNull(ToolRegistry.get("delete_alarm"))
        val recents = ToolRegistry.get("clear_recent_apps")!!
        val props = recents.parameters.getJSONObject("properties")
        assertTrue(props.has("app_names"))
        assertTrue(props.has("app_name"))
    }
}

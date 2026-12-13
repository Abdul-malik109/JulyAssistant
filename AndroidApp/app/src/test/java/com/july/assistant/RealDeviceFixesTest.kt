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

    @Test
    fun driveAccountsNormalizesHyphensAndEmail() {
        assertTrue(
            DriveAccounts.matches("d-r-e-w-m-a-x-i-n-e-7-2", "drewmaxine72@gmail.com")
        )
        assertTrue(DriveAccounts.matches("drewmaxine72@gmail.com", "Maxine Drew"))
        assertTrue(DriveAccounts.matches("Maxine Drew", "drew.maxine72@gmail.com"))
        assertFalse(DriveAccounts.matches("drewmaxine72", "someoneelse@gmail.com"))
        assertEquals("drewmaxine72", DriveAccounts.normalize("d-r-e-w-m-a-x-i-n-e-7-2"))
        assertEquals("drewmaxine72", DriveAccounts.normalize("Drew Maxine72@gmail.com"))
    }

    @Test
    fun brightnessCurveIsMonotonicAndPerceptual() {
        assertEquals(BrightnessCurve.toSystem(1), BrightnessCurve.toSystem(0))
        assertEquals(255, BrightnessCurve.toSystem(100))
        // A 32 % request must not fall to 29 % of the 1..255 scale.
        val v32 = BrightnessCurve.toSystem(32)
        assertTrue(v32 in 90..105)
        assertTrue(BrightnessCurve.toSystem(50) > BrightnessCurve.toSystem(40))
        assertTrue(BrightnessCurve.toSystem(80) > BrightnessCurve.toSystem(70))
        for (p in 1..100) assertTrue(BrightnessCurve.toSystem(p) in 1..255)
    }

    @Test
    fun routesLocalFileShareToWhatsApp() {
        val c = call("share resume.pdf to Krishna on WhatsApp")!!
        assertEquals("share_local_file", c.getString("name"))
        val a = c.getJSONObject("arguments")
        assertEquals("resume.pdf", a.getString("file_name"))
        assertEquals("krishna", a.getString("whatsapp_contact"))
    }

    @Test
    fun registryExposesShareLocalFile() {
        assertNotNull(ToolRegistry.get("share_local_file"))
    }

    @Test
    fun brightnessPercentRoundTripsPerceptualCurve() {
        for (pct in listOf(10, 30, 32, 35, 50, 75, 100)) {
            val sys = BrightnessCurve.toSystem(pct)
            assertEquals(pct, BrightnessCurve.toPercent(sys))
        }
    }

    @Test
    fun recorderCategoryStripsAppSuffix() {
        val c = call("Create category Work in voice recorder")!!
        assertEquals("control_voice_recorder", c.getString("name"))
        val a = c.getJSONObject("arguments")
        assertEquals("create_category", a.getString("action"))
        assertEquals("work", a.getString("category_name"))
    }

    @Test
    fun recorderDeleteExtractsNamedRecording() {
        val c = call("delete meeting recording in voice recorder")!!
        assertEquals("control_voice_recorder", c.getString("name"))
        val a = c.getJSONObject("arguments")
        assertEquals("delete", a.getString("action"))
        assertEquals("meeting", a.getString("target_name"))
    }

    @Test
    fun filterTabSwitchRoutesToClickText() {
        val c = call("switch to images")!!
        assertEquals("click_text", c.getString("name"))
        assertEquals("Images", c.getJSONObject("arguments").getString("text"))
    }

    @Test
    fun driveAccountsFuzzyMatchesSpeechVariants() {
        assertTrue(DriveAccounts.matches("drew maxin 72", "drewmaxine72@gmail.com"))
        assertTrue(DriveAccounts.matches("true maxine 72", "drewmaxine72@gmail.com"))
        assertFalse(DriveAccounts.matches("drewmaxine99", "drewmaxine72@gmail.com"))
    }

    @Test
    fun emailSwitchSubsetIncludesAccountTool() {
        val names = ToolRegistry.subsetFor("switch to drewmaxine72@gmail.com").map { it.name }
        assertTrue("switch_google_account missing", "switch_google_account" in names)
    }
}

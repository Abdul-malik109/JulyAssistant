package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
    fun ignoresNonClockCommands() {
        assertNull(LocalCommands.parse("open WhatsApp"))
        assertNull(LocalCommands.parse("message Krishna saying I will be late"))
    }
}

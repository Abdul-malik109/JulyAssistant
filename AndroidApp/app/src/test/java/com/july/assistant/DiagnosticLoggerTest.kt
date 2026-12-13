package com.july.assistant

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Tests for the structured diagnostic flight recorder. */
class DiagnosticLoggerTest {

    private lateinit var dir: File

    @Before
    fun setUp() {
        dir = File(System.getProperty("java.io.tmpdir"), "july-diag-${System.nanoTime()}")
        dir.mkdirs()
        DiagnosticLogger.resetForTest()
        DiagnosticLogger.init(dir)
    }

    @After
    fun tearDown() {
        DiagnosticLogger.resetForTest()
        runCatching { dir.deleteRecursively() }
    }

    private fun readLines(): List<String> =
        DiagnosticLogger.logFileForTest()?.readLines().orEmpty().filter { it.isNotBlank() }

    @Test
    fun writesStructuredJsonlWithCommandAndCorrelationIds() {
        val ctx = DiagnosticLogger.beginCommand(
            commandText = "play god mode",
            sttEngine = "groq-whisper",
            foregroundPackage = "com.echo.music",
            audio = mapOf("isMusicActive" to false, "output" to "speaker")
        )
        DiagnosticLogger.routeLocal(ctx, "play_music", JSONObject().put("query", "god mode"))
        DiagnosticLogger.outcome(ctx, "SUCCESS", "Playing god mode, sir.")

        val lines = readLines()
        assertEquals(3, lines.size)
        val input = JSONObject(lines[0])
        val route = JSONObject(lines[1])
        val outcome = JSONObject(lines[2])
        assertEquals("INPUT", input.getString("type"))
        assertTrue(input.getString("ts").contains("T"))
        assertEquals(ctx.commandId, input.getString("commandId"))
        assertEquals(ctx.correlationId, input.getString("correlationId"))
        assertEquals("play god mode", input.getString("text"))
        assertEquals("groq-whisper", input.getString("sttEngine"))
        assertEquals("ROUTE", route.getString("type"))
        assertEquals("play_music", route.getString("tool"))
        assertTrue(route.getBoolean("zeroToken"))
        assertEquals("SUCCESS", outcome.getString("type").let { outcome.getString("result") })
    }

    @Test
    fun redactsApiKeysAndTokens() {
        val raw = "key gsk_abcdefghijklmnopqrstuvwxyz123456 and AIzaSyA1234567890abcdef " +
            "Authorization: Bearer abc.def.ghi token=super-secret password=hunter2"
        val safe = DiagnosticLogger.redact(raw)
        assertFalse(safe.contains("gsk_abcdefghijklmnopqrstuvwxyz123456"))
        assertFalse(safe.contains("AIzaSyA1234567890abcdef"))
        assertFalse(safe.contains("abc.def.ghi"))
        assertFalse(safe.contains("super-secret"))
        assertFalse(safe.contains("hunter2"))
        assertTrue(safe.contains("[redacted]"))
    }

    @Test
    fun suppressesTextOnProtectedAndPasswordScreens() {
        assertTrue(DiagnosticLogger.isProtectedPackage("com.paytm"))
        assertTrue(DiagnosticLogger.isProtectedPackage("com.phonepe.app"))
        assertFalse(DiagnosticLogger.isProtectedPackage("com.echo.music"))
        assertEquals("[redacted]", DiagnosticLogger.safeText("com.paytm", "pay 500 to Krishna"))
        assertEquals("[redacted]", DiagnosticLogger.safeText("com.echo.music", "my password", true))
        assertEquals(
            "play god mode",
            DiagnosticLogger.safeText("com.echo.music", "play god mode")
        )

        val ctx = DiagnosticLogger.beginCommand(
            commandText = "transfer 5000 to Krishna",
            sttEngine = "groq-whisper",
            foregroundPackage = "com.paytm"
        )
        DiagnosticLogger.outcome(ctx, "SUCCESS", "Done.")
        val input = JSONObject(readLines().first())
        assertEquals("[redacted]", input.getString("text"))
        assertTrue(input.getBoolean("suppressed"))
    }

    @Test
    fun rotatesLogAfterTwoMegabytes() {
        val file = DiagnosticLogger.logFileForTest()!!
        file.writeBytes(ByteArray(DiagnosticLogger.MAX_BYTES - 5) { 'a'.code.toByte() })
        assertTrue(DiagnosticLogger.needsRotation(file.length(), 100))
        DiagnosticLogger.appendForTest("""{"type":"OUTCOME"}""")
        val rotated = File(dir, "july_flight_log.1.jsonl")
        assertTrue("previous log should be rotated", rotated.exists())
        assertTrue(
            "new log should start small",
            DiagnosticLogger.logFileForTest()!!.length() < 200
        )
    }

    @Test
    fun routesPlayMyPlaylistLocally() {
        val call = LocalCommands.parse("play my playlist songs")
            ?.getJSONArray("function_calls")?.getJSONObject(0)
        assertNotNull(call)
        assertEquals("play_music", call!!.getString("name"))
        val args = call.getJSONObject("arguments")
        assertTrue(args.getBoolean("playlist"))
        assertFalse(args.has("playlist_name"))
    }

    @Test
    fun routesNamedPlaylistLocally() {
        val call = LocalCommands.parse("play the gym playlist")
            ?.getJSONArray("function_calls")?.getJSONObject(0)
        assertNotNull(call)
        assertEquals("play_music", call!!.getString("name"))
        assertEquals("gym", call.getJSONObject("arguments").getString("playlist_name"))
    }

    @Test
    fun playlistMatchingIgnoresFillerWords() {
        assertTrue(PlaylistMatch.matches("my gym mix", "Gym Mix"))
        assertTrue(PlaylistMatch.matches("road trip", "Road Trip Songs"))
        assertFalse(PlaylistMatch.matches("gym mix", "Workout"))
    }

    @Test
    fun genericPlaylistPhraseAsksWithoutInventingAName() {
        val call = LocalCommands.parse("play songs from my playlist")
            ?.getJSONArray("function_calls")?.getJSONObject(0)
        assertNotNull(call)
        assertEquals("play_music", call!!.getString("name"))
        val args = call.getJSONObject("arguments")
        assertTrue(args.getBoolean("playlist"))
        assertFalse("generic phrase must not become a playlist name", args.has("playlist_name"))
    }

    @Test
    fun namedPlaylistFromPhraseKeepsTheRealName() {
        val call = LocalCommands.parse("play songs from Road Trip playlist")
            ?.getJSONArray("function_calls")?.getJSONObject(0)
        assertNotNull(call)
        assertEquals(
            "road trip",
            call!!.getJSONObject("arguments").getString("playlist_name")
        )
    }

    @Test
    fun saveDebugLogIsZeroTokenCommand() {
        val call = LocalCommands.parse("save debug log")
            ?.getJSONArray("function_calls")?.getJSONObject(0)
        assertNotNull(call)
        assertEquals("save_debug_log", call!!.getString("name"))
        assertNotNull(ToolRegistry.get("save_debug_log"))
    }
}

package com.july.assistant

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Tests for the diskless privacy-safe diagnostic facade and removed diagnostic commands. */
class DiagnosticLoggerTest {

    @Test
    fun recorderWritesZeroFiles() {
        val dir = File(System.getProperty("java.io.tmpdir"), "july-diag-${System.nanoTime()}")
        assertTrue(dir.mkdirs())
        try {
            val ctx = DiagnosticLogger.beginCommand(
                commandText = "play god mode",
                sttEngine = "groq-whisper",
                foregroundPackage = "com.echo.music",
                audio = mapOf("isMusicActive" to false, "output" to "speaker")
            )
            assertNull("no recording context is created in release", ctx)
            assertNull(DiagnosticLogger.current)
            DiagnosticLogger.routeLocal(ctx, "play_music", JSONObject().put("query", "god mode"))
            DiagnosticLogger.outcome(ctx, "SUCCESS", "Playing god mode, sir.")
            DiagnosticLogger.failure(ctx, "ERROR", emptyList(), error = "boom")
            DiagnosticLogger.uiTree(ctx, "UI_TREE_BEFORE", emptyList())
            assertTrue("diagnostics must not create files", dir.listFiles().orEmpty().isEmpty())
        } finally {
            runCatching { dir.deleteRecursively() }
        }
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
        assertEquals("[redacted]", DiagnosticLogger.safeText("com.paytm", "pay 500 to Arun"))
        assertEquals("[redacted]", DiagnosticLogger.safeText("com.echo.music", "my password", true))
        assertEquals(
            "play god mode",
            DiagnosticLogger.safeText("com.echo.music", "play god mode")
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
    fun saveDebugLogAndHighlightFeaturesAreRemoved() {
        assertNull(ToolRegistry.get("save_debug_log"))
        assertNull(ToolRegistry.get("highlight_on_screen"))
        assertNull(LocalCommands.parse("save debug log"))
        val call = LocalCommands.parse("show me where settings is")
            ?.getJSONArray("function_calls")?.optJSONObject(0)
        assertTrue(
            "highlight_on_screen must not be routed",
            call == null || call.optString("name") != "highlight_on_screen"
        )
    }
}

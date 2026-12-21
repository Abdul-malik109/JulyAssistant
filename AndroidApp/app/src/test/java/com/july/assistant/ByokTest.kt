package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ByokTest {

    @Test
    fun detectsOpenAiGrokAndOpenRouterPrefixes() {
        assertEquals(ApiFormat.OPENAI, ApiFormat.detect("gsk_abc123"))
        assertEquals(ApiFormat.OPENAI, ApiFormat.detect("sk-or-v1-abc"))
        assertEquals(ApiFormat.OPENAI, ApiFormat.detect("sk-proj-abc"))
        assertEquals(ApiFormat.OPENAI, ApiFormat.detect("sk-abc"))
    }

    @Test
    fun detectsAnthropicAndGeminiPrefixes() {
        assertEquals(ApiFormat.ANTHROPIC, ApiFormat.detect("sk-ant-api03-abc"))
        assertEquals(ApiFormat.GEMINI, ApiFormat.detect("AIzaSyExample"))
    }

    @Test
    fun keyPrefixDetectionCoversEverySupportedFamilyCaseInsensitively() {
        assertEquals(ApiFormat.ANTHROPIC, ApiFormat.detect("SK-ANT-api03-abc"))
        assertEquals(ApiFormat.GEMINI, ApiFormat.detect("aIZaSyExample"))
        assertEquals(ApiFormat.OPENAI, ApiFormat.detect("GSK_abc123"))
        assertEquals(ApiFormat.OPENAI, ApiFormat.detect("SK-OR-v1-abc"))
        assertEquals(ApiFormat.OPENAI, ApiFormat.detect("SK-PROJ-abc"))
        assertEquals(ApiFormat.OPENAI, ApiFormat.detect("SK-abc"))
    }

    @Test
    fun defaultBaseUrlsMatchTheKeyFamily() {
        assertEquals("https://api.groq.com/openai/v1", ApiFormat.defaultBase("gsk_x"))
        assertEquals("https://api.anthropic.com/v1", ApiFormat.defaultBase("sk-ant-x"))
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta",
            ApiFormat.defaultBase("AIzaX")
        )
        assertEquals("https://openrouter.ai/api/v1", ApiFormat.defaultBase("sk-or-x"))
        assertEquals("https://api.openai.com/v1", ApiFormat.defaultBase("sk-x"))
    }

    @Test
    fun normalisesOpenAiChatCompletionsEndpoint() {
        assertEquals(
            "https://api.openai.com/v1",
            Byok.normalizeBaseUrl("https://api.openai.com/v1/chat/completions/")
        )
        assertEquals(
            "https://api.groq.com/openai/v1",
            Byok.normalizeBaseUrl("https://api.groq.com/openai/v1/chat/completions?x=1")
        )
    }

    @Test
    fun normalisesAnthropicMessagesEndpoint() {
        assertEquals(
            "https://api.anthropic.com/v1",
            Byok.normalizeBaseUrl("https://api.anthropic.com/v1/messages")
        )
    }

    @Test
    fun normalisesCopiedGeminiGenerateContentUrl() {
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta",
            Byok.normalizeBaseUrl(
                "https://generativelanguage.googleapis.com/v1beta/models/" +
                    "gemini-2.5-flash:generateContent?key=AIza"
            )
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta",
            Byok.normalizeBaseUrl(
                "https://generativelanguage.googleapis.com/v1beta/models"
            )
        )
    }

    @Test
    fun joiningRoutesNeverDoublesSlashes() {
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            Byok.join("https://api.openai.com/v1/", "/chat/completions")
        )
        assertEquals(
            "https://api.anthropic.com/v1/messages",
            Byok.join("https://api.anthropic.com/v1/messages", "messages")
        )
    }

    @Test
    fun modelChainDeduplicatesKeepsOrderAndCaps() {
        val chain = Byok.parseModelChain(
            "model-a",
            "model-a\nmodel-b, model-c; model-d\nmodel-e\nmodel-f\nmodel-g\nmodel-h"
        )
        assertEquals(listOf("model-a", "model-b", "model-c", "model-d", "model-e", "model-f"), chain)
    }

    @Test
    fun modelChainFallsBackWhenEverythingIsBlank() {
        assertEquals(listOf("fallback"), Byok.parseModelChain("", "  ", "fallback"))
    }

    @Test
    fun explicitMusicAppBeatsTheDefault() {
        assertEquals("YouTube", MusicRouting.targetApp("YouTube", "Echo Music"))
        assertEquals("Spotify", MusicRouting.targetApp(" Spotify ", "Echo Music"))
    }

    @Test
    fun omittedMusicAppUsesEchoMusicByDefault() {
        assertEquals("Echo Music", MusicRouting.targetApp("", "Echo Music"))
        assertEquals("Echo Music", MusicRouting.targetApp(null, ""))
        assertEquals("My Player", MusicRouting.targetApp(null, "My Player"))
    }

    @Test
    fun uninstalledDefaultFallsBackToAnInstalledMusicApp() {
        val installed = setOf("Spotify", "YouTube Music")
        assertEquals(
            "Spotify",
            MusicRouting.resolveMusicApp(null, "Echo Music") { it in installed }
        )
        assertEquals(
            "Spotify",
            MusicRouting.resolveMusicApp(null, "") { it in installed }
        )
        assertEquals(
            "YouTube Music",
            MusicRouting.resolveMusicApp(null, "") { it == "YouTube Music" }
        )
        // An explicit app is never silently replaced.
        assertEquals(
            "Echo Music",
            MusicRouting.resolveMusicApp("Echo Music", "Spotify") { it in installed }
        )
        assertEquals(
            "Echo Music",
            MusicRouting.resolveMusicApp(null, "Echo Music") { false }
        )
    }

    @Test
    fun recorderGateHonoursTheGracePeriod() {
        assertFalse(
            RecorderGate.shouldResumeAfterLeave(
                paused = true,
                foregroundSeen = true,
                foregroundPackage = "com.android.launcher",
                recorderPackage = "com.google.android.apps.recorder",
                elapsedMs = 1_000L
            )
        )
        assertTrue(
            RecorderGate.shouldResumeAfterLeave(
                paused = true,
                foregroundSeen = true,
                foregroundPackage = "com.android.launcher",
                recorderPackage = "com.google.android.apps.recorder",
                elapsedMs = 3_000L
            )
        )
    }

    @Test
    fun recorderGateStaysPausedWhileRecorderIsForeground() {
        assertFalse(
            RecorderGate.shouldResumeAfterLeave(
                paused = true,
                foregroundSeen = true,
                foregroundPackage = "com.google.android.apps.recorder",
                recorderPackage = "com.google.android.apps.recorder",
                elapsedMs = 10_000L
            )
        )
        assertFalse(
            RecorderGate.shouldResumeAfterLeave(
                paused = false,
                foregroundSeen = true,
                foregroundPackage = "com.android.launcher",
                recorderPackage = "com.google.android.apps.recorder",
                elapsedMs = 10_000L
            )
        )
    }

    @Test
    fun recorderGateResumesOnlyAfterActiveRecordingStops() {
        assertFalse(
            RecorderGate.shouldResumeAfterStop(true, activeRecordings = 1, elapsedMs = 8_000L)
        )
        assertFalse(
            RecorderGate.shouldResumeAfterStop(true, activeRecordings = 0, elapsedMs = 1_000L)
        )
        assertTrue(
            RecorderGate.shouldResumeAfterStop(true, activeRecordings = 0, elapsedMs = 4_000L)
        )
        assertFalse(
            RecorderGate.shouldResumeAfterStop(false, activeRecordings = 0, elapsedMs = 4_000L)
        )
    }
}

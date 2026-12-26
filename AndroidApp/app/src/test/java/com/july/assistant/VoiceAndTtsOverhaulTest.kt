package com.july.assistant

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceAndTtsOverhaulTest {

    // --------------------------------------------------- VoiceProfileRegistry

    @Test
    fun voiceProfileRegistryEnforcesConsentSwitchesRenamesAndDeletesFile() {
        var json = ""
        val deletedPaths = mutableListOf<String>()
        val reg = VoiceProfileRegistry(
            readJson = { json },
            writeJson = { json = it },
            deleteFile = { path -> deletedPaths.add(path); true }
        )

        // Consent is required.
        val rejected = reg.addVoice("Test", "/tmp/a.wav", 6000, VoiceSource.RECORDED, consentConfirmed = false)
        assertTrue(rejected.isFailure)

        val added = reg.addVoice("My Voice", "/tmp/a.wav", 8000, VoiceSource.RECORDED, consentConfirmed = true)
        assertTrue(added.isSuccess)
        val first = added.getOrThrow()
        assertEquals(first.id, reg.activeVoiceId.value)

        val second = reg.addVoice("Tamil Voice", "/tmp/b.wav", 7000, VoiceSource.IMPORTED, consentConfirmed = true).getOrThrow()
        assertEquals(second.id, reg.activeVoiceId.value)

        // Case-insensitive switch by name.
        val switched = reg.switchByName("my voice")
        assertNotNull(switched)
        assertEquals(first.id, reg.activeVoiceId.value)

        // Rename.
        assertTrue(reg.rename(first.id, "Studio Voice"))
        assertEquals("Studio Voice", reg.activeVoice()?.name)

        // Deleting active voice removes file and clears activeVoiceId.
        assertTrue(reg.delete(first.id))
        assertEquals(listOf("/tmp/a.wav"), deletedPaths)
        assertNull(reg.activeVoiceId.value)
        assertEquals(1, reg.profiles.value.size)
    }

    // --------------------------------------------------------- LocalCommands

    private fun firstCall(text: String): JSONObject? =
        LocalCommands.parse(text)?.optJSONArray("function_calls")?.optJSONObject(0)

    @Test
    fun localCommandsHandleVoiceCloningAndSwitching() {
        assertEquals("open_voice_library", firstCall("clone voice")?.optString("name"))
        assertEquals("open_voice_library", firstCall("clone my voice")?.optString("name"))
        assertEquals("open_voice_library", firstCall("record a new voice")?.optString("name"))
        assertEquals("list_voices", firstCall("which voice is active")?.optString("name"))

        val sw = firstCall("switch voice to Arun")
        assertNotNull(sw)
        assertEquals("switch_voice", sw!!.optString("name"))
        assertEquals("arun", sw.optJSONObject("arguments")?.optString("voice_name"))
    }

    // ---------------------------------------------------------- TextSplitter

    @Test
    fun textSplitterHandlesEnglishTamilCodeMixedAndNewlines() {
        assertTrue(TextSplitter.splitSentences("   ").isEmpty())
        val mixed = TextSplitter.splitSentences("வணக்கம், nice to meet you! இது இரண்டாவது வாக்கியம்.\nDone.")
        assertEquals(3, mixed.size)
        assertTrue(mixed[0].contains("வணக்கம்"))
        assertTrue(mixed[1].contains("இரண்டாவது"))
        assertEquals("Done.", mixed[2])
    }

    // ------------------------------------------------------ CloudApiTtsEngine

    @Test(expected = IllegalArgumentException::class)
    fun cloudApiRejectsCleartextHttp() {
        CloudApiTtsEngine.buildRequest(
            preset = CloudTtsPreset.OPENAI_COMPATIBLE,
            endpoint = "http://insecure.example.com/v1/audio/speech",
            apiKey = "sk-test1234567890",
            authHeader = "Authorization",
            modelId = "my-model",
            voiceId = "my-voice",
            responseFormat = "wav",
            text = "Hello"
        )
    }

    @Test
    fun cloudApiBuildsGroqAndElevenLabsRequestsProperly() {
        val groq = CloudApiTtsEngine.buildRequest(
            preset = CloudTtsPreset.GROQ_ORPHEUS,
            endpoint = CloudTtsPreset.GROQ_ORPHEUS.defaultEndpoint,
            apiKey = "gsk_test1234567890",
            authHeader = "Authorization",
            modelId = "canopylabs/orpheus-v1-english",
            voiceId = "autumn",
            responseFormat = "wav",
            speed = 1.1f,
            text = "At your service, sir."
        )
        assertEquals("Bearer gsk_test1234567890", groq.headers["Authorization"])
        val groqBody = JSONObject(groq.bodyJson)
        assertEquals("canopylabs/orpheus-v1-english", groqBody.getString("model"))
        assertEquals("autumn", groqBody.getString("voice"))
        assertEquals("wav", groqBody.getString("response_format"))

        val el = CloudApiTtsEngine.buildRequest(
            preset = CloudTtsPreset.ELEVENLABS,
            endpoint = CloudTtsPreset.ELEVENLABS.defaultEndpoint,
            apiKey = "el_secret_key_12345",
            authHeader = "xi-api-key",
            modelId = "eleven_multilingual_v2",
            voiceId = "customVoice123",
            responseFormat = "mp3",
            text = "Hello sir."
        )
        assertEquals("https://api.elevenlabs.io/v1/text-to-speech/customVoice123", el.url)
        assertEquals("el_secret_key_12345", el.headers["xi-api-key"])
        assertEquals("Hello sir.", JSONObject(el.bodyJson).getString("text"))
    }

    @Test
    fun diagnosticLoggerRedactsCloudTtsHeadersAndKeys() {
        val leaked = "Authorization: Bearer gsk_abcdefghijklmno xi-api-key: mysecret123"
        val safe = DiagnosticLogger.redact(leaked)
        assertFalse(safe.contains("gsk_abcdefghijklmno"))
        assertFalse(safe.contains("mysecret123"))
    }

    // --------------------------------------------------- BrainPrompts & ApiKeys

    @Test
    fun brainPromptRequiresTamilScriptForCodeMixing() {
        val prompt = BrainPrompts.system(now = 0L)
        assertTrue(prompt.contains("Tamil script"))
        assertTrue(prompt.contains("never write Romanized Tanglish"))
    }

    @Test
    fun apiKeysIncludesTtsSlotSpec() {
        assertNotNull(ApiKeys.spec("tts"))
    }

    @Test
    fun modelDownloadPacksAllHaveHttpsUrlsAndRealSha256Digests() {
        val all = ModelDownloadManager.pocketTtsSpecs +
            ModelDownloadManager.moonshineSpecs("tiny-streaming") +
            ModelDownloadManager.moonshineSpecs("small-streaming")
        assertEquals(20, all.size)
        val hex64 = Regex("^[0-9a-f]{64}$")
        for (spec in all) {
            assertTrue("URL must be HTTPS: ${spec.url}", spec.url.startsWith("https://"))
            assertTrue("Expected positive size for ${spec.fileName}", spec.expectedBytes > 0L)
            assertNotNull("SHA-256 missing for ${spec.fileName}", spec.sha256)
            assertTrue("SHA-256 invalid for ${spec.fileName}: ${spec.sha256}", hex64.matches(spec.sha256!!))
        }
    }

    // ------------------------------------------- STT/TTS independent selectors

    @Test
    fun ttsModeSwitchesOfflineSherpaAndCloudAndMigratesLegacyPocket() {
        assertEquals(TtsMode.OFFLINE_SHERPA, TtsMode.parse("sherpa"))
        assertEquals(TtsMode.OFFLINE_SHERPA, TtsMode.parse("offline"))
        assertEquals(TtsMode.OFFLINE_SHERPA, TtsMode.parse("piper"))
        // Legacy saved default from the Pocket batch migrates to fast Sherpa.
        assertEquals(TtsMode.OFFLINE_SHERPA, TtsMode.parse("pocket"))
        assertEquals(TtsMode.OFFLINE_SHERPA, TtsMode.parse(null))
        assertEquals(TtsMode.CLOUD_API, TtsMode.parse("cloud_api"))
        assertEquals(TtsMode.CLOUD_API, TtsMode.parse("openai"))
        assertEquals("sherpa", TtsMode.OFFLINE_SHERPA.id)
        assertEquals("cloud_api", TtsMode.CLOUD_API.id)
        assertEquals("sherpa", Settings().ttsProvider)
    }

    @Test
    fun sttModeSwitchesOfflineMoonshineAndCloudGroq() {
        assertEquals(SttMode.MOONSHINE_OFFLINE, SttMode.parse("moonshine"))
        assertEquals(SttMode.MOONSHINE_OFFLINE, SttMode.parse("offline"))
        assertEquals(SttMode.MOONSHINE_OFFLINE, SttMode.parse("local"))
        assertEquals(SttMode.GROQ_CLOUD, SttMode.parse("groq"))
        assertEquals(SttMode.GROQ_CLOUD, SttMode.parse(null))
        assertEquals("moonshine", SttMode.MOONSHINE_OFFLINE.id)
        assertEquals("groq", SttMode.GROQ_CLOUD.id)
        // Defaults remain independent fields on the same Settings object.
        val defaults = Settings()
        assertEquals("groq", defaults.sttProvider)
        assertEquals("sherpa", defaults.ttsProvider)
    }

    @Test
    fun sherpaModelSpecsCoverPiperVitsAndEspeakWithSha256() {
        val specs = ModelDownloadManager.sherpaTtsSpecs
        assertTrue(specs.size > 300)
        val names = specs.map { it.fileName }.toSet()
        assertTrue(names.contains("model.onnx"))
        assertTrue(names.contains("tokens.txt"))
        assertTrue(names.contains("espeak-ng-data/en_dict"))
        assertTrue(names.contains("espeak-ng-data/phontab"))
        assertTrue(names.contains("espeak-ng-data/phondata"))
        assertTrue(names.contains("espeak-ng-data/phonindex"))
        assertTrue(names.contains("espeak-ng-data/intonations"))
        val hex64 = Regex("^[0-9a-f]{64}$")
        for (spec in specs) {
            assertTrue("URL must be HTTPS: ${spec.url}", spec.url.startsWith("https://"))
            assertTrue("Expected positive size for ${spec.fileName}", spec.expectedBytes > 0L)
            assertNotNull("SHA-256 missing for ${spec.fileName}", spec.sha256)
            assertTrue("SHA-256 invalid for ${spec.fileName}", hex64.matches(spec.sha256!!))
            assertFalse("URL must not contain spaces: ${spec.url}", spec.url.contains(' '))
        }
        val model = specs.first { it.fileName == "model.onnx" }
        assertEquals(63_201_425L, model.expectedBytes)
        assertTrue(ModelDownloadManager.sherpaPackSizeMb() in 75L..90L)
    }

    @Test
    fun sherpaCandidateDirectoriesPreferTamilThenEnglishLegacyLayouts() {
        assertEquals(listOf("en_IN", "en", "english", "en_US"), SherpaTtsEngine.candidateDirs(false))
        assertEquals(
            listOf("ta_IN", "ta", "tamil", "en_IN", "en", "english", "en_US"),
            SherpaTtsEngine.candidateDirs(true)
        )
    }
}

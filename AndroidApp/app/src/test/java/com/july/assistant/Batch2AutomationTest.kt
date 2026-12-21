package com.july.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression tests for Batch 2: communication, media and camera automation. */
class Batch2AutomationTest {

    private fun call(text: String) =
        LocalCommands.parse(text)?.getJSONArray("function_calls")?.getJSONObject(0)

    // -------------------------------------------------------------- WhatsApp

    @Test
    fun whatsAppParsesChatOpenAndCalls() {
        val open = WhatsAppCommand.parse("open Rahul's chat in WhatsApp")!!
        assertEquals(WhatsAppCommand.Action.OPEN_CHAT, open.action)
        assertEquals("Rahul", open.contact)

        val openWith = WhatsAppCommand.parse("open chat with Priya")!!
        assertEquals(WhatsAppCommand.Action.OPEN_CHAT, openWith.action)
        assertEquals("Priya", openWith.contact)

        val voice = WhatsAppCommand.parse("call Rahul on WhatsApp")!!
        assertEquals(WhatsAppCommand.Action.VOICE_CALL, voice.action)
        assertEquals("Rahul", voice.contact)

        val video = WhatsAppCommand.parse("video call Rahul on WhatsApp")!!
        assertEquals(WhatsAppCommand.Action.VIDEO_CALL, video.action)
        assertEquals("Rahul", video.contact)

        val voiceExplicit = WhatsAppCommand.parse("voice call Priya on WhatsApp")!!
        assertEquals(WhatsAppCommand.Action.VOICE_CALL, voiceExplicit.action)
    }

    @Test
    fun whatsAppParsesMessageBufferAppendAndReplace() {
        val send = WhatsAppCommand.parse(
            "send a message to Rahul on WhatsApp saying I will be late"
        )!!
        assertEquals(WhatsAppCommand.Action.MESSAGE, send.action)
        assertEquals(WhatsAppCommand.Mode.SEND, send.mode)
        assertEquals("Rahul", send.contact)
        assertEquals("I will be late", send.message)

        val append = WhatsAppCommand.parse("also add see you tomorrow")!!
        assertEquals(WhatsAppCommand.Mode.APPEND, append.mode)
        assertEquals("see you tomorrow", append.message)

        val appendWith = WhatsAppCommand.parse("add see you tomorrow to that message")!!
        assertEquals(WhatsAppCommand.Mode.APPEND, appendWith.mode)
        assertEquals("see you tomorrow", appendWith.message)

        val replace = WhatsAppCommand.parse("delete all and send I am on my way")!!
        assertEquals(WhatsAppCommand.Mode.REPLACE_SEND, replace.mode)
        assertEquals("I am on my way", replace.message)

        val clear = WhatsAppCommand.parse("clear it and send hello")!!
        assertEquals(WhatsAppCommand.Mode.REPLACE_SEND, clear.mode)
        assertEquals("hello", clear.message)

        val appendSend = WhatsAppCommand.parse("also add see you tomorrow and send")!!
        assertEquals(WhatsAppCommand.Mode.APPEND_SEND, appendSend.mode)
        assertEquals("see you tomorrow", appendSend.message)
    }

    @Test
    fun whatsAppLocalRoutesOpenChatCallAndBufferEdits() {
        val open = call("open Rahul's chat in WhatsApp")!!
        assertEquals("whatsapp_action", open.getString("name"))
        assertEquals("open_chat", open.getJSONObject("arguments").getString("action"))

        val callRahul = call("call Rahul on WhatsApp")!!
        assertEquals("whatsapp_action", callRahul.getString("name"))
        assertEquals("voice_call", callRahul.getJSONObject("arguments").getString("action"))

        val video = call("video call Rahul on WhatsApp")!!
        assertEquals("whatsapp_action", video.getString("name"))
        assertEquals("video_call", video.getJSONObject("arguments").getString("action"))

        val append = call("add see you tomorrow to that message")!!
        assertEquals("send_whatsapp_message", append.getString("name"))
        assertEquals("append", append.getJSONObject("arguments").getString("mode"))

        val alsoAdd = call("also add see you tomorrow")!!
        assertEquals("send_whatsapp_message", alsoAdd.getString("name"))
        assertEquals("append", alsoAdd.getJSONObject("arguments").getString("mode"))

        val replace = call("delete all and send I am on my way")!!
        assertEquals("send_whatsapp_message", replace.getString("name"))
        assertEquals(
            "replace_all_and_send",
            replace.getJSONObject("arguments").getString("mode")
        )
    }

    // ------------------------------------------------------------ direct dial

    @Test
    fun directDialNormalisesSpokenNumbers() {
        val plain = DirectDial.parse("9876543210")!!
        assertEquals("9876543210", plain.tel)
        assertEquals("98765 43210", plain.spoken)

        val international = DirectDial.parse("+91 98765 43210")!!
        assertEquals("+919876543210", international.tel)
        assertEquals("+91 98765 43210", international.spoken)

        val landline = DirectDial.parse("044 2345 6789")!!
        assertEquals("04423456789", landline.tel)
        assertEquals("044 2345 6789", landline.spoken)

        assertNull(DirectDial.parse("Rahul"))
        assertNull(DirectDial.parse("12345"))
        assertNull(DirectDial.parse("call Rahul at 9876543210"))
    }

    @Test
    fun numericCallsBypassNameRouting() {
        val number = call("call 9876543210")!!
        assertEquals("call_contact", number.getString("name"))
        assertEquals(
            "9876543210",
            number.getJSONObject("arguments").getString("name_or_number")
        )
        assertFalse(
            number.getJSONObject("arguments").has("sim")
        )

        val name = call("call Vikram")!!
        assertEquals("call_contact", name.getString("name"))
        assertEquals("vikram", name.getJSONObject("arguments").getString("name_or_number"))
    }

    // --------------------------------------------------------------- YouTube

    @Test
    fun youtubeChannelOpenIsNotPlayback() {
        assertEquals(
            "VJ Siddhu Vlogs",
            YouTubeChannelCommand.parse("open VJ Siddhu Vlogs in YouTube")
        )
        assertEquals(
            "VJ Siddhu Vlogs",
            YouTubeChannelCommand.parse("go to VJ Siddhu Vlogs channel on YouTube")
        )
        assertNull(YouTubeChannelCommand.parse("play Arijit Singh songs on YouTube"))
        assertNull(YouTubeChannelCommand.parse("open YouTube"))

        val channel = call("open VJ Siddhu Vlogs in YouTube")!!
        assertEquals("youtube_channel", channel.getString("name"))
        assertEquals(
            "vj siddhu vlogs",
            channel.getJSONObject("arguments").getString("channel")
        )

        val playing = call("play Arijit Singh songs on YouTube")!!
        assertEquals("play_music", playing.getString("name"))
    }

    // -------------------------------------------------------------- playlists

    @Test
    fun unnamedPlaylistPromptReadsUpToFiveNames() {
        val six = listOf("Gym", "Work", "Chill", "Road Trip", "Party", "Focus")
        val visible = PlaylistPrompt.candidates(six)
        assertEquals(5, visible.size)
        assertEquals(
            "Which playlist should I play, sir? I see Gym, Work, Chill, Road Trip, and Party.",
            PlaylistPrompt.sentence(visible)
        )
        assertEquals(
            "Which playlist should I play, sir? I see Gym, Chill, and Road Trip.",
            PlaylistPrompt.sentence(listOf("Gym", "Chill", "Road Trip"))
        )
        assertEquals(
            "Which playlist should I play, sir? I see Gym and Chill.",
            PlaylistPrompt.sentence(listOf("Gym", "Chill"))
        )
    }

    @Test
    fun unnamedPlaylistRoutesToPlaylistMode() {
        val c = call("play a playlist in Spotify")!!
        assertEquals("play_music", c.getString("name"))
        val args = c.getJSONObject("arguments")
        assertTrue(args.getBoolean("playlist"))
        assertEquals("spotify", args.getString("app"))
    }

    // ----------------------------------------------------------------- camera

    @Test
    fun cameraParsesOpenAndFrontBackRecording() {
        assertEquals(CameraCommand.Action.OPEN, CameraCommand.parse("open camera"))
        assertEquals(
            CameraCommand.Action.RECORD_BACK,
            CameraCommand.parse("open camera and start recording")
        )
        assertEquals(CameraCommand.Action.RECORD_BACK, CameraCommand.parse("record a video"))
        assertEquals(
            CameraCommand.Action.RECORD_BACK,
            CameraCommand.parse("start recording using back camera")
        )
        assertEquals(
            CameraCommand.Action.RECORD_FRONT,
            CameraCommand.parse("open camera and start recording using front camera")
        )
        assertEquals(
            CameraCommand.Action.RECORD_FRONT,
            CameraCommand.parse("record a selfie video")
        )
        assertNull(CameraCommand.parse("open gallery"))
        assertNull(CameraCommand.parse("record a voice note"))
    }

    @Test
    fun cameraCommandsRouteToCameraControl() {
        val open = call("open camera")!!
        assertEquals("camera_control", open.getString("name"))
        assertEquals("open", open.getJSONObject("arguments").getString("action"))

        val back = call("record a video")!!
        assertEquals("camera_control", back.getString("name"))
        assertEquals("record_back", back.getJSONObject("arguments").getString("action"))

        val front = call("record a selfie video")!!
        assertEquals("camera_control", front.getString("name"))
        assertEquals("record_front", front.getJSONObject("arguments").getString("action"))
    }

    // ---------------------------------------------------------------- gallery

    @Test
    fun galleryPrefersGalleryThenAlbumsThenPhotos() {
        val gallery = PackageResolver.Launchable("Gallery", "com.sec.android.gallery3d")
        val albums = PackageResolver.Launchable("Albums", "com.example.albums")
        val photos = PackageResolver.Launchable(
            "Photos", "com.google.android.apps.photos"
        )
        val all = listOf(photos, albums, gallery)

        assertEquals(gallery, GalleryPriority.pick("open gallery", all))
        assertEquals(gallery, GalleryPriority.pick("open photos", all))
        assertEquals(gallery, GalleryPriority.pick("open albums", all))
        assertEquals(photos, GalleryPriority.pick("open Google Photos", all))

        assertEquals(albums, GalleryPriority.pick("open albums", listOf(photos, albums)))
        assertEquals(photos, GalleryPriority.pick("open photos", listOf(photos)))

        assertTrue(GalleryPriority.isGalleryRequest("open gallery"))
        assertTrue(GalleryPriority.isGalleryRequest("open my gallery"))
        assertTrue(GalleryPriority.isGalleryRequest("open the photos"))
        assertTrue(GalleryPriority.isGalleryRequest("open photos"))
        assertTrue(GalleryPriority.isGalleryRequest("open albums"))
        assertFalse(GalleryPriority.isGalleryRequest("open camera"))
    }

    @Test
    fun galleryRequestRoutesToOpenApp() {
        val gallery = call("open gallery")!!
        assertEquals("open_app", gallery.getString("name"))
        assertEquals("gallery", gallery.getJSONObject("arguments").getString("app_name"))

        val google = call("open Google Photos")!!
        assertEquals("open_app", google.getString("name"))
        assertEquals(
            "Google Photos",
            google.getJSONObject("arguments").getString("app_name")
        )
    }

    @Test
    fun registryExposesBatchTwoTools() {
        assertNotNull(ToolRegistry.get("whatsapp_action"))
        assertNotNull(ToolRegistry.get("camera_control"))
        assertNotNull(ToolRegistry.get("youtube_channel"))
        assertNotNull(ToolRegistry.get("send_whatsapp_message"))
        val props = ToolRegistry.get("send_whatsapp_message")!!
            .parameters.getJSONObject("properties")
        assertTrue(props.has("mode"))
    }
}

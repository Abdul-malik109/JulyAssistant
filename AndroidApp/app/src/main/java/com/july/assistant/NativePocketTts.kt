package com.july.assistant

import android.os.Build
import android.util.Log

/**
 * Thin JNI wrapper for the warm in-process multilingual Pocket TTS engine
 * powered by `llama.cpp` (`libllama` + `libmtmd`, built into `libjuly_tts.so`).
 *
 * Requires Android 9+ (API 28+) for `llama.cpp`'s native Android platform
 * target; Android 8.x devices gracefully report unavailable and direct users
 * to Cloud TTS API mode.
 */
object NativePocketTts {
    private const val TAG = "NativePocketTts"

    @Volatile
    private var loadedLib: Boolean = false

    @Volatile
    private var loadAttempted: Boolean = false

    fun isPlatformSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

    fun ensureLibraryLoaded(): Boolean {
        if (!isPlatformSupported()) return false
        if (loadAttempted) return loadedLib
        synchronized(this) {
            if (loadAttempted) return loadedLib
            loadAttempted = true
            loadedLib = runCatching {
                System.loadLibrary("july_tts")
                true
            }.onFailure {
                Log.w(TAG, "libjuly_tts.so not bundled in this build (${it.javaClass.simpleName})")
            }.getOrDefault(false)
            return loadedLib
        }
    }

    external fun load(
        modelPath: String,
        mmprojPath: String,
        cacheDir: String,
        modelId: String
    ): Boolean
    external fun getSampleRate(): Int
    external fun synthesize(
        text: String,
        speakerAudioPath: String,
        temperature: Float,
        speakerHash: String
    ): FloatArray?
    external fun cancel()
    external fun unload()
}

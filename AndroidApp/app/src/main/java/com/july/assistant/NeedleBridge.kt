package com.july.assistant

object NeedleBridge {
    init { System.loadLibrary("needle_jni") }

    external fun nativeLoad(data: ByteArray): Int
    external fun nativeInit(system: String, toolsJson: String): Int
    external fun nativeComplete(text: String, maxNewTokens: Int): String
    external fun nativeTranscribe(pcm: FloatArray, samples: Int, keywords: String?): String
    external fun nativeLastError(): String
    external fun nativeReset()
}
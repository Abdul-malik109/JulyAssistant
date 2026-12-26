package com.july.assistant

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Lightweight in-memory stage latency tracker:
 *   STT end -> LLM first token -> action -> TTS start
 *
 * Zero disk I/O and zero telemetry. Values are only surfaced in the UI when
 * [BuildConfig.DEBUG] is true.
 */
object StageTimings {

    @Volatile private var sttEndMs: Long = 0L
    @Volatile private var llmFirstMs: Long = 0L
    @Volatile private var actionMs: Long = 0L
    @Volatile private var ttsStartMs: Long = 0L

    private val _summary = MutableStateFlow("")
    val summary: StateFlow<String> = _summary

    fun reset() {
        sttEndMs = 0L
        llmFirstMs = 0L
        actionMs = 0L
        ttsStartMs = 0L
        _summary.value = ""
    }

    fun markSttEnd(nowMs: Long = System.currentTimeMillis()) {
        sttEndMs = nowMs
        llmFirstMs = 0L
        actionMs = 0L
        ttsStartMs = 0L
        publish()
    }

    fun markLlmFirstToken(nowMs: Long = System.currentTimeMillis()) {
        if (llmFirstMs == 0L) llmFirstMs = nowMs
        publish()
    }

    fun markAction(nowMs: Long = System.currentTimeMillis()) {
        actionMs = nowMs
        publish()
    }

    fun markTtsStart(nowMs: Long = System.currentTimeMillis()) {
        if (ttsStartMs == 0L) ttsStartMs = nowMs
        publish()
    }

    private fun publish() {
        if (sttEndMs <= 0L) {
            _summary.value = ""
            return
        }
        val parts = mutableListOf<String>()
        if (llmFirstMs >= sttEndMs && llmFirstMs > 0L) {
            parts.add("LLM ${llmFirstMs - sttEndMs}ms")
        }
        if (actionMs >= sttEndMs && actionMs > 0L) {
            parts.add("Act ${actionMs - sttEndMs}ms")
        }
        if (ttsStartMs >= sttEndMs && ttsStartMs > 0L) {
            parts.add("TTS ${ttsStartMs - sttEndMs}ms")
        }
        _summary.value = parts.joinToString(" · ")
    }
}

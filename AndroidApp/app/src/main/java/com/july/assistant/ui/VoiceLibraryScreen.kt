package com.july.assistant.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.july.assistant.VoiceOutput
import com.july.assistant.VoiceProfile
import com.july.assistant.VoiceProfileStore
import com.july.assistant.VoiceSource
import com.july.assistant.ui.theme.CrimsonSoft
import com.july.assistant.ui.theme.ObsidianTint
import com.july.assistant.ui.theme.Sage
import com.july.assistant.ui.theme.TextMuted
import com.july.assistant.ui.theme.TextPrimary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlin.math.sqrt

/**
 * Obsidian frosted-glass multi-voice cloning manager.
 * Stores voice clips strictly inside `filesDir/voices/` (excluded from backup,
 * never uploaded anywhere). Applies to Offline Multilingual Pocket TTS mode.
 */
@Composable
fun VoiceLibraryScreen(
    modifier: Modifier = Modifier,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val registry = remember(context) { VoiceProfileStore.init(context) }
    val profiles by registry.profiles.collectAsState()
    val activeVoiceId by registry.activeVoiceId.collectAsState()

    var voiceName by remember { mutableStateOf("") }
    var consentChecked by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf(false) }
    var recordSeconds by remember { mutableIntStateOf(0) }
    var audioLevel by remember { mutableFloatStateOf(0f) }
    var pendingFile by remember { mutableStateOf<File?>(null) }
    var pendingDurationMs by remember { mutableStateOf(0L) }
    var pendingSource by remember { mutableStateOf(VoiceSource.RECORDED) }
    var statusMessage by remember { mutableStateOf("") }
    var previewPlayer by remember { mutableStateOf<MediaPlayer?>(null) }
    var renaming by remember { mutableStateOf<VoiceProfile?>(null) }
    var renameText by remember { mutableStateOf("") }

    var activeRecorder by remember { mutableStateOf<VoiceClipRecorder?>(null) }

    fun stopPreview() {
        runCatching {
            previewPlayer?.stop()
            previewPlayer?.release()
        }
        previewPlayer = null
    }

    fun playPreview(path: String) {
        stopPreview()
        runCatching {
            val mp = MediaPlayer().apply {
                setDataSource(path)
                setOnCompletionListener { stopPreview() }
                prepare()
                start()
            }
            previewPlayer = mp
        }.onFailure {
            statusMessage = "Could not play audio preview."
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            activeRecorder?.stop()
            stopPreview()
        }
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) statusMessage = "Microphone permission is required to record a voice clip."
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val imported = withContext(Dispatchers.IO) { copyImportedClip(context, uri) }
            imported.onSuccess { (file, duration) ->
                pendingFile?.delete()
                pendingFile = file
                pendingDurationMs = duration
                pendingSource = VoiceSource.IMPORTED
                statusMessage = "Clip imported. Preview it, then tap Save & Use."
            }.onFailure { e ->
                statusMessage = e.message ?: "Could not import clip."
            }
        }
    }

    SettingsSubPage(
        modifier = modifier,
        title = "Voice Library",
        subtitle = "Cloned voices stay strictly on this phone for Offline Pocket TTS.",
        onBack = onBack
    ) {
        item {
            GlassCard(contentPadding = PaddingValues(16.dp)) {
                Text(
                    "Record or import a voice",
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary
                )
                Text(
                    "Use a clean 5–15 second clip (Indian accent recommended for best Tamil & Indian English delivery). Cloned voices apply only to Offline Pocket TTS mode.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted
                )
                OutlinedTextField(
                    value = voiceName,
                    onValueChange = { voiceName = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Voice name") },
                    placeholder = { Text("e.g. My Voice") }
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = consentChecked,
                        onCheckedChange = { consentChecked = it },
                        colors = CheckboxDefaults.colors(checkedColor = Sage)
                    )
                    Text(
                        "This is my voice or I have explicit permission from the speaker to clone it.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextPrimary,
                        modifier = Modifier.weight(1f)
                    )
                }

                if (recording) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Recording… ${recordSeconds}s / 15s",
                            style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                            color = CrimsonSoft
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(Color.White.copy(alpha = 0.08f))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(audioLevel.coerceIn(0.05f, 1f))
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(Sage)
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassButton(
                        text = if (recording) "Stop" else "Record 5–15s",
                        enabled = consentChecked && (recording || voiceName.isNotBlank()),
                        danger = recording,
                        onClick = {
                            if (recording) {
                                recording = false
                                val rec = activeRecorder
                                activeRecorder = null
                                scope.launch {
                                    val saved = withContext(Dispatchers.IO) { rec?.finish() }
                                    if (saved != null) {
                                        pendingFile?.delete()
                                        pendingFile = saved.first
                                        pendingDurationMs = saved.second
                                        pendingSource = VoiceSource.RECORDED
                                        statusMessage = "Recorded ${saved.second / 1000}s clip. Preview or Save & Use."
                                    }
                                }
                            } else {
                                val hasPerm = ContextCompat.checkSelfPermission(
                                    context, Manifest.permission.RECORD_AUDIO
                                ) == PackageManager.PERMISSION_GRANTED
                                if (!hasPerm) {
                                    micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    return@GlassButton
                                }
                                stopPreview()
                                val outFile = File(VoiceProfileStore.voicesDir(context), "${UUID.randomUUID()}.wav")
                                val rec = VoiceClipRecorder(outFile)
                                activeRecorder = rec
                                recording = true
                                recordSeconds = 0
                                statusMessage = ""
                                scope.launch(Dispatchers.IO) {
                                    rec.recordLoop { level, elapsedSec ->
                                        audioLevel = level
                                        recordSeconds = elapsedSec
                                    }
                                }
                                scope.launch {
                                    while (isActive && recording) {
                                        delay(250)
                                        if (recordSeconds >= 15 && recording) {
                                            recording = false
                                            val r = activeRecorder
                                            activeRecorder = null
                                            val saved = withContext(Dispatchers.IO) { r?.finish() }
                                            if (saved != null) {
                                                pendingFile?.delete()
                                                pendingFile = saved.first
                                                pendingDurationMs = saved.second
                                                pendingSource = VoiceSource.RECORDED
                                                statusMessage = "Reached 15s limit. Preview or Save & Use."
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    )
                    GlassButton(
                        text = "Import clip",
                        enabled = consentChecked && !recording && voiceName.isNotBlank(),
                        primary = false,
                        onClick = {
                            importLauncher.launch(arrayOf("audio/wav", "audio/x-wav", "audio/mpeg"))
                        }
                    )
                }

                val readyClip = pendingFile
                if (readyClip != null && readyClip.exists()) {
                    SoftDivider()
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GlassButton(
                            text = "Preview",
                            primary = false,
                            onClick = { playPreview(readyClip.absolutePath) }
                        )
                        GlassButton(
                            text = "Save & Use",
                            onClick = {
                                val res = registry.addVoice(
                                    name = voiceName,
                                    filePath = readyClip.absolutePath,
                                    durationMs = pendingDurationMs,
                                    source = pendingSource,
                                    consentConfirmed = consentChecked,
                                    setActive = true
                                )
                                res.onSuccess {
                                    pendingFile = null
                                    voiceName = ""
                                    statusMessage = "Saved \"${it.name}\" and set as active voice."
                                }.onFailure {
                                    statusMessage = it.message ?: "Could not save voice."
                                }
                            }
                        )
                    }
                }

                if (statusMessage.isNotBlank()) {
                    Text(
                        statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = Sage
                    )
                }
            }
        }

        item {
            GlassCard(contentPadding = PaddingValues(16.dp)) {
                Text(
                    "Saved voices",
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary
                )
                if (profiles.isEmpty()) {
                    Text(
                        "No cloned voices saved yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted
                    )
                }
                profiles.forEachIndexed { idx, profile ->
                    if (idx > 0) SoftDivider()
                    val isActive = profile.id == activeVoiceId
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    profile.name,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    "${profile.source.name.lowercase()} · ${(profile.durationMs / 1000).coerceAtLeast(1)}s",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                    color = TextMuted
                                )
                            }
                            if (isActive) {
                                GlassStatusPill("Active", tone = GlassTone.Ready)
                            } else {
                                GlassButton(
                                    text = "Use",
                                    primary = false,
                                    onClick = {
                                        registry.setActive(profile.id)
                                        statusMessage = "Active voice set to \"${profile.name}\"."
                                    }
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            GlassButton(
                                text = "Preview",
                                primary = false,
                                onClick = { playPreview(profile.filePath) }
                            )
                            GlassButton(
                                text = "Test Reply",
                                primary = false,
                                onClick = {
                                    registry.setActive(profile.id)
                                    val started = VoiceOutput.speak(
                                        context = context,
                                        text = "வணக்கம், nice to meet you, sir.",
                                        onFailure = { err -> statusMessage = err }
                                    )
                                    if (started) statusMessage = "Synthesizing with \"${profile.name}\"…"
                                }
                            )
                            GlassButton(
                                text = "Rename",
                                primary = false,
                                onClick = {
                                    renaming = profile
                                    renameText = profile.name
                                }
                            )
                            GlassButton(
                                text = "Delete",
                                primary = false,
                                danger = true,
                                onClick = {
                                    stopPreview()
                                    registry.delete(profile.id)
                                    statusMessage = "Deleted \"${profile.name}\"."
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    renaming?.let { target ->
        AlertDialog(
            onDismissRequest = { renaming = null },
            containerColor = ObsidianTint,
            shape = RoundedCornerShape(24.dp),
            title = { Text("Rename voice", color = TextPrimary) },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    label = { Text("Voice name") }
                )
            },
            confirmButton = {
                GlassButton(
                    text = "Save",
                    onClick = {
                        registry.rename(target.id, renameText)
                        renaming = null
                    }
                )
            },
            dismissButton = {
                GlassButton(
                    text = "Cancel",
                    primary = false,
                    onClick = { renaming = null }
                )
            }
        )
    }
}

/** Records mono 16 kHz PCM into a standard WAV file compatible with libmtmd. */
private class VoiceClipRecorder(private val outFile: File) {
    @Volatile private var active = true
    private val pcmOut = ByteArrayOutputStream()
    private val sampleRate = 16_000
    private var startedAtMs = 0L

    @SuppressLint("MissingPermission")
    fun recordLoop(onProgress: (Float, Int) -> Unit) {
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        val recorder = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf
            )
        }.getOrNull() ?: return
        val buf = ShortArray(1024)
        startedAtMs = System.currentTimeMillis()
        try {
            recorder.startRecording()
            while (active) {
                val read = recorder.read(buf, 0, buf.size)
                if (read > 0) {
                    var sum = 0.0
                    for (i in 0 until read) {
                        val s = buf[i]
                        pcmOut.write(s.toInt() and 0xFF)
                        pcmOut.write((s.toInt() shr 8) and 0xFF)
                        sum += s.toDouble() * s.toDouble()
                    }
                    val rms = sqrt(sum / read) / Short.MAX_VALUE
                    val elapsed = ((System.currentTimeMillis() - startedAtMs) / 1000L).toInt()
                    onProgress((rms * 4.0).toFloat().coerceIn(0f, 1f), elapsed)
                }
            }
        } finally {
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
        }
    }

    fun stop() {
        active = false
    }

    fun finish(): Pair<File, Long>? {
        active = false
        val pcm = pcmOut.toByteArray()
        if (pcm.isEmpty()) return null
        writeWav(outFile, pcm, sampleRate, 1, 16)
        val durationMs = (pcm.size / 2L) * 1000L / sampleRate
        return outFile to durationMs
    }

    private fun writeWav(file: File, pcm: ByteArray, rate: Int, channels: Int, bits: Int) {
        val byteRate = rate * channels * bits / 8
        val totalLen = pcm.size + 36
        FileOutputStream(file).use { out ->
            out.write("RIFF".toByteArray())
            out.write(intLe(totalLen))
            out.write("WAVEfmt ".toByteArray())
            out.write(intLe(16))
            out.write(shortLe(1))
            out.write(shortLe(channels))
            out.write(intLe(rate))
            out.write(intLe(byteRate))
            out.write(shortLe(channels * bits / 8))
            out.write(shortLe(bits))
            out.write("data".toByteArray())
            out.write(intLe(pcm.size))
            out.write(pcm)
        }
    }

    private fun intLe(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte(),
        ((v shr 16) and 0xFF).toByte(),
        ((v shr 24) and 0xFF).toByte()
    )

    private fun shortLe(v: Int): ByteArray = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v shr 8) and 0xFF).toByte()
    )
}

private fun copyImportedClip(context: Context, uri: Uri): Result<Pair<File, Long>> = runCatching {
    val maxBytes = 10L * 1024L * 1024L
    var name = "clip.wav"
    var size = -1L
    context.contentResolver.query(uri, null, null, null, null)?.use { c ->
        val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
        if (c.moveToFirst()) {
            if (nameIdx >= 0) name = c.getString(nameIdx) ?: name
            if (sizeIdx >= 0) size = c.getLong(sizeIdx)
        }
    }
    if (size > maxBytes) error("Audio clip must be under 10 MB.")
    val ext = if (name.endsWith(".mp3", ignoreCase = true)) "mp3" else "wav"
    val dest = File(VoiceProfileStore.voicesDir(context), "${UUID.randomUUID()}.$ext")
    context.contentResolver.openInputStream(uri)?.use { input ->
        dest.outputStream().use { out -> input.copyTo(out) }
    } ?: error("Could not read selected file.")
    if (dest.length() == 0L || dest.length() > maxBytes) {
        dest.delete()
        error("Invalid audio file size.")
    }
    val durationMs = runCatching {
        val mp = MediaPlayer().apply {
            setDataSource(dest.absolutePath)
            prepare()
        }
        val d = mp.duration.toLong()
        mp.release()
        d
    }.getOrDefault(5_000L)
    dest to durationMs
}

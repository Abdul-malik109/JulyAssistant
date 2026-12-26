package com.july.assistant

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

enum class VoiceSource { RECORDED, IMPORTED }

data class VoiceProfile(
    val id: String,
    val name: String,
    val filePath: String,
    val createdAt: Long,
    val durationMs: Long,
    val source: VoiceSource,
    val consentConfirmed: Boolean
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("filePath", filePath)
        .put("createdAt", createdAt)
        .put("durationMs", durationMs)
        .put("source", source.name)
        .put("consentConfirmed", consentConfirmed)

    companion object {
        fun fromJson(obj: JSONObject): VoiceProfile? {
            val id = obj.optString("id").trim()
            val name = obj.optString("name").trim()
            val filePath = obj.optString("filePath").trim()
            if (id.isEmpty() || name.isEmpty() || filePath.isEmpty()) return null
            val source = runCatching {
                VoiceSource.valueOf(obj.optString("source", VoiceSource.RECORDED.name))
            }.getOrDefault(VoiceSource.RECORDED)
            return VoiceProfile(
                id = id,
                name = name,
                filePath = filePath,
                createdAt = obj.optLong("createdAt", 0L),
                durationMs = obj.optLong("durationMs", 0L),
                source = source,
                consentConfirmed = obj.optBoolean("consentConfirmed", false)
            )
        }
    }
}

/**
 * Pure JVM-testable multi-voice profile registry.
 * Persists metadata via a caller-supplied JSON string and deletes audio files
 * from disk on removal. Never uploads any voice clip off the device.
 */
class VoiceProfileRegistry(
    private val readJson: () -> String,
    private val writeJson: (String) -> Unit,
    private val deleteFile: (String) -> Boolean = { path -> File(path).let { !it.exists() || it.delete() } }
) {
    private val _profiles = MutableStateFlow<List<VoiceProfile>>(emptyList())
    val profiles: StateFlow<List<VoiceProfile>> = _profiles

    private val _activeVoiceId = MutableStateFlow<String?>(null)
    val activeVoiceId: StateFlow<String?> = _activeVoiceId

    init {
        load()
    }

    fun load() {
        val raw = runCatching { readJson() }.getOrDefault("")
        if (raw.isBlank()) return
        runCatching {
            val root = JSONObject(raw)
            val arr = root.optJSONArray("profiles") ?: JSONArray()
            val list = mutableListOf<VoiceProfile>()
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { VoiceProfile.fromJson(it) }?.let { list.add(it) }
            }
            _profiles.value = list
            val active = root.optString("activeVoiceId").takeIf { it.isNotBlank() }
            _activeVoiceId.value = active?.takeIf { id -> list.any { it.id == id } }
        }
    }

    private fun persist() {
        val arr = JSONArray()
        _profiles.value.forEach { arr.put(it.toJson()) }
        val root = JSONObject()
            .put("profiles", arr)
            .put("activeVoiceId", _activeVoiceId.value.orEmpty())
        writeJson(root.toString())
    }

    fun activeVoice(): VoiceProfile? {
        val id = _activeVoiceId.value ?: return null
        return _profiles.value.firstOrNull { it.id == id }
    }

    fun addVoice(
        name: String,
        filePath: String,
        durationMs: Long,
        source: VoiceSource,
        consentConfirmed: Boolean,
        setActive: Boolean = true,
        id: String = UUID.randomUUID().toString()
    ): Result<VoiceProfile> {
        val cleanName = name.trim()
        if (!consentConfirmed) {
            return Result.failure(IllegalArgumentException("Consent confirmation is required."))
        }
        if (cleanName.isEmpty()) {
            return Result.failure(IllegalArgumentException("Voice name is required."))
        }
        if (filePath.isBlank()) {
            return Result.failure(IllegalArgumentException("Voice audio file path is required."))
        }
        val profile = VoiceProfile(
            id = id,
            name = cleanName,
            filePath = filePath,
            createdAt = System.currentTimeMillis(),
            durationMs = durationMs.coerceAtLeast(0L),
            source = source,
            consentConfirmed = true
        )
        _profiles.value = _profiles.value + profile
        if (setActive || _activeVoiceId.value == null) {
            _activeVoiceId.value = profile.id
        }
        persist()
        return Result.success(profile)
    }

    fun setActive(id: String): Boolean {
        if (_profiles.value.none { it.id == id }) return false
        _activeVoiceId.value = id
        persist()
        return true
    }

    /** Case-insensitive lookup by voice name for `"switch voice to <name>"`. */
    fun switchByName(query: String): VoiceProfile? {
        val q = query.trim().lowercase(Locale.US)
        if (q.isEmpty()) return null
        val exact = _profiles.value.firstOrNull { it.name.trim().lowercase(Locale.US) == q }
            ?: _profiles.value.firstOrNull { it.name.trim().lowercase(Locale.US).contains(q) }
            ?: return null
        _activeVoiceId.value = exact.id
        persist()
        return exact
    }

    fun rename(id: String, newName: String): Boolean {
        val clean = newName.trim()
        if (clean.isEmpty()) return false
        val current = _profiles.value
        val idx = current.indexOfFirst { it.id == id }
        if (idx < 0) return false
        val updated = current.toMutableList()
        updated[idx] = updated[idx].copy(name = clean)
        _profiles.value = updated
        persist()
        return true
    }

    fun delete(id: String): Boolean {
        val target = _profiles.value.firstOrNull { it.id == id } ?: return false
        deleteFile(target.filePath)
        _profiles.value = _profiles.value.filterNot { it.id == id }
        if (_activeVoiceId.value == id) {
            _activeVoiceId.value = null
        }
        persist()
        return true
    }
}

/** Process-wide local voice profile store backed by `filesDir/voices/`. */
object VoiceProfileStore {
    private const val PREF_FILE = "july_voice_profiles"
    private const val PREF_KEY = "registry_json"
    const val VOICES_DIR_NAME = "voices"

    @Volatile
    private var registry: VoiceProfileRegistry? = null

    fun init(context: Context): VoiceProfileRegistry {
        registry?.let { return it }
        synchronized(this) {
            registry?.let { return it }
            val app = context.applicationContext
            val prefs = app.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            val created = VoiceProfileRegistry(
                readJson = { prefs.getString(PREF_KEY, "") ?: "" },
                writeJson = { json -> prefs.edit().putString(PREF_KEY, json).apply() }
            )
            registry = created
            return created
        }
    }

    fun voicesDir(context: Context): File =
        File(context.applicationContext.filesDir, VOICES_DIR_NAME).apply { mkdirs() }

    fun getOrNull(): VoiceProfileRegistry? = registry

    fun profiles(): List<VoiceProfile> = registry?.profiles?.value.orEmpty()

    fun activeVoice(): VoiceProfile? = registry?.activeVoice()

    fun activeVoiceFlow(): StateFlow<String?>? = registry?.activeVoiceId

    fun profilesFlow(): StateFlow<List<VoiceProfile>>? = registry?.profiles
}

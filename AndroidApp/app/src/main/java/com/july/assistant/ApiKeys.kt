package com.july.assistant

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.tink.AeadSerializer
import com.google.crypto.tink.Aead
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.aead.AesGcmKeyManager
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.KeyGenerator

/**
 * One encrypted store for every provider secret.
 *
 * Keys are stored in a DataStore file encrypted with Tink AEAD. The Tink keyset
 * is itself encrypted by a non-exportable Android Keystore master key
 * (`setUserAuthenticationRequired(false)`, so background voice commands work).
 * Values from the legacy `july_secrets` SharedPreferences store are decrypted
 * once with [SecretBox], migrated, and then removed. There is no plaintext
 * fallback.
 *
 * The public API stays synchronous for existing callers. Reads come from an
 * in-memory cache, while disk I/O and migration run on [Dispatchers.IO], so the
 * main thread is never blocked.
 */
object ApiKeys {

    data class Spec(
        val id: String,
        val label: String,
        val pref: String,
        val alias: String,
        val hint: String
    )

    val ALL: List<Spec> = listOf(
        Spec("brain", "Brain / LLM key", "brain_api_key", "july_brain_key", "sk-…"),
        Spec("stt", "Speech-to-text key", "stt_api_key", "july_stt_key", "sk-…"),
        Spec("tts", "Text-to-speech key", "tts_api_key", "july_tts_key", "sk-…"),
        Spec("jev", "TypeSafe Jev key", "jev_api_key", "july_jev_key", "ts_…"),
        Spec("gemini", "Google Gemini", "gemini_api_key", "july_gemini_key", "AIza…"),
        Spec("groq", "Groq", "groq_api_key", "july_groq_key", "gsk_…")
    )

    private const val TAG = "JulyApiKeys"
    private const val DATASTORE_NAME = "july_api_keys.json"
    private const val LEGACY_PREFS = "july_secrets"
    private const val TINK_KEYSET_PREF = "july_tink_keyset"
    private const val TINK_KEYSET_NAME = "july_api_keys_keyset"
    private const val MASTER_KEY_ALIAS = "july_api_keys_master"
    private const val MASTER_KEY_URI = "android-keystore://$MASTER_KEY_ALIAS"

    internal val ASSOCIATED_DATA: ByteArray = "com.july.assistant.api-keys.v1".toByteArray(Charsets.UTF_8)

    /** Versioned JSON payload encrypted as a single Tink AEAD ciphertext by [AeadSerializer]. */
    internal object JsonSerializer : Serializer<Map<String, String>> {
        override val defaultValue: Map<String, String> = emptyMap()

        override suspend fun readFrom(input: InputStream): Map<String, String> {
            val raw = input.readBytes().toString(Charsets.UTF_8)
            if (raw.isBlank()) return emptyMap()
            return try {
                val obj = JSONObject(raw)
                val out = linkedMapOf<String, String>()
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = obj.optString(key, "").trim()
                    if (value.isNotEmpty()) out[key] = value
                }
                out
            } catch (e: Exception) {
                throw CorruptionException("Invalid encrypted API key payload", e)
            }
        }

        override suspend fun writeTo(t: Map<String, String>, output: OutputStream) {
            val obj = JSONObject()
            t.toSortedMap().forEach { (key, value) -> obj.put(key, value) }
            output.write(obj.toString().toByteArray(Charsets.UTF_8))
        }
    }

    internal fun encryptedSerializer(aead: Aead): Serializer<Map<String, String>> =
        AeadSerializer(aead, JsonSerializer, ASSOCIATED_DATA)

    internal data class LegacyMigration(
        val merged: Map<String, String>,
        val migrated: Map<String, String>,
        val prefsToRemove: List<String>,
        val aliasesToRemove: List<String>
    )

    /**
     * Pure migration plan: decrypt legacy entries, keep any newer value already
     * in the encrypted store, and mark known legacy entries/aliases for removal.
     * Corrupt legacy entries are skipped rather than crashing startup.
     */
    internal fun planLegacyMigration(
        existing: Map<String, String>,
        legacyPayloads: Map<String, String>,
        decrypt: (String, String) -> String
    ): LegacyMigration {
        val merged = existing.toMutableMap()
        val migrated = linkedMapOf<String, String>()
        val prefs = mutableListOf<String>()
        val aliases = mutableListOf<String>()
        for (spec in ALL) {
            val payload = legacyPayloads[spec.pref]?.trim().orEmpty()
            if (payload.isEmpty()) continue
            prefs.add(spec.pref)
            aliases.add(spec.alias)
            val plain = runCatching { decrypt(spec.alias, payload) }
                .getOrNull()
                ?.trim()
                .orEmpty()
            if (plain.isEmpty()) continue
            if (merged[spec.id].isNullOrEmpty()) {
                merged[spec.id] = plain
                migrated[spec.id] = plain
            }
        }
        return LegacyMigration(merged, migrated, prefs, aliases)
    }

    private val lock = Any()
    private val started = AtomicBoolean(false)
    private val storeReady = CompletableDeferred<DataStore<Map<String, String>>?>()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = mutableMapOf<String, String?>()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var cache: Map<String, String> = emptyMap()

    @Volatile
    private var loaded = false

    @Volatile
    private var storageAvailable = false

    fun init(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (started.compareAndSet(false, true)) {
            ioScope.launch { loadInitial(app) }
        }
    }

    fun spec(id: String): Spec? = ALL.firstOrNull { it.id == id }

    fun get(id: String): String {
        if (spec(id) == null) return ""
        return cache[id].orEmpty()
    }

    fun has(id: String): Boolean = get(id).isNotEmpty()

    fun save(id: String, value: String): Boolean {
        val s = spec(id) ?: return false
        if (appContext == null) return false
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return clear(id)
        synchronized(lock) {
            if (loaded && !storageAvailable) return false
            cache = cache + (s.id to trimmed)
            if (!loaded) pending[s.id] = trimmed
        }
        ioScope.launch {
            val store = storeReady.await() ?: return@launch
            runCatching {
                store.updateData { current -> current + (s.id to trimmed) }
            }.onFailure { Log.w(TAG, "Could not persist the ${s.id} key") }
        }
        return true
    }

    fun clear(id: String): Boolean {
        val s = spec(id) ?: return false
        if (appContext == null) return false
        synchronized(lock) {
            if (loaded && !storageAvailable) return false
            cache = cache - s.id
            if (!loaded) pending[s.id] = null
        }
        ioScope.launch {
            val store = storeReady.await() ?: return@launch
            runCatching {
                store.updateData { current -> current - s.id }
            }.onFailure { Log.w(TAG, "Could not remove the ${s.id} key") }
        }
        return true
    }

    /** "saved on this phone" or "none". No key is compiled into the app. */
    fun source(id: String): String = if (has(id)) "saved on this phone" else "none"

    private suspend fun loadInitial(app: Context) {
        var store: DataStore<Map<String, String>>? = null
        try {
            store = openStore(app)
            var disk = store.data.first()
            val legacy = readLegacyMigration(app, disk)
            if (legacy.migrated.isNotEmpty()) {
                disk = store.updateData { current -> current + legacy.migrated }
            }
            // Only remove legacy encrypted entries after the new store persisted.
            cleanupLegacy(app, legacy)
            synchronized(lock) {
                val merged = disk.toMutableMap()
                pending.forEach { (id, value) ->
                    if (value == null) merged.remove(id) else merged[id] = value
                }
                cache = merged.filterKeys { spec(it) != null }
                    .mapValues { it.value.trim() }
                    .filterValues { it.isNotEmpty() }
                pending.clear()
                storageAvailable = true
                loaded = true
            }
            storeReady.complete(store)
        } catch (t: Throwable) {
            synchronized(lock) {
                // Never fall back to plaintext; keep the app usable without persisted keys.
                storageAvailable = false
                loaded = true
            }
            storeReady.complete(null)
            Log.w(TAG, "Encrypted API key store unavailable")
        }
    }

    private fun readLegacyMigration(
        app: Context,
        existing: Map<String, String>
    ): LegacyMigration {
        val prefs: SharedPreferences = app.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
        val all = prefs.all
        if (all.isEmpty()) {
            return LegacyMigration(existing, emptyMap(), emptyList(), emptyList())
        }
        val legacyPayloads = mutableMapOf<String, String>()
        for (spec in ALL) {
            val value = all[spec.pref]
            if (value is String && value.isNotBlank()) legacyPayloads[spec.pref] = value
        }
        if (legacyPayloads.isEmpty()) {
            return LegacyMigration(existing, emptyMap(), emptyList(), emptyList())
        }
        return planLegacyMigration(existing, legacyPayloads) { alias, payload ->
            SecretBox.decrypt(alias, payload)
        }
    }

    private fun cleanupLegacy(app: Context, migration: LegacyMigration) {
        if (migration.prefsToRemove.isEmpty() && migration.aliasesToRemove.isEmpty()) return
        val prefs = app.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
        if (migration.prefsToRemove.isNotEmpty()) {
            val editor = prefs.edit()
            migration.prefsToRemove.forEach { editor.remove(it) }
            editor.commit()
        }
        migration.aliasesToRemove.forEach { SecretBox.deleteKey(it) }
    }

    private fun openStore(app: Context): DataStore<Map<String, String>> {
        AeadConfig.register()
        ensureMasterKey()
        val keysetHandle = AndroidKeysetManager.Builder()
            .withSharedPref(app, TINK_KEYSET_NAME, TINK_KEYSET_PREF)
            .withMasterKeyUri(MASTER_KEY_URI)
            .withKeyTemplate(AesGcmKeyManager.aes256GcmTemplate())
            .build()
            .keysetHandle
        val aead = keysetHandle.getPrimitive(Aead::class.java)
        val file = File(File(app.filesDir, "datastore"), DATASTORE_NAME)
        return DataStoreFactory.create(
            serializer = encryptedSerializer(aead),
            corruptionHandler = ReplaceFileCorruptionHandler { emptyMap() },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            produceFile = { file }
        )
    }

    /**
     * Tink's Android Keystore client creates AES-GCM keys without requiring user
     * authentication. Create it explicitly here so the no-lock requirement is
     * guaranteed even if Tink's default changes.
     */
    private fun ensureMasterKey() {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (keyStore.containsAlias(MASTER_KEY_ALIAS)) return
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            "AndroidKeyStore"
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                MASTER_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(false)
                .build()
        )
        generator.generateKey()
    }
}

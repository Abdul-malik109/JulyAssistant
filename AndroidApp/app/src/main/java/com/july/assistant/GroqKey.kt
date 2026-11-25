package com.july.assistant

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Holds the Groq API key.
 *
 * The key can either be typed into the app (stored AES-GCM-encrypted under a
 * non-exportable Android Keystore key) or compiled from `local.properties`
 * (`BuildConfig.GROQ_API_KEY`) for development. A stored key always wins, so a
 * shared APK can be made harmless by forgetting the key from the UI.
 */
object GroqKey {
    private const val TAG = "JulyGroqKey"
    private const val FILE = "july_secrets"
    private const val PREF = "groq_api_key"
    private const val ALIAS = "july_groq_key"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** Stored key first, then the development key compiled into the APK. */
    fun get(): String {
        val stored = stored()
        if (stored.isNotEmpty()) return stored
        return BuildConfig.GROQ_API_KEY
    }

    fun hasStored(): Boolean = stored().isNotEmpty()

    fun hasAny(): Boolean = get().isNotEmpty()

    fun save(value: String): Boolean {
        val ctx = appContext ?: return false
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return clear()
        return runCatching {
            val payload = encrypt(trimmed)
            ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
                .edit().putString(PREF, payload).commit()
        }.onFailure { Log.w(TAG, "Could not store the key", it) }.isSuccess
    }

    fun clear(): Boolean {
        val ctx = appContext ?: return false
        runCatching { keystore()?.deleteEntry(ALIAS) }
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().remove(PREF).commit()
    }

    /** "typed in July", "local.properties" or "none", for the UI. */
    fun source(): String = when {
        hasStored() -> "typed in July"
        BuildConfig.GROQ_API_KEY.isNotEmpty() -> "local.properties"
        else -> "none"
    }

    private fun stored(): String {
        val ctx = appContext ?: return ""
        val payload = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(PREF, "") ?: ""
        if (payload.isEmpty()) return ""
        return runCatching { decrypt(payload) }
            .onFailure { Log.w(TAG, "Stored key could not be read; ignoring it", it) }
            .getOrDefault("")
    }

    private fun keystore(): KeyStore? = runCatching {
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    }.getOrNull()

    private fun secretKey(): SecretKey {
        val ks = keystore() ?: error("Android Keystore unavailable")
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(false)
                .build()
        )
        return generator.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val packed = ByteArray(1 + iv.size + body.size)
        packed[0] = iv.size.toByte()
        iv.copyInto(packed, 1)
        body.copyInto(packed, 1 + iv.size)
        return Base64.encodeToString(packed, Base64.NO_WRAP)
    }

    private fun decrypt(payload: String): String {
        val packed = Base64.decode(payload, Base64.NO_WRAP)
        require(packed.isNotEmpty())
        val ivSize = packed[0].toInt() and 0xFF
        val iv = packed.copyOfRange(1, 1 + ivSize)
        val body = packed.copyOfRange(1 + ivSize, packed.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(body), Charsets.UTF_8)
    }
}

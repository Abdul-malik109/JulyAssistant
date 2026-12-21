package com.july.assistant

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import com.google.crypto.tink.subtle.AesGcmJce
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class ApiKeysTest {

    private val testKey = ByteArray(32) { (it + 7).toByte() }

    @Test
    fun jsonSerializerRoundTripsSortedPayload() {
        runBlocking {
            val out = ByteArrayOutputStream()
            ApiKeys.JsonSerializer.writeTo(mapOf("stt" to "sk-stt", "brain" to "sk-brain"), out)
            val text = out.toString(Charsets.UTF_8.name())
            assertTrue(text.contains("\"brain\""))
            assertTrue(text.contains("\"stt\""))
            val decoded = ApiKeys.JsonSerializer.readFrom(ByteArrayInputStream(out.toByteArray()))
            assertEquals(mapOf("brain" to "sk-brain", "stt" to "sk-stt"), decoded)
        }
    }

    @Test
    fun encryptedSerializerRoundTripsAndHidesPlaintext() {
        runBlocking {
            val serializer = ApiKeys.encryptedSerializer(AesGcmJce(testKey))
            val plaintext = mapOf(
                "brain" to "sk-secret-brain-key",
                "groq" to "gsk_secret_groq_key"
            )
            val out = ByteArrayOutputStream()
            serializer.writeTo(plaintext, out)
            val cipher = out.toByteArray()
            val cipherText = String(cipher, Charsets.ISO_8859_1)
            assertFalse(cipherText.contains("sk-secret-brain-key"))
            assertFalse(cipherText.contains("gsk_secret_groq_key"))

            val decoded = serializer.readFrom(ByteArrayInputStream(cipher))
            assertEquals(plaintext, decoded)

            val tampered = cipher.copyOf()
            tampered[tampered.lastIndex] = (tampered.last().toInt() xor 0x5A).toByte()
            assertThrows(CorruptionException::class.java) {
                runBlocking { serializer.readFrom(ByteArrayInputStream(tampered)) }
            }
        }
    }

    @Test
    fun dataStoreRoundTripsEncryptedMapAndRecoversFromCorruption() {
        runBlocking {
            val dir = File(System.getProperty("java.io.tmpdir"), "july-ak-${System.nanoTime()}")
            assertTrue(dir.mkdirs())
            val file = File(dir, "keys.json")
            val serializer = ApiKeys.encryptedSerializer(AesGcmJce(testKey))
            var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                fun open(scope: CoroutineScope): DataStore<Map<String, String>> =
                    DataStoreFactory.create(
                        serializer = serializer,
                        corruptionHandler = ReplaceFileCorruptionHandler { emptyMap() },
                        scope = scope,
                        produceFile = { file }
                    )

                var store = open(scope)
                store.updateData { it + ("brain" to "sk-encrypted-brain") }
                assertEquals("sk-encrypted-brain", store.data.first()["brain"])
                val onDisk = file.readBytes()
                assertFalse(String(onDisk, Charsets.ISO_8859_1).contains("sk-encrypted-brain"))
                scope.coroutineContext.job.cancelAndJoin()

                // Simulate ciphertext corruption; the handler must recover to defaults.
                file.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                store = open(scope)
                assertTrue(store.data.first().isEmpty())
            } finally {
                runCatching { scope.coroutineContext.job.cancelAndJoin() }
                runCatching { dir.deleteRecursively() }
            }
        }
    }

    @Test
    fun legacyMigrationPlanKeepsNewerValuesAndRemovesMigratedEntries() {
        val existing = mapOf("brain" to "new-brain")
        val legacy = mapOf(
            "brain_api_key" to "payload-brain",
            "stt_api_key" to "payload-stt",
            "groq_api_key" to "payload-corrupt"
        )
        val plan = ApiKeys.planLegacyMigration(existing, legacy) { alias, _ ->
            when {
                alias == "july_groq_key" -> error("bad ciphertext")
                alias == "july_brain_key" -> "old-brain"
                else -> "stt-secret"
            }
        }
        assertEquals(mapOf("brain" to "new-brain", "stt" to "stt-secret"), plan.merged)
        assertEquals(mapOf("stt" to "stt-secret"), plan.migrated)
        assertEquals(
            listOf("brain_api_key", "stt_api_key", "groq_api_key"),
            plan.prefsToRemove
        )
        assertEquals(
            listOf("july_brain_key", "july_stt_key", "july_groq_key"),
            plan.aliasesToRemove
        )
    }

    @Test
    fun legacyMigrationPlanIgnoresBlankAndFailedEntries() {
        val plan = ApiKeys.planLegacyMigration(
            emptyMap(),
            mapOf("brain_api_key" to "  ", "stt_api_key" to "bad")
        ) { _, _ -> error("cannot decrypt") }
        assertTrue(plan.merged.isEmpty())
        assertTrue(plan.migrated.isEmpty())
        assertEquals(listOf("stt_api_key"), plan.prefsToRemove)
        assertEquals(listOf("july_stt_key"), plan.aliasesToRemove)
    }

    @Test
    fun encryptedSerializerUsesDistinctAssociatedDataPerStore() {
        val aead = AesGcmJce(testKey)
        val other = androidx.datastore.tink.AeadSerializer(
            aead,
            ApiKeys.JsonSerializer,
            "different-associated-data".toByteArray()
        )
        val out = ByteArrayOutputStream()
        runBlocking { other.writeTo(mapOf("brain" to "sk-x"), out) }
        assertThrows(CorruptionException::class.java) {
            runBlocking {
                ApiKeys.encryptedSerializer(aead)
                    .readFrom(ByteArrayInputStream(out.toByteArray()))
            }
        }
    }

    @Test
    fun specListCoversAllSlots() {
        assertEquals(
            listOf("brain", "stt", "tts", "jev", "gemini", "groq"),
            ApiKeys.ALL.map { it.id }
        )
        assertEquals(6, ApiKeys.ALL.map { it.pref }.distinct().size)
        assertEquals(6, ApiKeys.ALL.map { it.alias }.distinct().size)
    }
}

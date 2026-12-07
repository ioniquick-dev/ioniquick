package com.bluedeck.data.repository

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okio.buffer
import okio.sink
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EncryptedPreferencesTest {
    @get:Rule val folder = TemporaryFolder()
    private val tokenKey = stringPreferencesKey("refresh_token")
    private val settingsKey = stringPreferencesKey("region")
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val serializer = EncryptedPreferencesSerializer { key }

    @Test fun roundTripEncryptsSecretsAndUsesFreshIv() = runBlocking {
        val prefs = preferencesOf(tokenKey to "fake-token-for-unit-test", settingsKey to "EU_HYUNDAI")
        val first = ByteArrayOutputStream().also { serializer.writeTo(prefs, it) }.toByteArray()
        val second = ByteArrayOutputStream().also { serializer.writeTo(prefs, it) }.toByteArray()
        assertFalse(first.contentEquals(second))
        assertFalse(first.toString(Charsets.ISO_8859_1).contains("fake-token-for-unit-test"))
        assertEquals(prefs, serializer.readFrom(ByteArrayInputStream(first)))
    }

    @Test fun rejectsTamperingWrongKeyAndPlaintext() = runBlocking {
        val bytes = ByteArrayOutputStream().also {
            serializer.writeTo(preferencesOf(tokenKey to "fake-secret"), it)
        }.toByteArray()
        val wrongKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val badPayloads = listOf(bytes.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() },
            byteArrayOf(), "plaintext".toByteArray(), bytes.copyOf(15))
        for (payload in badPayloads) {
            try {
                serializer.readFrom(ByteArrayInputStream(payload))
                fail("Unauthenticated data was accepted")
            } catch (_: CorruptionException) { }
        }
        try {
            EncryptedPreferencesSerializer { wrongKey }.readFrom(ByteArrayInputStream(bytes))
            fail("Wrong key was accepted")
        } catch (_: CorruptionException) { }
    }

    @Test fun migratesLegacySettingsAndDoesNotResurrectLoggedOutToken() = runBlocking {
        val legacy = folder.newFile("old.preferences_pb")
        val encrypted = File(folder.root, "encrypted.preferences")
        val legacyPrefs = preferencesOf(tokenKey to "fake-legacy-token", settingsKey to "EU_HYUNDAI")
        suspend fun writeLegacy() {
            legacy.sink().buffer().use { PreferencesSerializer.writeTo(legacyPrefs, it) }
        }
        writeLegacy()
        val job = SupervisorJob()
        val store = DataStoreFactory.create(serializer = serializer,
            migrations = listOf(LegacyPreferencesMigration(legacy)),
            scope = CoroutineScope(Dispatchers.IO + job), produceFile = { encrypted })
        assertEquals("fake-legacy-token", store.data.first()[tokenKey])
        assertEquals("EU_HYUNDAI", store.data.first()[settingsKey])
        assertFalse(legacy.exists())
        assertFalse(encrypted.readText(Charsets.ISO_8859_1).contains("fake-legacy-token"))
        store.edit { it.remove(tokenKey) }
        job.cancelAndJoin()

        // Simulate an old leftover file after cleanup failure or a stale restore.
        writeLegacy()
        val secondJob = SupervisorJob()
        val reopened = DataStoreFactory.create(serializer = serializer,
            migrations = listOf(LegacyPreferencesMigration(legacy)),
            scope = CoroutineScope(Dispatchers.IO + secondJob), produceFile = { encrypted })
        assertNull(reopened.data.first()[tokenKey])
        assertEquals("EU_HYUNDAI", reopened.data.first()[settingsKey])
        assertFalse(legacy.exists())
        secondJob.cancelAndJoin()
    }

    @Test fun failedEncryptionPreservesLegacyFileForRetry() = runBlocking {
        val legacy = folder.newFile("old.preferences_pb")
        val encrypted = File(folder.root, "encrypted.preferences")
        legacy.sink().buffer().use {
            PreferencesSerializer.writeTo(preferencesOf(tokenKey to "fake-legacy-token"), it)
        }
        val original = legacy.readBytes()
        val job = SupervisorJob()
        val store = DataStoreFactory.create(
            serializer = EncryptedPreferencesSerializer {
                throw java.security.GeneralSecurityException("Synthetic key failure")
            },
            migrations = listOf(LegacyPreferencesMigration(legacy)),
            scope = CoroutineScope(Dispatchers.IO + job), produceFile = { encrypted })
        try {
            store.data.first()
            fail("Migration succeeded without encryption")
        } catch (_: java.security.GeneralSecurityException) { }
        assertArrayEquals(original, legacy.readBytes())
        assertFalse(encrypted.exists())
        job.cancelAndJoin()
    }
}

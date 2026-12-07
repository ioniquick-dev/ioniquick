package com.bluedeck.data.repository

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.preferences.core.Preferences
import java.io.File
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** One DataStore per process, shared by the UI, widgets and background workers. */
internal object SecurePreferencesStore {
    private var instance: DataStore<Preferences>? = null

    @Synchronized
    fun get(context: Context): DataStore<Preferences> {
        instance?.let { return it }
        val directory = File(context.applicationContext.filesDir, "datastore")
        return DataStoreFactory.create(
            serializer = EncryptedPreferencesSerializer(::getOrCreateKey),
            migrations = listOf(LegacyPreferencesMigration(File(directory, "bluedeck_prefs.preferences_pb"))),
            produceFile = { File(directory, "bluedeck_prefs.encrypted") }
        ).also { instance = it }
    }

    @Synchronized
    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build())
        }.generateKey()
    }

    private const val KEY_ALIAS = "bluedeck_preferences_key_v1"
}

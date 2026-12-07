package com.bluedeck.data.repository

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.booleanPreferencesKey
import java.io.File
import java.io.IOException
import okio.buffer
import okio.source

/** DataStore calls cleanUp only after the encrypted replacement is durably written. */
internal class LegacyPreferencesMigration(private val legacyFile: File) : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        currentData[MIGRATED] != true || legacyFile.exists()

    override suspend fun migrate(currentData: Preferences): Preferences {
        // A previous cleanup failure must not restore stale tokens over current data.
        if (currentData[MIGRATED] == true) return currentData
        val source = if (legacyFile.exists()) {
            legacyFile.source().buffer().use { PreferencesSerializer.readFrom(it) }
        } else currentData
        return source.toMutablePreferences().apply { this[MIGRATED] = true }.toPreferences()
    }

    override suspend fun cleanUp() {
        if (legacyFile.exists() && !legacyFile.delete()) {
            throw IOException("Could not remove legacy preferences after encryption")
        }
    }

    private companion object {
        val MIGRATED = booleanPreferencesKey("encrypted_store_migrated_v1")
    }
}

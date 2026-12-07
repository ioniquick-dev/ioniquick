package com.bluedeck.data.repository

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.Serializer
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.emptyPreferences
import java.io.InputStream
import java.io.OutputStream
import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import okio.Buffer

/** Authenticated encryption of the entire preferences file, including tokens and PINs. */
internal class EncryptedPreferencesSerializer(
    private val keyProvider: () -> SecretKey
) : Serializer<Preferences> {
    override val defaultValue: Preferences = emptyPreferences()

    override suspend fun readFrom(input: InputStream): Preferences {
        val bytes = input.readBytes()
        if (bytes.size < HEADER.size + IV_SIZE + TAG_SIZE ||
            !bytes.copyOfRange(0, HEADER.size).contentEquals(HEADER)) {
            throw CorruptionException("Invalid encrypted preferences format")
        }
        val plain = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(
                TAG_SIZE * 8, bytes.copyOfRange(HEADER.size, HEADER.size + IV_SIZE)
            ))
            cipher.updateAAD(HEADER)
            cipher.doFinal(bytes, HEADER.size + IV_SIZE, bytes.size - HEADER.size - IV_SIZE)
        } catch (e: GeneralSecurityException) {
            // Never silently downgrade to plaintext or replace unreadable credentials.
            throw CorruptionException("Cannot authenticate encrypted preferences", e)
        }
        return try {
            PreferencesSerializer.readFrom(Buffer().write(plain))
        } finally {
            plain.fill(0)
        }
    }

    override suspend fun writeTo(t: Preferences, output: OutputStream) {
        val buffer = Buffer()
        PreferencesSerializer.writeTo(t, buffer)
        val plain = buffer.readByteArray()
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, keyProvider())
            check(cipher.iv.size == IV_SIZE)
            cipher.updateAAD(HEADER)
            val encrypted = cipher.doFinal(plain)
            output.write(HEADER)
            output.write(cipher.iv)
            output.write(encrypted)
        } finally {
            plain.fill(0)
        }
    }

    private companion object {
        val HEADER = "BDPREF01".toByteArray(Charsets.US_ASCII)
        const val IV_SIZE = 12
        const val TAG_SIZE = 16
    }
}

/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.provider.typetube

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Stores the TypeTube BYOK key as AES-256-GCM ciphertext in Android's no-backup
 * private directory. The non-exportable AES key is held by AndroidKeyStore.
 */
@Singleton
class AndroidKeystoreTypeTubeCredentialStore @Inject constructor(
    @ApplicationContext private val context: Context,
) : TypeTubeCredentialStore {

    private val lock = Mutex()
    private val credentialFile: File
        get() = File(File(context.noBackupFilesDir, DIRECTORY_NAME), CREDENTIAL_FILE_NAME)

    override fun hasCredentialHint(): Boolean {
        val file = credentialFile
        return (file.isFile && file.length() > 0L) || File(file.path + ".bak").isFile
    }

    override suspend fun activeCredential(): TypeTubeCredential? = withContext(Dispatchers.IO) {
        lock.withLock {
            val file = credentialFile
            if (!file.isFile && !File(file.path + ".bak").isFile) return@withLock null
            val atomicFile = AtomicFile(file)
            val encrypted = runCatching {
                atomicFile.openRead().use { input ->
                    val output = java.io.ByteArrayOutputStream(MIN_ENVELOPE_BYTES.toInt())
                    val buffer = ByteArray(512)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (output.size() + count > MAX_ENVELOPE_BYTES) {
                            throw IllegalStateException("Saved TypeTube credential envelope is invalid.")
                        }
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray().also { bytes ->
                        if (bytes.size.toLong() !in MIN_ENVELOPE_BYTES..MAX_ENVELOPE_BYTES) {
                            throw IllegalStateException("Saved TypeTube credential envelope is invalid.")
                        }
                    }
                }
            }.getOrElse { throw IllegalStateException("Saved TypeTube credential could not be read.") }
            val cleartext = try {
                TypeTubeCredentialCipher.decrypt(encrypted, getOrCreateKeystoreKey())
            } catch (_: Exception) {
                throw IllegalStateException("Saved TypeTube credential is unavailable. Replace it in Settings.")
            }
            TypeTubeCredential.ByokApiKey.create(cleartext)
        }
    }

    override suspend fun saveByokApiKey(raw: String) {
        val credential = TypeTubeCredential.ByokApiKey.create(raw)
        withContext(Dispatchers.IO) {
            lock.withLock {
                val file = credentialFile
                val parent = file.parentFile ?: throw IllegalStateException("Secure credential storage is unavailable.")
                if (!parent.isDirectory && !parent.mkdirs()) {
                    throw IllegalStateException("Secure credential storage is unavailable.")
                }
                val encrypted = TypeTubeCredentialCipher.encrypt(
                    plaintext = credential.secretForRedaction(),
                    key = getOrCreateKeystoreKey(),
                )
                val atomic = AtomicFile(file)
                var stream: FileOutputStream? = null
                try {
                    stream = atomic.startWrite()
                    stream.write(encrypted)
                    stream.fd.sync()
                    atomic.finishWrite(stream)
                } catch (_: Exception) {
                    stream?.let(atomic::failWrite)
                    throw IllegalStateException("TypeTube credential could not be saved securely.")
                }
            }
        }
    }

    override suspend fun removeCredential() = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                val file = credentialFile
                AtomicFile(file).delete()
                if (file.exists() || File(file.path + ".bak").exists()) {
                    throw IllegalStateException("Encrypted TypeTube credential still exists after removal.")
                }
                keyStore().deleteEntry(KEY_ALIAS)
            } catch (_: Exception) {
                throw IllegalStateException("Saved TypeTube credential could not be removed securely.")
            }
        }
    }

    private fun getOrCreateKeystoreKey(): SecretKey {
        val store = keyStore()
        val existing = store.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "dev.renomerx.fsx.typetube.credentials.v1"
        const val DIRECTORY_NAME = "typetube"
        const val CREDENTIAL_FILE_NAME = "credential.aesgcm.v1"
        const val MIN_ENVELOPE_BYTES = 34L
        const val MAX_ENVELOPE_BYTES = TypeTubeCredentialRules.MAX_CREDENTIAL_CHARS * 4L + 128L
    }
}

/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.provider.typetube

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Pure JCA envelope, kept independently testable from AndroidKeyStore. */
internal object TypeTubeCredentialCipher {
    private val MAGIC = byteArrayOf(0x46, 0x53, 0x58, 0x54) // "FSXT"
    private const val VERSION: Byte = 1
    private const val IV_SIZE = 12
    private const val TAG_BITS = 128

    fun encrypt(
        plaintext: String,
        key: SecretKey,
    ): ByteArray {
        require(plaintext.isNotBlank() && plaintext.length <= TypeTubeCredentialRules.MAX_CREDENTIAL_CHARS)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        // Let AndroidKeyStore generate a fresh randomized nonce for each encryption.
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv ?: throw IllegalStateException("Keystore did not return an AES-GCM nonce.")
        require(iv.size == IV_SIZE) { "Unexpected AES-GCM nonce size." }
        cipher.updateAAD(aad())
        val encrypted = cipher.doFinal(plaintext.toByteArray(StandardCharsets.UTF_8))
        return ByteBuffer.allocate(MAGIC.size + 1 + 1 + iv.size + encrypted.size)
            .put(MAGIC)
            .put(VERSION)
            .put(iv.size.toByte())
            .put(iv)
            .put(encrypted)
            .array()
    }

    fun decrypt(encoded: ByteArray, key: SecretKey): String {
        val minimumSize = MAGIC.size + 1 + 1 + IV_SIZE + 16
        require(encoded.size in minimumSize..MAX_ENVELOPE_BYTES) { "Invalid encrypted credential envelope." }
        val input = ByteBuffer.wrap(encoded)
        val magic = ByteArray(MAGIC.size).also { input.get(it) }
        require(magic.contentEquals(MAGIC)) { "Invalid encrypted credential envelope." }
        require(input.get() == VERSION) { "Unsupported encrypted credential version." }
        val ivSize = input.get().toInt() and 0xFF
        require(ivSize == IV_SIZE && input.remaining() > ivSize) { "Invalid encrypted credential envelope." }
        val iv = ByteArray(ivSize).also { input.get(it) }
        val ciphertext = ByteArray(input.remaining()).also { ciphertextBytes -> input.get(ciphertextBytes) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(aad())
        val cleartext = cipher.doFinal(ciphertext)
        val decoded = try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(cleartext))
                .toString()
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("Encrypted credential is unreadable.")
        }
        require(TypeTubeCredentialRules.normalizeApiKey(decoded) != null) {
            "Encrypted credential is invalid."
        }
        return decoded
    }

    private fun aad(): ByteArray = MAGIC + VERSION

    private const val MAX_ENVELOPE_BYTES = TypeTubeCredentialRules.MAX_CREDENTIAL_CHARS * 4 + 128
}

/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.provider.typetube

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import javax.crypto.KeyGenerator

class TypeTubeCredentialSecurityTest {
    @Test
    fun `credential normalizer trims but does not assume vendor key shape`() {
        assertThat(TypeTubeCredentialRules.normalizeApiKey("  abc_123-X  ")).isEqualTo("abc_123-X")
        assertThat(TypeTubeCredentialRules.normalizeApiKey("密钥-01")).isEqualTo("密钥-01")
        assertThat(TypeTubeCredentialRules.normalizeApiKey(" \t ")).isNull()
        assertThat(TypeTubeCredentialRules.normalizeApiKey("key\nvalue")).isNull()
        assertThat(TypeTubeCredentialRules.normalizeApiKey("x".repeat(4_097))).isNull()
    }

    @Test
    fun `credential string representation and diagnostics redact all key-bearing forms`() {
        val credential = TypeTubeCredential.ByokApiKey.create("secret-value-123")
        assertThat(credential.toString()).doesNotContain("secret-value-123")
        val redacted = TypeTubeRedactor.redact(
            "x-api-key: secret-value-123 Authorization: Bearer secret-value-123 " +
                "url=https://cdn.example/audio?sig=secret-value-123",
            credential,
        )
        assertThat(redacted).doesNotContain("secret-value-123")
        assertThat(redacted).doesNotContain("cdn.example")
        assertThat(redacted).contains("<redacted>")
        assertThat(redacted).contains("<remote-url>")
    }

    @Test
    fun `AES GCM envelope decrypts and fresh encryption uses a fresh nonce`() {
        val keyGenerator = KeyGenerator.getInstance("AES").apply { init(256) }
        val key = keyGenerator.generateKey()
        val cleartext = "not-committed-user-key"
        val first = TypeTubeCredentialCipher.encrypt(cleartext, key)
        val second = TypeTubeCredentialCipher.encrypt(cleartext, key)
        assertThat(TypeTubeCredentialCipher.decrypt(first, key)).isEqualTo(cleartext)
        assertThat(TypeTubeCredentialCipher.decrypt(second, key)).isEqualTo(cleartext)
        assertThat(first.copyOfRange(6, 18).contentEquals(second.copyOfRange(6, 18))).isFalse()
    }

    @Test
    fun `AES GCM rejects tampering wrong key and malformed envelopes`() {
        val generator = KeyGenerator.getInstance("AES").apply { init(256) }
        val key = generator.generateKey()
        val otherKey = generator.generateKey()
        val envelope = TypeTubeCredentialCipher.encrypt("BYOK-test-value", key)

        val tampered = envelope.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 0x01).toByte() }
        assertThrows(Exception::class.java) { TypeTubeCredentialCipher.decrypt(tampered, key) }
        assertThrows(Exception::class.java) { TypeTubeCredentialCipher.decrypt(envelope, otherKey) }
        assertThrows(Exception::class.java) { TypeTubeCredentialCipher.decrypt(byteArrayOf(1, 2, 3), key) }
    }
}

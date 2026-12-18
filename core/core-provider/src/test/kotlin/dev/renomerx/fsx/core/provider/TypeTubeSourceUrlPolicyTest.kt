/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.provider

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class TypeTubeSourceUrlPolicyTest {
    @Test
    fun `accepts HTTPS public DNS and global IP hosts`() {
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://cdn.example.com/audio?sig=abc"))
            .isEqualTo("https://cdn.example.com/audio?sig=abc")
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://cdn.example.com:443/audio"))
            .isNotNull()
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://8.8.8.8/audio"))
            .isNotNull()
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://[2606:4700:4700::1111]/audio"))
            .isNotNull()
    }

    @Test
    fun `rejects local private reserved and noncanonical address hosts`() {
        listOf(
            "http://cdn.example.com/audio",
            "https://user:password@cdn.example.com/audio",
            "https://localhost/audio",
            "https://speaker.local/audio",
            "https://router.internal/audio",
            "https://127.0.0.1/audio",
            "https://10.0.0.1/audio",
            "https://172.16.0.1/audio",
            "https://192.168.1.1/audio",
            "https://100.64.0.1/audio",
            "https://169.254.1.1/audio",
            "https://198.18.0.1/audio",
            "https://224.0.0.1/audio",
            "https://0.1.2.3/audio",
            "https://2130706433/audio",
            "https://0x7f000001/audio",
            "https://[::1]/audio",
            "https://[fc00::1]/audio",
            "https://[fe80::1]/audio",
            "https://[2001:db8::1]/audio",
            "https://[2001:1::1]/audio",
            "https://[2002::1]/audio",
            "https://[3fff::1]/audio",
            "https://[2606:4700:4700::1111%251]/audio",
            "https://cdn.example.com:8443/audio",
            "https://router/audio",
        ).forEach { url ->
            assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic(url)).isNull()
        }
    }

    @Test
    fun `rejects control characters and oversized URLs`() {
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://cdn.example.com/audio\n"))
            .isNull()
        assertThat(TypeTubeSourceUrlPolicy.validateHttpsPublic("https://cdn.example.com/${"a".repeat(8_200)}"))
            .isNull()
    }
}

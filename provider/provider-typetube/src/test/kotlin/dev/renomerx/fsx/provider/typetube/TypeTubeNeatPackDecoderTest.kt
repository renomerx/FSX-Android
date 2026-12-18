/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.provider.typetube

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.GZIPOutputStream

class TypeTubeNeatPackDecoderTest {
    @Test
    fun `published NeatPack tags decode into validated JSON objects`() {
        val packed = packObject(
            "id" to "neat-track",
            "title" to "दिल से",
            "platform" to "YouTube Music",
            "audioStreams" to emptyList<Any?>(),
        )
        val decoded = TypeTubeNeatPackDecoder.decode(packed)!!
        val item = TypeTubeJsonContract.music(decoded) as TypeTubeApiResult.Success<TypeTubeMusicItem>
        assertThat(item.value.id).isEqualTo("neat-track")
        assertThat(item.value.title).isEqualTo("दिल से")
        assertThat(item.value.audioStreams).isEmpty()
    }

    @Test
    fun `gzip wrapped NeatPack is bounded and decoded`() {
        val packed = packObject("tier" to "standard", "status" to "active", "plan" to "free")
        val gzip = ByteArrayOutputStream().also { output ->
            GZIPOutputStream(output).use { it.write(packed) }
        }.toByteArray()
        val decoded = TypeTubeNeatPackDecoder.decode(gzip)
        assertThat(decoded?.get("tier").toString()).contains("standard")
    }

    @Test
    fun `malformed marker length nesting and trailing bytes are rejected`() {
        assertThat(TypeTubeNeatPackDecoder.decode(byteArrayOf(1, 2, 3))).isNull()
        val truncated = byteArrayOf(0xDA.toByte(), 0x20, 0, 0, 0, 9, 'x'.code.toByte())
        assertThat(TypeTubeNeatPackDecoder.decode(truncated)).isNull()
        val trailing = packObject("id" to "x") + byteArrayOf(0)
        assertThat(TypeTubeNeatPackDecoder.decode(trailing)).isNull()
    }

    private fun packObject(vararg entries: Pair<String, Any?>): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeByte(0xDA)
            writeObject(output, linkedMapOf(*entries))
        }
        return bytes.toByteArray()
    }

    private fun writeObject(output: DataOutputStream, value: Map<String, Any?>) {
        output.writeByte(0x50)
        output.writeInt(value.size)
        value.forEach { (key, item) ->
            val keyBytes = key.toByteArray(Charsets.UTF_8)
            output.writeInt(keyBytes.size)
            output.write(keyBytes)
            writeValue(output, item)
        }
    }

    private fun writeValue(output: DataOutputStream, value: Any?) {
        when (value) {
            null -> output.writeByte(0x00)
            is String -> writeString(output, value)
            is List<*> -> {
                output.writeByte(0x40)
                output.writeInt(value.size)
                value.forEach { writeValue(output, it) }
            }
            else -> error("Test fixture type not supported")
        }
    }

    private fun writeString(output: DataOutputStream, value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        output.writeByte(0x20)
        output.writeInt(bytes.size)
        output.write(bytes)
    }
}

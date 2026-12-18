/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.provider.typetube

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPInputStream

/** Bounded parser for the TypeScript SDK's published NeatPack REST envelope encoding. */
internal object TypeTubeNeatPackDecoder {
    private const val MARKER = 0xDA
    private const val TAG_NULL = 0x00
    private const val TAG_FALSE = 0x01
    private const val TAG_TRUE = 0x02
    private const val TAG_INT32 = 0x10
    private const val TAG_INT64 = 0x11
    private const val TAG_FLOAT64 = 0x12
    private const val TAG_STRING = 0x20
    private const val TAG_BINARY = 0x30
    private const val TAG_ARRAY = 0x40
    private const val TAG_OBJECT = 0x50
    private const val MAX_DEPTH = 64
    private const val MAX_ENTRIES = 50_000
    private const val MAX_STRING_BYTES = 1_048_576
    private const val MAX_DECOMPRESSED_BYTES = 1_048_576

    fun decode(input: ByteArray): JsonObject? = runCatching {
        val bytes = maybeGunzip(input)
        require(bytes.size >= 2 && (bytes[0].toInt() and 0xFF) == MARKER)
        val reader = Reader(bytes)
        reader.readUnsignedByte()
        val value = reader.readValue(depth = 0)
        require(reader.remaining() == 0)
        toJson(value) as? JsonObject
    }.getOrNull()

    private fun maybeGunzip(input: ByteArray): ByteArray {
        if (input.size < 2 || input[0] != 0x1F.toByte() || input[1] != 0x8B.toByte()) return input
        val output = ByteArrayOutputStream()
        GZIPInputStream(ByteArrayInputStream(input)).use { gzip ->
            val buffer = ByteArray(8 * 1024)
            while (true) {
                val read = gzip.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                if (output.size() + read > MAX_DECOMPRESSED_BYTES) throw IOException("NeatPack payload too large")
                output.write(buffer, 0, read)
            }
        }
        return output.toByteArray()
    }

    private fun toJson(value: Any?): JsonElement? = when (value) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(value)
        is Int -> JsonPrimitive(value)
        is Long -> JsonPrimitive(value)
        is Double -> value.takeIf { it.isFinite() }?.let(::JsonPrimitive)
        is String -> JsonPrimitive(value)
        is List<*> -> value.map { toJson(it) ?: return null }.let(::JsonArray)
        is Map<*, *> -> {
            val entries = LinkedHashMap<String, JsonElement>()
            value.forEach { (key, item) ->
                val stringKey = key as? String ?: return null
                val jsonValue = toJson(item) ?: return null
                entries[stringKey] = jsonValue
            }
            JsonObject(entries)
        }
        else -> null
    }

    private class Reader(private val bytes: ByteArray) {
        private val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        private var totalEntries = 0

        fun remaining(): Int = buffer.remaining()
        fun readUnsignedByte(): Int = read(1) { buffer.get().toInt() and 0xFF }
        private fun readInt(): Int = read(Int.SIZE_BYTES) { buffer.int }
        private fun readLong(): Long = read(Long.SIZE_BYTES) { buffer.long }
        private fun readDouble(): Double = read(Double.SIZE_BYTES) { buffer.double }

        fun readValue(depth: Int): Any? {
            require(depth <= MAX_DEPTH) { "NeatPack nesting limit exceeded." }
            val tag = readUnsignedByte()
            return when (tag) {
                TAG_NULL -> null
                TAG_FALSE -> false
                TAG_TRUE -> true
                TAG_INT32 -> readInt()
                TAG_INT64 -> readLong()
                TAG_FLOAT64 -> readDouble().also { require(it.isFinite()) }
                TAG_STRING -> readString(readLength())
                TAG_BINARY -> throw IllegalArgumentException("Binary NeatPack values are not valid for this JSON REST contract.")
                TAG_ARRAY -> {
                    val count = readLength()
                    addEntries(count)
                    List(count) { readValue(depth + 1) }
                }
                TAG_OBJECT -> {
                    val count = readLength()
                    addEntries(count)
                    val result = LinkedHashMap<String, Any?>(count)
                    repeat(count) {
                        val key = readString(readLength())
                        require(!result.containsKey(key)) { "Duplicate NeatPack object key." }
                        result[key] = readValue(depth + 1)
                    }
                    result
                }
                else -> throw IllegalArgumentException("Unknown NeatPack value tag.")
            }
        }

        private fun readLength(): Int = readInt().also { length ->
            require(length in 0..MAX_STRING_BYTES) { "NeatPack length out of bounds." }
        }

        private fun readString(length: Int): String {
            require(length <= buffer.remaining()) { "Truncated NeatPack string." }
            val data = ByteArray(length)
            buffer.get(data)
            return StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(data))
                .toString()
        }

        private fun addEntries(count: Int) {
            totalEntries += count
            require(totalEntries <= MAX_ENTRIES) { "NeatPack entry limit exceeded." }
        }

        private inline fun <T> read(requiredBytes: Int, block: () -> T): T {
            require(requiredBytes >= 0 && buffer.remaining() >= requiredBytes) { "Truncated NeatPack value." }
            return block()
        }
    }
}

/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package dev.renomerx.fsx.core.common.extensions

import java.text.Normalizer

/**
 * Normalize a string for accent-insensitive, case-insensitive search.
 * Strips diacritics, converts to lowercase, and removes extra whitespace.
 *
 * This replaces the Fuse.js behavior from the original FSX web app with
 * a native Kotlin approach suitable for large music libraries.
 */
fun String.normalizeForSearch(): String {
    return Normalizer.normalize(this, Normalizer.Form.NFC)
        .let { text ->
            // Strip only Latin combining diacritics while preserving Indic/Arabic/CJK scripts intact
            val sb = StringBuilder(text.length)
            for (ch in text) {
                if (ch in '\u00C0'..'\u024F' || ch in '\u1E00'..'\u1EFF') {
                    val decomposed = Normalizer.normalize(ch.toString(), Normalizer.Form.NFD)
                    for (d in decomposed) {
                        if (Character.getType(d) != Character.NON_SPACING_MARK.toInt()) sb.append(d)
                    }
                } else {
                    sb.append(ch)
                }
            }
            sb.toString()
        }
        .lowercase()
        .trim()
        .replace(Regex("\\s+"), " ")
}

/**
 * Redact query parameters or credentials before writing URLs to diagnostic logs.
 */
fun String.redactUrlForLogs(): String {
    val trimmed = trim()
    val noUserInfo = trimmed.replace(Regex("^(https?://)[^/@]+@"), "$1***@")
    val qIdx = noUserInfo.indexOf('?')
    return if (qIdx >= 0) "${noUserInfo.substring(0, qIdx)}?***" else noUserInfo
}

/**
 * Generate a sort-friendly title by stripping leading articles.
 */
fun String.toSortTitle(): String {
    val articles = listOf("the ", "a ", "an ", "el ", "la ", "le ", "les ", "das ", "der ", "die ")
    val lower = this.lowercase().trim()
    for (article in articles) {
        if (lower.startsWith(article)) {
            return this.substring(article.length).trim()
        }
    }
    return this.trim()
}

/**
 * Safely parse a multi-value tag field (e.g., multiple artists separated
 * by /, ;, or other delimiters).
 */
fun String.parseMultiValue(): List<String> {
    return this.split(Regex("[/;,&]"))
        .map { it.trim() }
        .filter { it.isNotBlank() }
}

/**
 * Format duration in milliseconds to a human-readable string (m:ss or h:mm:ss).
 */
fun Long.formatDuration(): String {
    val totalSeconds = this / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60

    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, seconds)
    } else {
        "%d:%02d".format(minutes, seconds)
    }
}

/**
 * Format file size in bytes to human-readable string.
 */
fun Long.formatFileSize(): String {
    if (this < 1024) return "$this B"
    val kb = this / 1024.0
    if (kb < 1024) return "%.1f KB".format(kb)
    val mb = kb / 1024.0
    if (mb < 1024) return "%.1f MB".format(mb)
    val gb = mb / 1024.0
    return "%.2f GB".format(gb)
}
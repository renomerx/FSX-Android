/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.extractor

import com.google.common.truth.Truth.assertThat
import dev.renomerx.fsx.core.provider.ComponentCheckStatus
import dev.renomerx.fsx.core.provider.DiagnosticCheckResult
import dev.renomerx.fsx.core.provider.DiagnosticComponent
import dev.renomerx.fsx.core.provider.RuntimeHealthState
import dev.renomerx.fsx.core.provider.RuntimeInitState
import org.junit.jupiter.api.Test

class ExtractionRuntimeHealthTest {

    private fun check(comp: DiagnosticComponent, status: ComponentCheckStatus, msg: String = comp.name) =
        DiagnosticCheckResult(component = comp, label = comp.name, status = status, summary = msg)

    @Test
    fun `uninspected core binaries report INITIALIZED rather than OPERATIONAL`() {
        val checks = listOf(
            check(DiagnosticComponent.PYTHON_EXECUTION, ComponentCheckStatus.PASSED),
            check(DiagnosticComponent.YTDLP_EXECUTION, ComponentCheckStatus.PASSED),
            check(DiagnosticComponent.STRUCTURED_OUTPUT_PARSING, ComponentCheckStatus.PASSED),
            check(DiagnosticComponent.FFMPEG_PROCESSING, ComponentCheckStatus.PASSED),
            check(DiagnosticComponent.DETAILED_MEDIA_INSPECTION, ComponentCheckStatus.NOT_CHECKED),
            check(DiagnosticComponent.AUTHORIZED_AUDIO_ACQUISITION, ComponentCheckStatus.NOT_CHECKED),
            check(DiagnosticComponent.MEDIA3_PLAYBACK, ComponentCheckStatus.NOT_CHECKED),
        )
        val (initState, healthState, summary) = ExtractionRuntimeManager.synthesizeHealth(checks, "2026.12.12", "7.1.1")
        assertThat(initState).isEqualTo(RuntimeInitState.INITIALIZED)
        assertThat(healthState).isEqualTo(RuntimeHealthState.INITIALIZED)
        assertThat(summary).contains("run Full E2E Test")
    }

    @Test
    fun `live detailed inspection promotes INITIALIZED to OPERATIONAL`() {
        val checks = listOf(
            check(DiagnosticComponent.PYTHON_EXECUTION, ComponentCheckStatus.PASSED),
            check(DiagnosticComponent.YTDLP_EXECUTION, ComponentCheckStatus.PASSED),
            check(DiagnosticComponent.STRUCTURED_OUTPUT_PARSING, ComponentCheckStatus.PASSED),
            check(DiagnosticComponent.FFMPEG_PROCESSING, ComponentCheckStatus.PASSED),
            check(DiagnosticComponent.DETAILED_MEDIA_INSPECTION, ComponentCheckStatus.PASSED),
            check(DiagnosticComponent.AUTHORIZED_AUDIO_ACQUISITION, ComponentCheckStatus.NOT_CHECKED),
            check(DiagnosticComponent.MEDIA3_PLAYBACK, ComponentCheckStatus.NOT_CHECKED),
        )
        val (initState, healthState, summary) = ExtractionRuntimeManager.synthesizeHealth(checks, "2026.12.12", "7.1.1")
        assertThat(initState).isEqualTo(RuntimeInitState.READY)
        assertThat(healthState).isEqualTo(RuntimeHealthState.OPERATIONAL)
        assertThat(summary).contains("live media inspection")
    }

    @Test
    fun `core binary failure yields FAILED while non-core failure yields DEGRADED`() {
        val coreFailChecks = listOf(
            check(DiagnosticComponent.PYTHON_EXECUTION, ComponentCheckStatus.PASSED),
            check(DiagnosticComponent.YTDLP_EXECUTION, ComponentCheckStatus.FAILED, "yt-dlp missing"),
            check(DiagnosticComponent.STRUCTURED_OUTPUT_PARSING, ComponentCheckStatus.PASSED),
        )
        val (failInit, failHealth, _) = ExtractionRuntimeManager.synthesizeHealth(coreFailChecks, null, null)
        assertThat(failInit).isEqualTo(RuntimeInitState.FAILED)
        assertThat(failHealth).isEqualTo(RuntimeHealthState.FAILED)

        val degradedChecks = listOf(
            check(DiagnosticComponent.PYTHON_EXECUTION, ComponentCheckStatus.PASSED),
            check(DiagnosticComponent.YTDLP_EXECUTION, ComponentCheckStatus.PASSED),
            check(DiagnosticComponent.STRUCTURED_OUTPUT_PARSING, ComponentCheckStatus.PASSED),
            check(DiagnosticComponent.FFMPEG_PROCESSING, ComponentCheckStatus.DEGRADED, "FFmpeg missing"),
        )
        val (degInit, degHealth, _) = ExtractionRuntimeManager.synthesizeHealth(degradedChecks, "2026.12.12", null)
        assertThat(degInit).isEqualTo(RuntimeInitState.DEGRADED)
        assertThat(degHealth).isEqualTo(RuntimeHealthState.DEGRADED)
    }
}

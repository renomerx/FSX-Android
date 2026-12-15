# Phase 1A.5 reliability handover (work in progress)

**Status: NOT COMPLETE — device/E2E gate remains blocked.** This change is a bounded reliability fix, not evidence that online playback or acquisition now works end to end.

## Baseline and scope

- Working branch: `arena/9bab2e7c-fsx-android`.
- Checked out baseline / reported latest `develop/phase-1a-music-acquisition`: `f68de2d46ddb548b34a4fe9ed234c6b71a9808e0` (`phase-1a.4`). A fetch of that branch resolved to the same commit. The checkout has a shallow/grafted history; no earlier screenshots, installed APK, or device diagnostic exports were present in the workspace.
- No dependency was changed. The existing youtubedl-android 0.18.1 library/FFmpeg artifacts and `ManagedSubprocessRunner` execution path are retained; no runtime-wrapper equivalence test was possible in this environment.

## Root cause from code inspection

`ManagedSubprocessRunner` previously treated absence of stdout/stderr as process inactivity for every operation. Its 250 ms watchdog killed a process when both `elapsed >= coldStartupGraceMs` and `idle >= inactivityTimeoutMs`. `idle` was measured from process start (or the last emitted output), so those conditions are not additive. For the reported URL inspection configuration, cold runs used 20 s grace and 20 s inactivity; warm runs used 9 s grace and 20 s inactivity. In both cases a quiet extractor could be killed at approximately 20 s, even when Python/yt-dlp was still resolving the URL, waiting for a network response, loading the JS runtime, or preparing a JSON response. The process's `--socket-timeout 12` and 30–45 s overall deadline were separate bounds, but the earlier generic inactivity watchdog won. This matches the reported `inactivity_20000ms` failure mechanism. No live device traces were available to independently establish that every reported failure had this sole cause.

## Changes made

- Added explicit subprocess inactivity policies. Search, URL inspection, stream resolution, and the live metadata probe now rely on their configured network socket timeout and hard overall deadline rather than requiring output callbacks during quiet work.
- Downloads use parsed yt-dlp transfer-progress lines as their inactivity heartbeat; incidental output is no longer treated as byte progress. FFmpeg uses changes in its designated output file as processing progress and retains a hard deadline.
- The watchdog now observes natural process exit before applying timeouts. Output readers are joined before completed JSON can be consumed, use the same absolute execution deadline, and report typed output-limit/read failures plus EOF completeness in telemetry.
- Diagnostic statuses no longer assert a successful full authorized acquisition from writable staging/TLS plus a candidate search, nor successful playback from a cache directory. FFmpeg version/encoder enumeration is reported as degraded pending an actual conversion/verification test. End-to-end capabilities that were not exercised remain `NOT_CHECKED`.
- Added deterministic runner tests for quiet-but-bounded inspections, a stalled process's existing hard timeout case, output truncation, slow stream draining, process-exit/watchdog ordering, cancellation cleanup, and independent operation keys.

## Arena hotfix triage (in progress; not a device root-cause finding)

The current working branch is `arena/9bab2e7c-fsx-android`. The latest complete CI-verified revision, including the updated handover, is `12e1f63b2f9883c8e7fab0c6a2a1c20fbd323e38`. The checked-out Phase 1A.4 baseline and current `develop/phase-1a-music-acquisition` remain `f68de2d46ddb548b34a4fe9ed234c6b71a9808e0`. The reported physical-device DNS/timeout symptoms are accepted as regression evidence, but no screenshot or exported device diagnostics were attached to this workspace/message, so the failing host and network conditions cannot be verified here. The follow-on hotfix commits are `0e5db20`, `a60e484`, `8d7cf5f`, `ad1f32b`, `ae7669f`, `a1b75fd`, and `13ff313`.

Code-level findings (these establish failure handling/configuration gaps, not the cause of the device's DNS outage):

- The reported Python error `[Errno 7] No address associated with hostname` was not matched by the old classifier. It fell through to `EXTRACTION_FAILED`; consequently the existing one-retry path for `INSPECT_URL`/`RESOLVE_STREAM` did not retry it. `SEARCH` had no transient retry wrapper at all. Added explicit DNS/transient-connection classification, a bounded single retry with jitter for only those typed transient failures, and extended it to search. Queue saturation, overall timeouts, TLS validation, authorization, and unsupported media are not retried.
- Added sanitized requested/failing-host fields and a coarse failure-time Android network snapshot (active/validated state, transport, Private DNS active flag where supported, DNS-server count, and proxy presence only). It deliberately omits DNS addresses, URLs, secrets, and proxy values. The snapshot is not a DNS-duration measurement; if yt-dlp emits no failing URL, diagnostics say `failingHost=not-emitted` rather than guessing.
- Comparison against the exact youtubedl-android `0.18.1` source showed its supported `YoutubeDL.execute()` adds bundled QuickJS and FFmpeg locations to each request. FSX's manually constructed commands added these in some extraction paths but omitted them for live search. Centralized the compatible options across search, inspection, stream resolution, and download (and the explicit live-search diagnostic), while retaining the managed runner for measured lifecycle control. This is a concrete invocation-parity gap and a plausible source of extraction differences; it does **not** explain or prove the reported DNS root cause.
- Inspection timeout budgets are explicit: warm URL inspection is capped at 30 s and cold at 45 s; semaphore queue wait (10 s) is measured separately and passed to telemetry. The runner's execution deadline starts after `ProcessBuilder.start()`, and spawn duration is measured separately but is not currently hard-capped. No budget was inflated without device measurements. The device's `overall_deadline_30000ms` therefore identifies the warm execution watchdog, but no trace presently separates its Python startup, DNS, socket/request, JSON, and output-drain phases.
- FFmpeg version/encoder enumeration now reports `NOT_CHECKED` after successful enumeration when no conversion was run; an actual command/enumeration failure remains `DEGRADED`. No conversion has been demonstrated.

Dependency/runtime status: the project pins youtubedl-android `0.18.1`; the official pinned source confirms the wrapper's environment (`LD_LIBRARY_PATH`, `SSL_CERT_FILE`, `PYTHONHOME`, `PATH`, `HOME`, `TMPDIR`) and request options. The user-reported device versions (Python 3.12.11, yt-dlp 2026.12.12, FFmpeg 7.1.1) were not independently captured in this workspace. No API-versus-ProcessBuilder side-by-side device run, native-versus-embedded Python DNS comparison, measured DNS duration, Wi-Fi/mobile comparison, or confirmed failing hostname is available. Android manifest inspection confirms `INTERNET`/`ACCESS_NETWORK_STATE` permissions and system TLS trust with cleartext denied; this rules out neither a transient device DNS failure nor a proxy/Private-DNS/upstream issue.

Changed files in this hotfix pass: `.github/workflows/android_ci.yml`, `.github/workflows/lint.yml`, `core/core-extractor/src/main/AndroidManifest.xml`, `ManagedSubprocessRunner.kt`, `YoutubeDlExtractionRuntime.kt`, `ExtractionRuntimeManager.kt`, `YtDlpOutputParser.kt`, `YtDlpOutputParserTest.kt`, `ManagedSubprocessRunnerTest.kt`, provider diagnostic contracts, and this handover. Added deterministic tests for the provided DNS error classification/retryability, hostname-only sanitization/extraction, and requested-host telemetry. Stage 1 reproduction and the remaining stages still require the actual Android device and authorized fixture.

## Verification limitations / remaining completion gate

This sandbox has no `java` executable or configured `JAVA_HOME`, no Android SDK/ADB/emulator, and no attached device logs/screenshots. A local `./gradlew :core:core-extractor:testDebugUnitTest --no-daemon` attempt stopped before Gradle because Java is unavailable. On branch head `12e1f63b2f9883c8e7fab0c6a2a1c20fbd323e38`, GitHub Actions passed `testDebugUnitTest`, `assembleDebug`, and `assembleRelease` in [run 49560560200](https://github.com/renomerx/FSX-Android/actions/runs/49560560200), uploaded the debug APK artifact, and passed Android Lint in [run 49560560045](https://github.com/renomerx/FSX-Android/actions/runs/49560560045). The workflow diagnostics/release-assembly change landed on `13ff313`. An earlier lint attempt exposed the library permission declaration gap and the watchdog label compile error; both were fixed and the later CI passed. No physical-device, source-network, authorized acquisition, audio-integrity, or offline-restart results are claimed.

**Still not run:** device installation, live stream resolution, audible playback, permitted full-length acquisition, FFmpeg/FFprobe on actual audio, metadata/artwork round-trip, atomic publication, offline restart playback, and Archive.org regression tests. No extractor runtime timings or physical-device results are available.

The timeout change removes the identified false inactivity path while preserving socket and absolute deadlines; it does not establish that an upstream source is available, permitted, or currently supported by yt-dlp. The actual youtubedl-android API-versus-ProcessBuilder comparison, operation-level recovery/diagnostics propagation, real media-format verification, and the full required verification matrix remain open. Phase 1A.5 must remain incomplete until those tests run on a configured Android toolchain and an authorized test recording is used for actual playback/acquisition.

## Reproducible verification when tooling/device is available

From repository root, with JDK 17 and Android SDK configured:

```sh
./gradlew :core:core-extractor:testDebugUnitTest
./gradlew testDebugUnitTest
./gradlew lintDebug
./gradlew assembleDebug
./gradlew assembleRelease
```

Then install the resulting debug APK on a supported device/emulator, run targeted diagnostics, and use a known permitted test recording for real inspection, playback, full acquisition, FFmpeg/FFprobe verification, metadata/artwork checks, publication, immediate library visibility, and playback after restart with networking disabled. Test commercial catalog selections only for identification and accurate reporting; do not treat search results as download authorization.

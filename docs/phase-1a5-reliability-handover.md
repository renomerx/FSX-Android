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

## Verification limitations / remaining completion gate

This sandbox has no `java` executable or configured `JAVA_HOME`, no Android SDK/ADB/emulator, and no device logs, so Gradle/device checks could not be run locally. GitHub Actions passed on branch head `02597096e3d407574d047df3fd35a2657857c783`: [`testDebugUnitTest`, `assembleDebug`, and the ABI-split debug APK artifact upload](https://github.com/renomerx/FSX-Android/actions/runs/49531624758) succeeded; [`lintDebug` passed](https://github.com/renomerx/FSX-Android/actions/runs/49531624760). The APKs are attached to that run as the `fsx-debug-apk` workflow artifact. The targeted tests are therefore CI-executed (not locally executed); no physical-device, source-network, authorized acquisition, audio-integrity, or offline-restart results are claimed.

**Still not run:** release compilation, device installation, live stream resolution, audible playback, permitted full-length acquisition, FFmpeg/FFprobe on actual audio, metadata/artwork round-trip, atomic publication, offline restart playback, and Archive.org regression tests. No runtime timings or physical-device results are available.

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

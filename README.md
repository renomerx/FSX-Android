# FSX Music Player

> An open-source, offline-first, native Android music player built with Kotlin, Jetpack Compose, and Media3.

**Developer:** Renomerx (@renomerx)  
**Repository:** https://github.com/renomerx/FSX-Android
**Visualised by:** Yocrrz (@Yocrrz224)

---

## Status Summary

| Area | Status | Notes |
| --- | --- | --- |
| Local Audio Playback (`Media3` / `FsxPlaybackService`) | Implemented | Supports MP3, FLAC, M4A, OGG, Opus, WAV via ExoPlayer & `MediaSessionService`. |
| Local Library Scanner & Room v3 | Implemented | Incremental `MediaStore` reconciliation with non-destructive v1 -> v2 -> v3 migrations. |
| Playlists, Queue & Favourites | Implemented | Atomic Room transactions, persistent queue/position restore, mini & full player. |
| Audio Visualizer (`LiquidVisualizerCanvas`) | Implemented | Lifecycle-gated to visible full-screen player; gracefully falls back if `RECORD_AUDIO` denied. |
| Universal Discovery & Music Providers | Foundation Ready | Jamendo Creative Commons provider (`SEARCH`/`STREAM`/`DOWNLOAD`), Spotify track-link identification via public oEmbed (`META` only), `TrackMatcher`, and disabled/feature-flagged `SpotiDown` candidate boundary. |
| Hardened Downloads (`WorkManager` + `MediaStore`) | Foundation Ready | HTTPS/redirect checks, MIME/container validation, `IS_PENDING` publication, retry/cancel, speed & ETA. |
| Equalizer, Lyrics, Statistics, Tag Editor, Widget, Settings | Stub / Planned | Scaffolded Gradle modules planned for Phases 1–6 (see `docs/DEVELOPMENT_ROADMAP.md`). |

---

## Build

Requires Android Studio (Ladybug 2024.2+), **JDK 17**, and **Android SDK 35** (`minSdk = 26`, `targetSdk = 35`).

```bash
git clone https://github.com/renomerx/FSX-Android.git
cd FSX-Android

# Linux / macOS
./gradlew assembleDebug testDebugUnitTest lintDebug

# Windows PowerShell
.\gradlew.bat assembleDebug testDebugUnitTest lintDebug
```

---

## Architecture & Security Documentation

- [docs/PHASE_0_AUDIT.md](docs/PHASE_0_AUDIT.md) — Baseline findings and subsystem status
- [docs/PHASE_0_CHANGELOG.md](docs/PHASE_0_CHANGELOG.md) — Phase 0 engineering changes
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — Module layout and core native design
- [docs/SECURITY.md](docs/SECURITY.md) — Manifest, TLS, privacy, and secret management
- [docs/PROVIDER_ARCHITECTURE.md](docs/PROVIDER_ARCHITECTURE.md) — Universal provider contracts and SpotiDown boundary assessment
- [docs/DEVELOPMENT_ROADMAP.md](docs/DEVELOPMENT_ROADMAP.md) — Phases 1–7 roadmap and benchmarking strategy

---

## License

`GPL-3.0-or-later` — see [LICENSE](LICENSE) and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

Made with care by **Renomerx** — https://github.com/renomerx

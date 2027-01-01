# TabloStream Player — Alpha

An experimental Android TV player for live Tablo television streams.

> **Alpha software:** Playback behavior, offline-guide behavior, and device compatibility are still being tested.

## Download

**[Download TabloStream Player Alpha v0.1.0-alpha.2 APK](https://github.com/mike111769/TabloStreamPlayer/releases/download/v0.1.0-alpha.2/tablo-stream-player-alpha-debug.apk)**

- Package: `com.tablostream.player.alpha.mediadev`
- Version: `0.1.0-alpha.2` (version code `3`)
- Initial target: 32-bit ARMv7 (`armeabi-v7a`)

This prerelease contains the current offline-first guide, diagnostic, recording-library, and Media3 live-player work. It is an experimental debug APK for the 32-bit ARMv7 ONN test target.

## Compatibility

The Alpha targets **32-bit ARMv7** (`armeabi-v7a`). It has been initially exercised on an ONN 4K Streaming Box running Android 14 with an Amlogic S4 processor. This is not a universal multi-architecture build.

## Current development

- Live Tablo stream playback using Android Media3.
- A couch-readable, remote-first program guide based on TabloView TV's guide density and channel-logo sizing, without its left navigation rail.
- A complete local Tablo channel and program-listing snapshot, with atomic replacement only after every requested guide record is successfully retrieved and parsed.
- Persistent channel-logo caching and recording-library metadata caching.
- Offline display of the last saved guide when internet access is unavailable. The Tablo itself must still be reachable on the local network to refresh the guide or start/continue live streams.
- Structured, persistent Media3, playback-stall, app-lifecycle, network, and Tablo-API diagnostics.
- ExoPlayer gear-menu Player Options with current-airing Record / Stop Recording, Playback Speed, and Audio Track controls. The recording action applies only to the current guide airing; it does not schedule a series or future airing.

See [the offline-first guide and diagnostic design](diagnostics/OFFLINE-FIRST-GUIDE-AND-DIAGNOSTICS.md) for cache scope, offline boundaries, and event coverage.

## Build locally

Requirements: JDK 17, Android SDK 35, Android NDK, and CMake 3.22.1.

Set the local SDK path in `local.properties` (do not commit that file), then run:

```bash
./gradlew assembleDebug
```

The debug APK is written to:

```
app/build/outputs/apk/debug/tablo-stream-player-alpha-debug.apk
```

A GitHub Actions build is configured for the `offline-first-guide-diagnostics` branch. Ordinary pushes publish a workflow artifact; the official Alpha prerelease is published in the parent TabloStreamPlayer repository by its release workflow, using a pinned Alpha source commit.

## Project history

This standalone repository contains the tracked source tree and Git history imported from the original repository's [`alpha-media3` branch](https://github.com/mike111769/TabloStreamPlayer/tree/alpha-media3), whose original source tip is [`b4c9422`](https://github.com/mike111769/TabloStreamPlayer/commit/b4c942221614da645ad17ea061c1a653a71772a8). The original repository remains the public release home; its main branch now contains the workflow that publishes versioned APKs built from pinned commits in this Alpha source repository.

For the earlier project and development history, see [TabloStreamPlayer](https://github.com/mike111769/TabloStreamPlayer).

---

Feedback and reproducible diagnostics are welcome. Please do not post personal network details, tokens, passwords, or other secrets in public issues.

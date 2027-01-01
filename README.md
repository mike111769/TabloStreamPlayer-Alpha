# TabloStream Player — Alpha

An experimental Android TV player for live Tablo television streams.

> **Alpha software:** Playback behavior, offline-guide behavior, and device compatibility are still being tested.

## Download

**[Download the published Alpha v0.1.0-alpha.1 APK](https://github.com/mike111769/TabloStreamPlayer/releases/download/v0.1.0-alpha.1/tablo-stream-player-alpha-debug.apk)**

- Package: `com.tablostream.player.alpha.mediadev`
- Version: `0.1.0-alpha.1`
- Initial target: 32-bit ARMv7 (`armeabi-v7a`)

The published APK is the earlier release. The current offline-first guide and diagnostic redesign is under development on the `offline-first-guide-diagnostics` branch and is not represented by that older release APK.

## Compatibility

The Alpha targets **32-bit ARMv7** (`armeabi-v7a`). It has been initially exercised on an ONN 4K Streaming Box running Android 14 with an Amlogic S4 processor. This is not a universal multi-architecture build.

## Current development

- Live Tablo stream playback using Android Media3.
- A couch-readable, remote-first program guide based on TabloView TV's guide density and channel-logo sizing, without its left navigation rail.
- A complete local Tablo channel and program-listing snapshot, with atomic replacement only after every requested guide record is successfully retrieved and parsed.
- Persistent channel-logo caching and recording-library metadata caching.
- Offline display of the last saved guide when internet access is unavailable. The Tablo itself must still be reachable on the local network to refresh the guide or start/continue live streams.
- Structured, persistent Media3, playback-stall, app-lifecycle, network, and Tablo-API diagnostics.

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

A GitHub Actions build is configured for the `offline-first-guide-diagnostics` branch. It publishes the debug APK as a workflow artifact; it does not create or replace a release.

## Project history

This standalone repository contains the tracked source tree and Git history imported from the original repository's [`alpha-media3` branch](https://github.com/mike111769/TabloStreamPlayer/tree/alpha-media3), whose original source tip is [`b4c9422`](https://github.com/mike111769/TabloStreamPlayer/commit/b4c942221614da645ad17ea061c1a653a71772a8). The original repository remains unchanged.

For the earlier project and development history, see [TabloStreamPlayer](https://github.com/mike111769/TabloStreamPlayer).

---

Feedback and reproducible diagnostics are welcome. Please do not post personal network details, tokens, passwords, or other secrets in public issues.

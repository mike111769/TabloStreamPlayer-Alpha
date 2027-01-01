# TabloStream Player — Alpha

An experimental Android TV player for live Tablo television streams.

> **Alpha software:** This is an early development release. Playback behavior and device compatibility are still being tested.

## Download

**[Browse all Alpha APK releases (newest first)](https://github.com/mike111769/TabloStreamPlayer-Alpha/releases)**

Each published Alpha build has its own permanent GitHub Release with its APK attached. Older builds remain available from the same page. Releases are marked as pre-releases while the project remains in Alpha.

For automated builds that have not yet been published as a release, see [GitHub Actions build history](https://github.com/mike111769/TabloStreamPlayer-Alpha/actions).

## Compatibility

The initial Alpha build targets **32-bit ARMv7** (`armeabi-v7a`). It has been built and initially exercised on an ONN 4K Streaming Box running Android 14 with an Amlogic S4 processor.

Other ARMv7 devices may work, but have not yet been verified. This is not a universal multi-architecture build. Additional ABIs are planned only after native dependency compatibility is checked.

## Current focus

- Live Tablo stream playback using Android Media3.
- Guide data and local caching.
- Playback stability, including first-tune startup behavior.
- Validation on Android TV hardware.

## Known limitations

- This is a development preview, not a stable release.
- First-tune startup can occasionally be choppy; investigation is ongoing.
- Channel up/down remote-key behavior and some playback controls remain under development.
- Hardware decoder behavior varies by device.

## Installation

1. Download the APK from the link above.
2. Transfer it to your Android TV device or open the download on the device.
3. Allow installation from the source you used, if Android asks.
4. Install the APK. Because this is an Alpha build, keep expectations and backups appropriate for test software.

## Current working source snapshot

This standalone repository contains the complete tracked source tree and Git history imported from the original repository's [`alpha-media3` branch](https://github.com/mike111769/TabloStreamPlayer/tree/alpha-media3), whose source tip is [`b4c9422`](https://github.com/mike111769/TabloStreamPlayer/commit/b4c942221614da645ad17ea061c1a653a71772a8). The original repository remains unchanged; this repository's `main` branch is the standalone Alpha home.

## Project status

The Alpha is maintained separately from the main TabloStream Player project so its experimental development and releases are easy to find. The original repository remains unchanged.

For the existing project and earlier development history, see [TabloStreamPlayer](https://github.com/mike111769/TabloStreamPlayer).

---

Feedback and reproducible diagnostics are welcome. Please avoid posting personal network details, tokens, or other secrets in public issues.

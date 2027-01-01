# TabloStream Player Alpha 0.1.0-alpha.2

Published: January 1, 2027

This is an experimental Android TV prerelease for the 32-bit ARMv7 ONN test target.

## Highlights

- Offline-first local Tablo guide with persistent guide and channel-logo caching.
- Remote-first program guide navigation and guide-position restoration.
- Tablo recording-library browsing and recorded-program playback.
- ExoPlayer gear-menu Player Options with current-airing **Record** / **Stop Recording**.
- Playback Speed and Audio Track remain available in the same Player Options panel.
- Persistent playback, network, lifecycle, and Tablo API diagnostics.

## ONN validation

The user confirmed the live-player recording workflow on the ONN 4K Streaming Box:

- The player recognized an airing that was already recording.
- Stop Recording stopped that airing without leaving live playback.
- The finalized recording became playable.
- A second recording could be started, stopped, finalized, and played back.

A brief possible live-playback stutter was noticed while watching Dateline on KHOU. Exiting and re-entering the channel cleared it, and the recording played smoothly. This was a single tentative observation; no root cause has been established.

## Known limitations

- This is a debug APK for the ARMv7 target, package `com.tablostream.player.alpha.mediadev`.
- The current Record / Stop Recording control is opened from the ExoPlayer gear button. The alternative OK/bottom-controls or long-press interaction remains a possible future refinement.
- The player action records only the currently airing guide program. Series and future-airing scheduling remain separate guide functions.
- Recording deletion and export controls are future work.
- The Tablo integration uses reverse-engineered local API routes and remains subject to device/API behavior.
- This remains an alpha preview, not a production release.

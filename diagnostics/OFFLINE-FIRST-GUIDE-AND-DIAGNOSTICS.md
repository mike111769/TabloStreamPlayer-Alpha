# Offline-First Guide and Media3 Diagnostic Design

Status: implementation in progress on `offline-first-guide-diagnostics`. The feature branch is not merged into `main`.

## Goals

1. Keep the complete Tablo guide locally available when WAN/internet access is absent.
2. Cache every guide asset and item of reusable metadata that the app currently retrieves and can safely retain.
3. Do not destroy the last usable cache when an API request, a batch, parsing, or disk write fails.
4. Explain visible playback stalls even when ExoPlayer continues to report `READY` and `isPlaying=true`.
5. Correlate player events, watch-session age, local Tablo reachability, Wi-Fi link state, and validated/default network state on one timeline.
6. Keep Media3 diagnostics separate from the Alpha-Alpha native FFmpeg diagnostic stream.

## Offline data and cache policy

| Data | Source | Local behavior | Available without WAN |
|---|---|---|---|
| OTA channel lineup | Tablo local `/guide/channels?lh` metadata | Saved with the full guide snapshot | Yes, after a successful save |
| Program schedule | Tablo local `/guide/airings` plus all required `/batch` records | All returned airings, including titles, subtitles, descriptions, times, duration and channel association, are saved as one snapshot | Yes, after a successful save |
| Channel logos | HTTPS logo URLs in channel `logos` metadata | Prefetch every channel logo; app-private persistent disk cache plus bounded memory cache | Yes, for previously downloaded logos |
| Recording-library listing | Tablo local `/recordings/airings` plus all required batch records | Atomic account/profile/server-scoped metadata snapshot | The saved listing is available; playing a recording still needs the Tablo stream |
| Tablo credentials/session | Existing protected credential store | Retains the existing protected local session data | May identify and display the correct cached guide; a stale/expired session may still require reauthorization |
| Live TV and recording media | Dynamic Tablo watch-session playlist/stream | Not treated as static downloadable content | No; the Tablo must remain reachable on the LAN and a valid watch session is needed |

The guide cache is app-private and scoped to the normalized account email, Tablo profile ID, and server ID. The new guide file is a single JSON snapshot committed using Android `AtomicFile`. A refresh is accepted only when:

- The channel path list is nonempty and every requested channel batch succeeds.
- Every requested OTA channel record is present and valid.
- The guide airing path list is nonempty and every requested airing batch succeeds.
- Every requested airing record is present and parses into a valid program airing.
- The final channel and airing lists pass uniqueness and validity checks.
- The complete serialized snapshot fits the cache limit and the atomic disk write succeeds.

A partial result is a failed refresh. It must not replace the previous snapshot. Cache age alone does not delete the stored guide. A stale guide remains visible until a complete replacement succeeds.

The new complete-guide snapshot is capped at 32 MiB. Logo files are stored under app-private `files/guide-images`, with a 64 MiB disk budget and 12 MiB in-memory bitmap budget. Each logo is size-limited and fetched over HTTPS. The recording metadata snapshot is capped at 8 MiB.

### Upgrade preservation

The previous app release stored channels and airings in separate cache formats. If the new v2 complete snapshot does not yet exist, the app attempts to restore those legacy caches so an upgrade does not immediately hide the already-saved guide. Because the old format did not record per-batch completeness, this restored copy is marked as legacy/unverified. It is not promoted to the new verified cache. The next successful full local Tablo refresh creates the new atomic snapshot.

### What offline means

After a guide has been saved, the app can render and browse the saved channel lineup and all stored program listings without a WAN connection. Previously downloaded channel logos are also available locally. The guide does not need to download a new page of airings as the user moves through the schedule.

The Tablo device is still required for actions that control or stream from it: tuning a live channel, starting a recording stream, refreshing guide data from the authoritative local database, and checking whether a watch session remains usable. A first login or reauthorization can still require WAN/cloud access. The feature does not pretend that a dynamic live stream or an entire recording video is an offline cache.

The guide currently caches the data and image assets exposed/used by this app: channel lineup, all local Tablo airings returned by the guide endpoint, channel artwork URLs and downloaded logos, plus recording-library metadata. It does not claim to cache unimplemented third-party posters, cloud-only recommendations, or video media.

## Guide presentation and remote navigation

The guide is a full-width TV grid with no left vertical icon rail. Its relative layout follows TabloView TV's channel/EPG density:

- Channel column approximately 12% of screen width.
- Channel rows approximately 6.2% of screen width in height, with a minimum readable row size.
- Logo box approximately 6.6% by 3.7% of screen width; artwork is contained within approximately 5.6% by 3.0%.
- Timeline uses half-hour boundaries, about 15% of screen width per half-hour (30% per hour).
- Program cells can show title, subtitle/description and time, plus current-program progress and a now marker.
- A selected-program line below the grid gives the selected channel, title, subtitle and time.

Remote controls:

- Up/down: previous/next channel.
- Left/right: previous/next 30 minutes.
- Page up/down: move by six hours.
- Media rewind/fast-forward: move by one day.
- Select/Enter: tune the selected channel.
- Menu/Settings, or long-press left: open the app sidebar.

Guide time navigation is bounded by the saved schedule; it does not issue a network request while browsing.

## Diagnostic event coverage

All persistent events use JSON Lines. Each record includes a monotonically increasing sequence number, UTC wall-clock time, monotonic elapsed-realtime nanoseconds, process ID, app-session ID, thread, severity, component, event name, and redacted detail. Playback events also include a playback-session ID and channel ID where applicable.

| Subsystem | Captured evidence |
|---|---|
| App and activity lifecycle | Process/app session start, Activity start/resume/pause/stop/destroy, uncaught exceptions |
| Player state | IDLE/BUFFERING/READY/ENDED transitions, play-when-ready, playing, suppression, loading, timeline, media-item transitions, position discontinuities and event batches |
| Tracks and formats | Selected audio/video MIME, codec, size, frame rate, bitrate, sample rate and channel count |
| Media loads | Load start/completion/cancel/error, task ID, retry observations, data/track type, bytes, duration and media time range |
| Decoders/renderers | Audio/video renderer enable/disable, decoder initialization/release/errors, first rendered frame, video-size changes, dropped frames and frame-processing offsets |
| Audio | Audio format/renderer/decoder changes, underrun count, buffer size and time since last feed, codec errors |
| Stall detector | Playback position progression, buffered position, renderer output-buffer progression, dropped-frame deltas, audio underruns and stall classification |
| Video surface | PlayerView attach/detach and SurfaceView create/change/destroy |
| Network | Default network available/lost, transport type, internet capability and validation; separate Wi-Fi link available/lost/capabilities |
| Tablo local server | Unsigned local ping success/failure and signed local `/server/info` access success/failure, with duration |
| Tablo API | HTTP method, local-vs-cloud request plane, sanitized endpoint, status, response size and duration; header names only |
| Watch sessions | Create request/result, token-presence only, release request/result, session age correlated with playback |
| Guide/cache | Refresh start/progress/audit/success/failure, complete snapshot restore/commit, legacy restore, logo-cache outcomes, recording-cache restore/commit/failure |
| Recovery/incidents | Explicit incident-opened, periodic persistence, and incident-recovered events |

### Stall detection

The monitor samples every 5 seconds. A compact playback snapshot is written every 15 seconds. Initial thresholds are:

- `READY` with `playWhenReady=true` and no playback-position advance for 10 seconds.
- Video renderer output-buffer count stops advancing for 10 seconds while the player is `READY`.
- `BUFFERING` persists for 20 seconds while `playWhenReady=true`.

Incidents have explicit open/recovered events, duration, player position, buffer position, renderer progress, dropped frames, audio underruns, and watch-session age. Repeated persistence events are throttled. These are diagnostic thresholds, not automatic playback-recovery actions.

### Network separation

The app records Wi-Fi link state independently from the Android default network and its internet-validation capability. During Media3 playback, it also probes the local Tablo endpoint periodically:

1. Local unsigned `/ping` checks LAN reachability.
2. Signed local `/server/info` checks whether the stored Tablo local authorization is still accepted.

This is intentionally not a Wi-Fi-is-the-cause assumption. A Wi-Fi link, local Tablo reachability, WAN validation, and Tablo authorization are distinct observations.

The existing Tablo API surface inspected for this work did not establish a separate read-only watch-session-status endpoint. The implementation logs watch-session creation/release and correlates stream/load errors with watch-session age rather than inventing an unverified status URL.

## Persistent log handling and privacy

- Log writes go to a dedicated daemon writer thread; player callbacks enqueue records rather than waiting on disk I/O.
- Queue capacity is bounded; queue-overflow drops are counted and reported on a later event.
- Each JSONL file rotates at 4 MiB. The current file plus five backups bounds log storage to approximately 24 MiB.
- Diagnostic export flushes queued records before creating a ZIP of current and rotated files.
- HTTP(S) URLs, query strings, authorization/token/password fields, bearer values, watch-session values, local/private IP addresses and local hostnames are redacted from exported log details.
- HTTP logging records header names, never header values. Credentials and watch tokens are not intentionally logged.
- Guide, logo, recording metadata and credential caches are stored in app-private storage. No raw cache data is included in the diagnostic ZIP.

## Build and verification

The project uses Gradle 8.11.1, Android Gradle Plugin 8.9.2, Kotlin 2.1.0, Java 17, compile SDK 35, min SDK 24, and ARMv7 native libraries. The feature branch has a GitHub Actions debug-APK build workflow. A successful workflow run is the verification gate; code committed to this branch must not be described as build-verified until that run passes.

Local build:

```bash
./gradlew assembleDebug
```

Output:

```
app/build/outputs/apk/debug/tablo-stream-player-alpha-debug.apk
```

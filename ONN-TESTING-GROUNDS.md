# TabloStream Player Alpha — ONN Testing Grounds

Updated: January 1, 2027

This is the operational test guide for the standalone Alpha source line. The latest project and release checkpoint is in [HANDOFF.md](HANDOFF.md).

## Purpose and repository layout

The Alpha repository is now the controlled source/build/device-test line for the Media3/ExoPlayer TabloStream Player. It has its own branch, app identity, version sequence, CI build, and handoff. Public release tags and APK assets stay in the original repository to preserve the established download URL.

- Source repository: https://github.com/mike111769/TabloStreamPlayer-Alpha
- Active branch: `offline-first-guide-diagnostics`
- Public releases: https://github.com/mike111769/TabloStreamPlayer
- Current release: https://github.com/mike111769/TabloStreamPlayer/releases/tag/v0.1.0-alpha.2
- Current version: `0.1.0-alpha.2`, versionCode `3`
- Next planned version: `0.1.0-alpha.3`, versionCode `4`
- Alpha 2 source SHA used for the release build: `70383386c4c328bf82a8d0f94de8ce7fb1ae1610`


## January 1, 2027 — repository synchronization completed

The user ran the two-repository sync check and confirmed both local worktrees are synchronized with GitHub:

| Repository | Local branch | Verified HEAD | Result |
|---|---|---|---|
| `TabloStreamPlayer-Alpha-Local` | `offline-first-guide-diagnostics` | `f71cf7025083b7e0a89f307736a79f52037cf3e2` | Fast-forward successful; clean; 0 ahead / 0 behind |
| `TabloStreamPlayer-GitSync` | `main` | `a74c5ce2586b5307021dcdc6c2a2300876d5f0ae` | Fast-forward successful; clean; 0 ahead / 0 behind |

The Alpha checkout received the final documentation, README, release notes, and version metadata updates. The parent checkout received the Alpha release-publishing workflow. No divergence or local modifications were found. This was a Git synchronization only: no build or ONN installation was performed, and app data was not touched.

## ONN device and app identity

| Setting | Value |
|---|---|
| Device | ONN 4K Streaming Box |
| Android | 14 / API 34 |
| SoC | Amlogic S4 |
| ABI | 32-bit ARMv7 / armeabi-v7a |
| ADB target | `192.168.0.137:5555` |
| Debug package | `com.tablostream.player.alpha.mediadev` |
| Local checkout | `~/Git/TabloStreamPlayer-Alpha-Local` |
| APK | `app/build/outputs/apk/debug/tablo-stream-player-alpha-debug.apk` |
| Shared Gradle wrapper | `/home/mike/.local/share/tablo-gradle-wrapper/gradlew` |
| Android SDK | `/home/mike/android-sdk` |

Gradle's base applicationId is `com.tablostream.player.alpha`; the debug variant suffix is `.mediadev`. Use the full package ID above for device commands.

## Safe local build and install

Use a local build for ONN updates. GitHub Actions' debug APK may have a different signing key from the locally installed debug build. The release APK is the public archive, not the preferred in-place install route.

```bash
clear
cd ~/Git/TabloStreamPlayer-Alpha-Local

BRANCH="offline-first-guide-diagnostics"
SDK="/home/mike/android-sdk"
DEVICE="192.168.0.137:5555"
APK="app/build/outputs/apk/debug/tablo-stream-player-alpha-debug.apk"

if [ "$(git branch --show-current)" != "$BRANCH" ]; then
  echo "STOP: Wrong branch. Nothing changed."
elif [ -n "$(git status --porcelain)" ]; then
  echo "STOP: Working tree has changes. Review before syncing."
elif git fetch origin "$BRANCH" && git pull --ff-only origin "$BRANCH"; then
  if [ "$(git rev-parse HEAD)" = "$(git rev-parse "origin/$BRANCH")" ]; then
    adb connect "$DEVICE"
    DEVICE_STATE="$(adb -s "$DEVICE" get-state 2>/dev/null)"
    if [ "$DEVICE_STATE" = "device" ]; then
      export ANDROID_HOME="$SDK"
      export ANDROID_SDK_ROOT="$SDK"
      printf 'sdk.dir=%s\n' "$SDK" > local.properties
      if /home/mike/.local/share/tablo-gradle-wrapper/gradlew clean assembleDebug; then
        if [ -s "$APK" ]; then
          if adb -s "$DEVICE" install -r "$APK"; then
            echo "INSTALL SUCCESSFUL — app data preserved."
            adb -s "$DEVICE" shell monkey -p com.tablostream.player.alpha.mediadev 1
          else
            echo "INSTALL FAILED. Do not uninstall or clear data."
          fi
        else
          echo "ERROR: Fresh APK not found."
        fi
      else
        echo "BUILD FAILED. Nothing installed."
      fi
    else
      echo "STOP: ONN unavailable through ADB."
      adb devices
    fi
  else
    echo "STOP: Local branch did not fast-forward to origin."
  fi
else
  echo "SYNC FAILED. Nothing built or installed."
fi
```

Safeguards: never uninstall the app or clear its data for a routine update; only install after a successful fresh build; stop on a signature mismatch; preserve untracked diagnostics/experiment folders; never commit `local.properties`, signing material, credentials, or private configuration.

## Confirmed ONN behavior

### Guide and offline-first design

- Real local Tablo guide data is used. The ONN previously returned 47 channels and 14,464 airings, of which 14,336 matched known channels.
- Persistent guide data is identity-scoped and atomically replaced only after a complete successful refresh. A failed refresh must not erase the previous valid cache.
- Show cached guide data and available cached logos immediately; run freshness checks and updates in the background.
- Freshness uses the Tablo's local `last_update`. Normal viewing must not depend on a cloud guide or WAN lookup.
- The local Tablo must still be reachable for guide refresh, live streams, and recording operations.
- When returning from live TV, preserve the selected channel, but keep the guide timeline aligned with the current time. If the user watches the same channel for 1, 2, or 12 hours, the guide must show what is airing now—not the programs that aired when live viewing began. Do not freeze the guide's time position for the duration of playback. This is distinct from restoring channel/navigation context when returning from Settings.
- Preserve the established 30-minute horizontal timeline behavior, current aspect-ratio/scaling, and sidebar labels **Tablo Recordings** and **Future Recordings**.
- MENU in GUIDE belongs to guide-sidebar navigation. Do not remap it to a player popup.

### Player Options and live recording — user-confirmed Jan 1, 2027

The gear/settings button in the actual ExoPlayer controller opens the replacement **Player Options** panel. It contains current-airing Record or Stop Recording, plus **Playback Speed** and **Audio Track**.

The user confirmed this full ONN sequence worked:

1. Opened live TV on a channel with a program already recording.
2. The app recognized the active recording and offered Stop Recording.
3. Stopped that airing without leaving live playback.
4. Waited for Tablo to finalize it, then played the recording successfully.
5. Started another recording from live TV, stopped it, waited for finalization, and played it successfully.

This is the known-good baseline. The player action records/stops only the current guide airing on the watched channel. It does not offer series or future-airing scheduling; those remain guide features. Do not reintroduce a separate floating RECORD overlay.

Implementation detail: the Tablo tuner `recording` value can be a path string such as `/recordings/...`, not a Boolean; the parser handles that. The current tuner snapshot is checked when the gear panel opens. Start/stop use reverse-engineered local Tablo guide-airing routes; this is not an official public API contract.

### Recording readiness

An in-progress recording may not yet be available for playback. This motivated the feature: the user tried to play a recording while Tablo was still recording it. After stopping, allow Tablo time to finalize the item before playback. A temporary "not ready" response during active recording is not proof of a corrupt recording.

## Repeatable test checklist

### Startup / guide / remote navigation

- Launch with Tablo reachable on the LAN.
- Confirm cached guide and cached logos display promptly; background freshness work may continue.
- Confirm current-time start/NOW marker, horizontal movement, and 30-minute timeline behavior.
- Test CHANNEL UP/DOWN paging and LEFT-to-sidebar behavior.
- Confirm MENU in GUIDE opens the sidebar.
- Verify Tablo Recordings, Future Recordings, and Settings remain accessible.
- Enter/leave screens and confirm the selected channel is retained where appropriate, while the guide timeline remains current.
- Long-session test: start live TV, leave it playing on the same channel for an extended period (including a multi-hour/12-hour scenario when practical), then return to the guide. Confirm it shows the current airing/time window, not the schedule from when playback started.
- Later test without WAN while keeping local Wi-Fi/LAN and Tablo available.

### Live playback / recovery

Useful Houston OTA references:
- FOX 26.1 — 720p/59.94 progressive; preferred reference channel.
- KPRC 2.1 — 1080i/29.97.
- KHOU 11.1 — 1080i/29.97.
- KPRC 2.3 — 480i/29.97.

Test first entry, exit/re-entry, channel changes, audio continuity, and longer sessions. Preserve the corrected aspect ratio. Do not change decoder, deinterlacing, buffering, or sync policy without repeatable evidence and controlled tests.

An earlier one-time observation of audio continuing after force-close did not recur; monitor rather than assume a persistent defect. Wi-Fi has not dropped during active TV viewing in the user's reported multi-month use; monitor actual connectivity instead of assuming it caused playback trouble. The Wi-Fi keep-alive setting remains on the checklist: verify the prior intended value before changing it.

### Current-airing recording

- Choose a noncritical airing and avoid conflicts with unrelated scheduled recordings.
- Confirm Record appears when it is not recording.
- Start once; verify Tablo acceptance.
- Reopen gear panel and confirm Stop Recording appears after tuner state updates.
- Stop and verify live playback continues.
- Wait for Tablo finalization.
- Open Tablo Recordings and play the finalized item.
- Do not delete recordings during this test.

### Recording/schedule library

- Verify Tablo Recordings displays actual recorded items and refreshes after finalization.
- Verify Future Recordings displays actual scheduled airings.
- Keep live one-airing Record/Stop separate from guide-based future and series scheduling.
- Test playback readiness, pause/resume, seek, and return to guide.
- Do not cancel or stop unrelated scheduled recordings.

### Diagnostics and longer runs

- When a symptom occurs, record channel, program, approximate local time, live versus recorded playback, and whether exit/re-entry resolved it.
- Use Settings' diagnostics ZIP export when useful; preserve existing logs and do not clear logs to start a capture.
- Review exports for secrets, private recording metadata, and network details before upload/commit.
- The persistent log is under app-private `files/diagnostics/`.
- For recurring stutter, correlate Tablo read/packet timing, player buffering/load/retries, decoder output cadence, late/dropped frames, surface lifecycle, and audio state.
- Keep the Wi-Fi keep-alive review on the list, but do not change an unverified setting.

## Jan 1 KHOU / Dateline stutter observation

The user thought live *Dateline* on KHOU might have shown the known stutter. Exiting and re-entering the channel cleared the apparent issue; the recording later played smoothly. This is one uncertain observation, not a confirmed regression or diagnosis. A transient live-session/buffering/decoder-state explanation is only a hypothesis. Preserve the current playback pipeline until recurrence is captured.

## Future ideas

### Record / Stop placement

Current gear-menu Player Options is the tested baseline. The user's original interaction idea was: press remote **OK**, reveal bottom player controls, and have Record or Stop Recording available alongside them. A long-press action is another candidate.

When revisiting: inspect Media3 focus behavior and bottom-controller layout; compare bottom-control placement with a long-press; keep MENU in GUIDE for the sidebar; do not add a floating overlay; preserve speed and audio-track controls.

### Recording management

Future Alpha work may include:
- Safe Delete of completed recordings, with confirmation and clear title/channel context.
- Export/download after validating the actual Tablo transfer route and Android storage destination.
- Clear in-progress/finalizing/completed/playable status.
- Refresh recording-library metadata after stop and finalization.
- Progress and error feedback for record, stop, finalization, delete, and export.

Delete and recording export are not implemented or verified in Alpha 2. Validate the real local Tablo API behavior before implementation; do not invent route semantics. Destructive actions must distinguish completed recordings from active recordings and scheduled future airings.

### Future schedules and offline-first guide

Keep future-airing and series scheduling in the guide, not in the live-player one-airing panel. Possible future schedule improvements: clearer state, safe cancellation, tuner-conflict feedback, and refresh status. Preserve cached startup, local `last_update` freshness, background refresh, and atomic cache replacement.

## Diagnostics reference

Persistent log: `/data/user/0/com.tablostream.player.alpha.mediadev/files/diagnostics/diagnostics.log`

Non-destructive retrieval:
```bash
adb -s 192.168.0.137:5555 exec-out run-as com.tablostream.player.alpha.mediadev cat files/diagnostics/diagnostics.log > diagnostics.log
```

Relevant player/recording event names include `PLAYER_OPTIONS_OPENED`, `PLAYER_SETTINGS_BUTTON_NOT_FOUND`, `PLAYER_RECORDING_STATUS_FAILED`, `CURRENT_PROGRAM_RECORD_REQUESTED`, `CURRENT_PROGRAM_RECORD_CONFIRMED`, `CURRENT_PROGRAM_RECORD_FAILED`, `CURRENT_PROGRAM_STOP_REQUESTED`, `CURRENT_PROGRAM_STOP_CONFIRMED`, `CURRENT_PROGRAM_STOP_FAILED`, and `AIRING_UNSCHEDULED`. Event names may evolve; check the current logger. Review raw logs before sharing.

## Versioning / publishing

- Alpha 1: `0.1.0-alpha.1`, versionCode `2`.
- Current Alpha 2: `0.1.0-alpha.2`, versionCode `3`.
- Next planned Alpha 3: `0.1.0-alpha.3`, versionCode `4`.
- Increment versionCode for every installable build; never reuse one.
- Source and development docs live in TabloStreamPlayer-Alpha.
- Public release tags/assets remain in TabloStreamPlayer.
- Parent workflow `.github/workflows/publish-alpha-release.yml` checks out a pinned Alpha source SHA, checks version metadata, builds the APK, and attaches it to the release.
- Ordinary Alpha branch pushes create workflow artifacts only.
- Alpha 2 asset SHA-256: `152ffe8a03801b9103ea938c09eec869bbb653db50811b839786d72583569b6d`.
- Alpha 2 APK: https://github.com/mike111769/TabloStreamPlayer/releases/download/v0.1.0-alpha.2/tablo-stream-player-alpha-debug.apk

## Suggested next test session

1. Confirm clean local checkout on `offline-first-guide-diagnostics`.
2. Sync/build locally and install with `adb install -r`; preserve data.
3. Verify cached guide, navigation, sidebar, guide restore, and aspect ratio.
4. Continue normal live viewing; FOX 26.1 is a good progressive 720p reference.
5. Repeat one Record → Stop → finalize → playback test only if useful.
6. If KHOU-like stutter recurs, note exact channel/time and export diagnostics without clearing prior logs.
7. Verify the intended Wi-Fi keep-alive setting before changing it.
8. Research delete/export routes before implementation.

The ONN is now a viable repeatable hardware test ground for the Alpha line. Preserve known-good behavior, test one variable at a time, and keep app data and diagnostic evidence intact.

# Changelog

Keep a section per release: what changed and **why** (the "why" is what saves the next
person). Newest first.

## 1.4 — versionCode 14 (2026-11-27)

Reliable indefinite looping, including legacy devices that finish the MP3 after one pass.

### Playback (`PlaybackService`)

- Native looping is now backed by an asynchronous completion recovery:
  `seekTo(0)` → `onSeekComplete()` → `start()`, with a 750 ms fallback when the seek
  callback never arrives.
- The playback watchdog now runs every 2 seconds (faster for very short clips) and
  verifies that `isPlaying()` is true and the reported position keeps advancing. A
  frozen decoder is treated as a failure after 10 seconds rather than trusted forever.
- Duration metadata is refreshed around each expected loop boundary, and an
  underestimated VBR duration no longer truncates a healthy player.
- Callbacks from released players can no longer restart or release a newer player.
- Restart/revive paths reapply native looping, refresh timing state, and reacquire
  wake/audio-focus protections instead of merely calling `start()`.
- Fixed a modern-Android foreground-service crash by assigning the notification
  channel to the notification itself.

### Keep-alive

- Wakeup broadcasts now always ask the idempotent service to verify real playback;
  the cached `isPlaying()` flag is no longer treated as proof that audio advances.
- The regular restart alarm is scheduled before attempting a background start so a
  denied start can replace it with the shorter 10-second retry.

## 1.3 — versionCode 13 (2026-11-20)

Reliability overhaul: the three reported symptoms — "sometimes it doesn't open",
"sometimes it doesn't play", "sometimes it stops playing after some time" — are traced to
their root causes and fixed. See [RELIABILITY.md](RELIABILITY.md).

### Playback (`PlaybackService`, rewritten)

- Moved **all** `MediaPlayer` work off the main thread onto a dedicated `HandlerThread`.
  Synchronous `prepare()` in `onStartCommand` used to block the app process and produce an
  ANR that looked like "the app doesn't open".
- `setLooping(true)` is now applied **after** `prepare()` and inside its own `try/catch`
  (`safeSetLooping`). It used to run before `prepare()` outside any guard, where legacy
  players throw `IllegalStateException` — an uncaught crash before any sound.
- Re-registered `onCompletion` as a second looping mechanism for builds that ignore
  `setLooping`, so the loop can never fall open.
- Added a `PARTIAL_WAKE_LOCK` (plus keeping `setWakeMode`) held for the whole session:
  this is the fix for audio dying some time after the screen turns off.
- Added a 20 s watchdog that verifies `isPlaying()` and recovers in stages — nudge
  `start()` (gap-free) → re-prepare → backoff retry — instead of trusting one callback.
- Errors and missing/unreadable files no longer `stopSelf()`: they retry with
  3 s → 10 min backoff, which covers the SD card mounting later than `BOOT_COMPLETED`.
- Added audio focus (`AUDIOFOCUS_GAIN`) with automatic re-take, `onInfo` logging,
  notification channel on Android 8+, `startForegroundService()` on 8+, `FLAG_IMMUTABLE`
  on 12+, and a `retry` fallback when a background start is denied.
- Toasts throttled to one per minute; failures exposed to the UI via `isPlaying()` /
  `getLastError()`.

### Keep-alive

- New `RestartScheduler`: chained `ELAPSED_REALTIME_WAKEUP` alarm (5 min) that survives a
  process kill where `START_STICKY` never comes back.
- `BootReceiver` now also wakes on OEM `QUICKBOOT_POWERON`, `LOCKED_BOOT_COMPLETED`,
  `MY_PACKAGE_REPLACED`, `USER_PRESENT`, `MEDIA_SCANNER_FINISHED` and its own check alarm,
  and it no longer decides anything by itself.
- Service declared `android:stopWithTask="false"` + `foregroundServiceType="mediaPlayback"`;
  `onTaskRemoved` re-arms the alarm.

### UI / UX

- `MainActivity` re-checks playback on create/resume/new-intent (opening the app repairs a
  dead loop), shows a live status refreshed every second, and gained a
  **Play on loop / Stop playback** button backed by a new persistent `user_stopped` flag so
  the watchdog never fights an explicit stop.
- "Ignore battery optimization" button (Android 6+ only) in `BatteryExclusions`.
- Runtime storage permission request on Android 6+ (`READ_MEDIA_AUDIO` on 13+), plus
  `requestLegacyExternalStorage`.

### File browser

- Listing moved to a worker thread with a generation guard (was a main-thread ANR on slow
  or dead mounts); only folders and `.mp3` files are offered so an unplayable pick is not
  possible; storage-root candidates extended for vendor ROMs; "Loading…" state added.

### Project

- `Prefs` uses `apply()` instead of `commit()`.
- `app/build.gradle`: `lint { enable += 'NewApi'; abortOnError = true }` to keep API 15
  correctness enforced by the build, versionCode 12 → 13.
- `docs/` added: architecture, reliability analysis, SDK/build decisions, changelog.
- Verified: `:app:assembleDebug`, `:app:assembleRelease`, `:app:lintDebug` → 0 errors,
  1 intentional warning (`OldTargetApi`); APK badging reports `sdkVersion:'15'`,
  `targetSdkVersion:'34'`.

## 1.2 — versionCode 12

- Foreground `PlaybackService` with ongoing notification; `START_STICKY`.
- Auto-start on `BOOT_COMPLETED` via `BootReceiver`.
- Synchronous `prepare()` and `setLooping(true)`; manual path entry dialog.
- Layout optimised for 320x480 screens.

## Earlier

- `ACTION_OPEN_DOCUMENT` experiments, launcher icon fixes, file-browser first cut
  (see `git log` for the full history).

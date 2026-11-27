# Architecture

Six small classes, one service, no libraries. Everything is deliberately boring: this
device has to keep making noise for weeks without anyone touching it.

```
BootReceiver ──(BOOT/media/user-present/alarm)──► PlaybackService ◄──start/stop── MainActivity
                                                     │                                │
                                                     │ reads/writes                   │ picks file
                                                     ▼                                ▼
                                            RestartScheduler ◄──alarm────────── FileBrowserActivity
                                                     │
                                                     ▼
                                        SharedPreferences (Prefs)  ── mp3_path, user_stopped
```

## Components

### `MainActivity`
- Chooses the file (browser or typed path) and persists it through `Prefs`.
- **Opening the app is a repair action**: `onCreate`/`onResume`/`onNewIntent` all call
  `ensurePlayback()`, which asks the service to re-check the loop. A running loop is not
  restarted, so this never produces an audible gap.
- `refreshState()` runs once per second while resumed and reports the real state from
  `PlaybackService.isPlaying()` plus the last error, with a Play/Stop button.
- Requests storage permission at runtime on Android 6+ (`READ_MEDIA_AUDIO` on 13+), which
  keeps the same APK usable on newer phones even though API 15 is the target.

### `PlaybackService` (the whole product)
- Foreground service with an ongoing notification, started via `startService()` on Android
  4 and `startForegroundService()` on Android 8+.
- Owns exactly one `MediaPlayer` and one `PowerManager.WakeLock`
  (`PARTIAL_WAKE_LOCK`, non-reference-counted) plus `setWakeMode()` on the player.
- `evaluatePlayback(forceRestart)` is the **single decision point**, used by the start
  path, the watchdog and every retry:
  1. user stopped / no file saved → release and `stopSelf()`
  2. loop already alive for that file → do nothing (no gap)
  3. prepared-but-stalled player → `start()` again (no re-prepare, no gap)
  4. file missing/unreadable/undecodable → `retryLater()` with backoff
  5. otherwise → build a fresh player and start it
- Looping is belt-and-braces: `setLooping(true)` (guarded, some OEM builds throw) **and**
  an `onCompletion` listener that seeks to 0 and starts again.
- Actions: `ACTION_PLAY` (idempotent), `ACTION_FORCE_RESTART` (new file selected),
  `ACTION_STOP` (user pressed Stop).

### `BootReceiver`
Wake-up-only receiver for `BOOT_COMPLETED`, OEM `QUICKBOOT_POWERON`,
`MY_PACKAGE_REPLACED`, `USER_PRESENT`, `MEDIA_MOUNTED`/`MEDIA_SCANNER_FINISHED` and its own
`CHECK_PLAYBACK` alarm. It never inspects the file: it just starts the service, which knows
how to wait for storage.

### `RestartScheduler`
One-shot `ELAPSED_REALTIME_WAKEUP` alarm (5 min) that re-enters through `BootReceiver`.
Covers the case where the process is killed outright and `START_STICKY` never returns.
`elapsedRealtime` is used because these devices frequently correct their wall clock after a
reboot.

### `Prefs`
`mp3_path` + `user_stopped`, `apply()` only (never `commit()`). Saving a path clears
`user_stopped`; an explicit Stop sets it and every restart path honours it.

### `FileBrowserActivity`
Directory walker over raw paths (no MediaStore dependency, so unindexed cards still work).
Only folders and `.mp3` files are listed. Storage reads happen on a dedicated
`HandlerThread`; a `generation` counter drops results for a folder the user already left.

## Threading model

| Thread | Work |
| --- | --- |
| main | UI, `startService()`, `Prefs` reads |
| `mp3-looper-playback` (HandlerThread) | every `MediaPlayer` call, watchdog/retry messages |
| `mp3-looper-browser` (HandlerThread) | `listFiles()`/`exists()` |

`MediaPlayer` is created, used and released only on the playback thread; its callbacks are
delivered there as well (that is why the thread has a `Looper`). Cross-thread state that
the UI reads (`sIsPlaying`, `sLastError`) is `static volatile`.

## Timing constants (all in `PlaybackService`)

| Constant | Value | Purpose |
| --- | --- | --- |
| `CHECK_INTERVAL_MS` | 2 s | watchdog: is audio really going out? (faster for clips ≤ 4 s) |
| `SEEK_CALLBACK_FALLBACK_MS` | 750 ms | restart even if the seek callback is lost |
| `SEAM_GRACE_MS` | 1 s | codec/seek allowance around the expected loop boundary |
| `RETRY_DELAYS_MS` | 3 s → 10 min | backoff after any failed attempt |
| `RESTART_ALARM_MS` | 5 min | alarm that survives a process kill |
| `ALIVE_GRACE_MS` | 1 s | do not trust `isPlaying()` right after a start |
| `MAX_POSITION_STALL_MS` | 10 s | a non-advancing position means the decoder stalled |
| `MAX_REVIVE_ATTEMPTS` | 3 | then stop nudging and re-prepare |
| `TOAST_THROTTLE_MS` | 60 s | never spam the user with retries |

## State

No database, no cache: the saved path is the entire state, so a fresh install plus one
file pick is all a replacement device needs.

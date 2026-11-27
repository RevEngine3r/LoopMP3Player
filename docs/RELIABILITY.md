# Reliability

The contract: **one chosen MP3, looping audibly, forever** — across screen-off, deep
sleep, reboots, app updates, a pulled SD card and the low-memory killer.

## The three reported symptoms and what actually caused them

### 1. "Sometimes it doesn't open"

| Root cause | Evidence in the old code | Fix |
| --- | --- | --- |
| Main-thread block in the service: `MediaPlayer.prepare()` ran in `onStartCommand`, i.e. on the app process's main thread, while the activity was in the foreground. On a cold/slow card that is several seconds → "MP3 Looper isn't responding" (ANR) → looks like the app never opened | `startPlaybackFromSavedPath()` called `prepare()` inline | All playback work moved to the `mp3-looper-playback` `HandlerThread`; the main thread only posts messages |
| `File.listFiles()` / `File.exists()` on dead mount points, on the UI thread of the browser | `loadDirectory()` and `buildRootEntries()` | Browser work moved to `mp3-looper-browser`; stale results dropped by `generation` |
| `SharedPreferences.commit()` doing synchronous disk I/O on the caller (UI) thread | `Prefs.saveMp3Path()` | `apply()` everywhere |
| Uncaught exception in the service taking the whole process down right as the UI appeared (Android reuses one process for activity + service) | `setLooping()`/`setAudioStreamType()` outside any `try` | Every player construction step is inside `try`; residual `Exception`s are caught in `safeSetLooping()`, `acquireWakeLock()`, `requestAudioFocus()`, `startForeground()` |
| `startService()` from a receiver throwing `IllegalStateException` on Android 8+ (background-start limits), crashing the broadcast | unconditional `context.startService()` | `startForegroundService()` on 8+, and both `IllegalStateException`/`SecurityException` caught with an alarm retry |

### 2. "Sometimes it doesn't play"

| Root cause | Fix |
| --- | --- |
| `setLooping(true)` called **before** `prepare()` — legacy players throw `IllegalStateException` there, so the player died before it ever made sound | `prepare()` first, then `safeSetLooping()`, then `start()` |
| Any transient error (audio server died, file not readable yet) called `stopSelf()`: playback never came back until the user re-opened the app | `retryLater()` with 3 s → 10 min backoff; the service stays alive and keeps trying |
| Boot race: at `BOOT_COMPLETED` the card is often not mounted yet, so `file.isFile()` was false and the service stopped | the service treats "missing file" as *wait and retry*, and `MEDIA_MOUNTED` / `MEDIA_SCANNER_FINISHED` / `USER_PRESENT` wake the receiver again |
| A notification or call could take the audio stream and our player was never told to resume (no audio focus at all) | `STREAM_MUSIC` + `requestAudioFocus(AUDIOFOCUS_GAIN)`, and any focus change re-takes focus and re-checks the loop |
| Chosen file was not decodable audio at all (any file was selectable) | the browser now lists only folders and `.mp3` files |
| On Android 6+ the path simply was not readable (no runtime permission) | permission request in `MainActivity` (`READ_MEDIA_AUDIO` on 13+), `requestLegacyExternalStorage`, and a specific "cannot be read" state in the UI |

### 3. "Sometimes it stops playing after some time"

| Root cause | Fix |
| --- | --- |
| No wake lock: with the screen off the CPU sleeps and the loop dies. `setWakeMode()` alone is dropped when the player is stopped/re-prepared | `setWakeMode(PARTIAL_WAKE_LOCK)` **plus** an explicit non-reference-counted partial wake lock held for the whole playback session |
| Device slept through the loop seam / OEM "sleep policy" killed audio | same wake lock, plus `onCompletion` restart as a second looping mechanism |
| `setLooping(true)` silently ignored by some OEM builds → the file ended once and never restarted | `onCompletion` → `seekTo(0)` → `onSeekComplete` → `start()`, with a 750 ms seek-callback fallback and full re-prepare if seeking throws |
| Seek completion callback is lost after the MP3 reaches its end | a timed seam message starts the already-prepared player even when that callback never arrives |
| Cached duration underestimates a VBR MP3 | duration is refreshed at the expected boundary; elapsed playback time alone never truncates a healthy player |
| Audio server restart (`MEDIA_ERROR_SERVER_DIED`) released the player with no recovery | `onError` → `retryLater()` |
| Process killed by the low-memory killer and never restarted | foreground service + ongoing notification, `START_STICKY`, 5-minute `ELAPSED_REALTIME_WAKEUP` self-restart alarm, `stopWithTask="false"`, `onTaskRemoved` re-arms the alarm |
| Silent stall: player object alive but no samples flowing, `isPlaying()` lying | 2 s watchdog checks actual position progress; `start()` nudge first (gap-free), then re-prepare; a frozen position fails after 10 s |
| Doze/app-standby freezing the process on newer Android | `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` one-tap button, shown only when relevant |

## Full defence-in-depth ladder

```
loop is fine                      → nothing happens (no gap)
native loop ignored, file ends    → seekTo(0) → onSeekComplete → start()
seek callback lost                → timed start of prepared player       (≤ 750 ms)
loop stalled, player usable       → player.start()                       (≤ 2 s)
position frozen                   → revive, then re-prepare               (≤ 10 s freeze)
player broken                     → new MediaPlayer + prepare + start    (≤ 2 s)
prepare failed / file missing     → retry with 3s,10s,30s,1m,3m,10m backoff
service killed, process alive     → START_STICKY redelivers start
process killed                    → RestartScheduler alarm (≤ 5 min) + BootReceiver on next unlock
device rebooted                   → BOOT_COMPLETED / QUICKBOOT / MEDIA_MOUNTED → service
user pressed Stop                 → user_stopped=true, every rung above stands down
```

## Verification on the target device

Run all of these on the real Android 4.0.3 hardware before shipping; emulators do not
reproduce OEM MediaPlayer quirks, USB storage states or the low-memory killer.

| # | Test | Expected |
| --- | --- | --- |
| 1 | Pick a 5–10 min MP3, screen off, leave 30 min | continuous audio; no ANR dialog |
| 2 | Reboot, do not touch the device | audio resumes by itself within ~1 min |
| 3 | Reboot **into** a pulled SD card, re-insert it | audio starts when the card returns |
| 4 | `adb shell dumpsys activity services com.example.mp3looper` while playing | `foregroundId` set, no restart storm |
| 5 | Swipe the app away in Recents | audio continues |
| 6 | `adb shell am force-stop com.example.mp3looper` | audio stops (Android forbids restart after force-stop); tapping the icon restores it |
| 7 | Press **Stop playback**, reboot | stays silent (user intent wins) |
| 8 | Delete the MP3 while playing | UI shows "Saved file is missing", retries back off, no crash |
| 9 | Incoming call / alarm sound | playback resumes automatically afterwards |
| 10 | Overnight (8 h) on a small battery | still looping in the morning |

Useful signals: `adb logcat -s Mp3Looper` (the tag used by every class in the app),
`adb shell dumpsys power | findstr Mp3Looper` for the wake lock, and
`adb shell dumpsys alarm | findstr mp3looper` for the safety-net alarm.

## Known limits (accepted)

- **Force-stop**: from Android 3.1 on, a user force-stop puts the package in a "stopped"
  state where no broadcast reaches it; only opening the app clears it. This is OS policy,
  not a bug — the app self-heals on the next launch.
- **Phone calls**: focus is deliberately taken back, so a call competes with the loop.
  That is the product requirement ("play forever"); change `onAudioFocusChange` if not.
- **Wake lock** = measurable battery drain on a phone. The device is expected to be
  mains-powered; a timeout can be added in `acquireWakeLock()` if that ever changes.
- **Android 11+** restricts raw path reads of shared storage: the picker + permission model
  still works for media files, but the primary target remains Android 4/5 hardware.
- **Non-MP3 containers** are intentionally not offered even if the codec could play them.

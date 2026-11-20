# Documentation

Design and operations notes for **MP3 Looper** — one MP3, played forever, on an
Android 4.0.3 (API 15) device, surviving reboots and screen-off.

| Document | Read it for |
| --- | --- |
| [ARCHITECTURE.md](ARCHITECTURE.md) | What the pieces are, who starts whom, threading model |
| [RELIABILITY.md](RELIABILITY.md) | Every failure mode, its root cause, and the mitigation in code |
| [BUILD.md](BUILD.md) | minSdk/targetSdk/compileSdk decisions, build commands, release checklist |
| [CHANGELOG.md](CHANGELOG.md) | What changed and why, per version |

## Ground rules for changes here

1. **Nothing may run on the main thread that touches storage.** `prepare()`,
   `listFiles()` and `commit()` each caused an "app doesn't open" ANR on this class of
   hardware. Use the existing worker threads.
2. **No MediaPlayer call outside a try/catch.** Legacy OEM players throw
   `IllegalStateException` where the AOSP docs promise they will not; one uncaught
   exception takes the whole process down.
3. **Never `stopSelf()` on a recoverable error.** Retry with backoff instead — after a
   reboot the SD card is frequently not mounted yet, and "give up" looks like a broken app.
4. **Anything newer than API 15 must be gated** by `Build.VERSION.SDK_INT` (and keep
   `lintDebug` at 0 errors: `NewApi` is enabled in `app/build.gradle`).
5. **A manual "Stop" is authoritative**: check `Prefs.isUserStopped()` before restarting
   anything, otherwise the watchdog fights the user.

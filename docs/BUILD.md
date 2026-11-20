# Build & SDK decisions

## SDK matrix (and why it stays like this)

| Setting | Value | Reason |
| --- | --- | --- |
| `minSdk` | **15** | The device is Android 4.0.3 = API 15 (`ICE_CREAM_SANDWICH_MR1`). Anything higher will not install. |
| `compileSdk` | **34** | Cannot be lowered: AGP 8.4.2 compiles and lints against a modern platform jar, the SDK manager no longer ships 15-level platforms, and `Notification.Builder.build()`, `FLAG_IMMUTABLE`, `READ_MEDIA_AUDIO`, `foregroundServiceType`, `Build.VERSION_CODES.S/TIRAMISU` would all stop compiling. `compileSdk` adds **no** runtime requirement — it only supplies headers. |
| `targetSdk` | **34** | Lowering it to 15 would fix nothing and break real things — see below. |
| Java | 1.8 source/target | Required by AGP 8; D8 desugars it for API 15. No `coreLibraryDesugaring` needed (no `java.time`/`java.util.stream` use). |

### "Should we lower target/compile SDK to 15?" — no

1. **Behaviour gates are keyed on the device API level, not on `targetSdk`,** for every
   thing this app touches (foreground service limits, notification channels, runtime
   permissions, scoped storage). On an Android 4.0.3 device the system behaves like
   Android 4.0.3 whichever `targetSdk` is declared, so lowering it buys zero reliability.
2. **Android 14+ refuses to install apps that target below API 23**, and Play requires the
   current target level — a `targetSdk 15` APK would stop being installable anywhere newer,
   which matters because the same APK is useful on spare hardware.
3. The compatibility work that a high `targetSdk` demands is already done, and it is the
   part that actually makes the app robust: `startForegroundService()` on 8+,
   `FLAG_IMMUTABLE` on 12+, notification channel on 8+, runtime storage permission on 6+,
   `READ_MEDIA_AUDIO` on 13+, `foregroundServiceType` + `FOREGROUND_SERVICE_*` permissions,
   battery-optimisation opt-out on 6+. All of it sits behind `Build.VERSION.SDK_INT`
   checks, so API 15 never executes (or resolves) the newer calls.
4. The one genuine effect of a sub-23 `targetSdk` would be "storage permission is granted at
   install time on Android 6+ devices" — the same outcome is obtained honestly by asking at
   runtime, without losing modern-device support.

**Rule:** keep `minSdk 15`, keep `compileSdk`/`targetSdk` on a current level, and bridge
differences with version checks. `lint` with `NewApi` enabled (`app/build.gradle`) is the
guard rail that makes this safe; `lintDebug` must stay at **0 errors**.

## Toolchain

- Gradle wrapper **9.0.0**, Android Gradle Plugin **8.4.2** (see `settings.gradle`,
  `build.gradle`, `gradle/wrapper/gradle-wrapper.properties`).
- **Use JDK 17.** A machine-level Java 26 makes Gradle 9's Groovy scripts fail with
  `Unsupported class file major version 70`. Android Studio already uses `jbr-17`;
  from a shell:

  ```powershell
  $env:JAVA_HOME = 'C:\Users\<you>\.jdks\jbr-17.0.14'
  ```

- `gradle.properties` carries a local HTTP/SOCKS proxy; drop those lines on a network that
  does not need them.
- `local.properties` holds `sdk.dir` and is not versioned.

## Commands

```powershell
# debug APK  -> app/build/outputs/apk/debug/app-debug.apk
.\gradlew.bat :app:assembleDebug

# unsigned release APK -> app/build/outputs/apk/release/app-release-unsigned.apk
.\gradlew.bat :app:assembleRelease

# API-level / manifest audit (must report 0 errors)
.\gradlew.bat :app:lintDebug
# report: app/build/reports/lint-results-debug.{txt,html}
```

Install and smoke-test on the target device:

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
adb shell am start -n com.example.mp3looper/.MainActivity
adb logcat -s Mp3Looper
```

## Release checklist

1. `versionCode`/`versionName` bumped in `app/build.gradle` (an old `versionCode` installs
   over itself but is silently skipped by some OEM package managers).
2. `:app:assembleDebug :app:assembleRelease :app:lintDebug` green, lint at 0 errors.
3. Sign the release APK (Android Studio *Build > Generate Signed Bundle/APK*, or
   `apksigner sign --ks <keystore> app-release-unsigned.apk`).
4. Run the on-device matrix in [RELIABILITY.md](RELIABILITY.md) — especially reboot,
   screen-off-for-30-minutes and pull-the-card. Automated tests cannot cover OEM
   `MediaPlayer` behaviour, so this step is the actual verification.
5. Update [CHANGELOG.md](CHANGELOG.md) with what changed and why.

## Deliberate omissions

- No AppCompat/AndroidX (`android.useAndroidX=false`): `Theme.Holo.Light` + framework
  widgets keep the whole debug APK around 30 KB and avoid multidex on API 15.
- No `MediaBrowser`/`MediaSessionService`: nothing else controls playback; the notification
  opens the activity instead.
- No unit tests: the risk lives entirely in framework/OEM behaviour, not in pure logic. If
  logic grows (path resolution, retry scheduling), add `testImplementation` JUnit for it.

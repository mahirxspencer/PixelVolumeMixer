# PixelVolumeMixer — AI Agent Handoff Context

Use this document as the full context for any model/agent taking over development.
Last updated: 2026-12-14. Base: `origin/master` (tag `v1.0` points at `f964168`).

---

## 1. What this app is

Android app (Kotlin + Jetpack Compose, Material 3) for Google Pixel 9 (Android 15/16/17 era).
It provides **rootless simultaneous per-app media volume control** via **Shizuku**:

- Inspects all active audio streams from a privileged `shell` (UID 2000) process.
- Scales per-app playback volume with `PlayerProxy.setVolume()` — not stream volumes.
- Lets apps mix/overlap audio by disabling `TAKE_AUDIO_FOCUS` via `cmd appops`.
- Provides a floating edge overlay quick-mixer that never pauses the app underneath.

- applicationId: `com.mahirxspencer.pixelvolumemixer`
- minSdk 29, targetSdk 35, compileSdk 37
- Kotlin 2.2.10, AGP 9.5.3, Gradle wrapper 9.6.0 (JDK 25 toolchain pinned in
  `gradle/gradle-daemon-jvm.properties`), Compose BOM 2026.02.01, Material 3,
  Shizuku api/provider 13.1.5, datastore-preferences 1.1.3, hiddenapibypass 6.1.
- `gradle/local.properties` (git-ignored) points the SDK at
  `C:\Users\mahir\AppData\Local\Android\Sdk` — recreate if missing.

---

## 2. IMMUTABLE ARCHITECTURAL RULES (do not violate)

1. **NEVER** move `AudioPlaybackConfiguration` / `PlayerProxy` calls out of the
   privileged `VolumeUserService` (shell UID) process, and **NEVER** replace the
   per-app mixer with `MediaProjection`, `IPlayer.aidl`, or
   `AudioManager.setStreamVolume()`.
   Unprivileged `AudioManager` returns `anonymizedCopy()` configs with
   `uid = -1` / null — that is why the privileged process is required.
2. **NEVER** add `org.lsposed.hiddenapibypass` outside `VolumeUserService` and
   **NEVER** break the `@Keep class VolumeUserService @Keep constructor(context: Context)`.
3. **NEVER** use a translucent `Activity` as a floating mixer overlay. It was
   tested and it pauses Chrome (`onPause()`), killing HTML5/YouTube video.
   Overlays must be `WindowManager` windows with `FLAG_NOT_FOCUSABLE`.

---

## 3. Core (already verified working by the user on a Pixel 9 emulator)

### Shizuku `VolumeUserService` — `VolumeUserService.kt` (runs as shell UID 2000)
- Custom AIDL `IVolumeMixerService` (see §5). Binds via `Shizuku.bindUserService`
  from `VolumeMixerManager` with `version(5)` (bump **every time the AIDL or the
  UserService behaviour changes**, otherwise Shizuku may reuse a stale process).
- Uses `HiddenApiBypass.addHiddenApiExemptions` for
  `Landroid/media/AudioPlaybackConfiguration;` and `Landroid/media/PlayerProxy;`
  (ONLY here).
- Reflection: `AudioPlaybackConfiguration.getClientUid/getPlayerProxy/getPlayerState`
  and `android.media.PlayerProxy.setVolume(float)` (all in `try/catch (Throwable)`).
- `AudioPlaybackCallback` re-applies stored presets on new/restarted players.
- **Perceptual curve `v * v` applied in exactly ONE place**:
  `VolumeUserService.applyVolumeToConfig()` before `PlayerProxy.setVolume()`.
- Groups players by UID; maps UID → package via `PackageManager.getPackagesForUid`.
- Ignores UIDs < 10000 and a system-package exclusion list.
- Audio-focus bypass: `cmd appops set <pkg> TAKE_AUDIO_FOCUS ignore|allow`
  (validated with a regex), and `cmd appops get ...` to query. Turning overlap off
  restores `allow`, never `default`: Android 16 treats a stored `default` as denied,
  which makes a player such as YouTube stop right after it starts. The first connect
  after this update repairs every saved app once; later connects only write apps whose
  overlap is on. `key_overlap_packages` (DataStore string set) remembers every bypass
  request, so an app removed while the service is down is restored on the next connect.
- `RemoteCallbackList<IVolumeMixerCallback>` broadcasts `List<ActiveAudioApp>`
  (parcelable: uid, packageName, appName, activePlayerCount) to all app processes.
- `destroy() = 16777114` (Shizuku lifecycle txn id) kills the process.

### App-side orchestration
- `VolumeMixerManager` (app-process singleton): Shizuku binder/permission handling,
  UserService binding/rebind, preset sync into the UserService on connect,
  `StateFlow`s (`shizukuStatus`, `nowPlayingApps`, `savedAppVolumes`,
  `launchableApps`, `masterVolume`, `masterMaxVolume`, `isBackgroundServiceEnabled`,
  `isFloatingOverlayEnabled`), and all volume/mute/overlap mutations
  (optimistic local update → DataStore write → privileged call on
  `Dispatchers.IO.limitedParallelism(1)`).
- `VolumeMixerViewModel` combines the manager flows into `VolumeMixerUiState`.
- `VolumePreferencesRepository` (DataStore `volume_mixer_prefs`):
  - Per-app keys: `pkg_vol_<pkg>` (Float), `pkg_mute_<pkg>` (Bool),
    `pkg_saved_<pkg>` (Bool = explicitly saved), `pkg_overlap_<pkg>` (Bool).
  - Globals: `key_background_service_enabled` (default true),
    `key_floating_overlay_enabled` (default false), `key_overlap_packages` (string set
    of focus-bypass requests), `key_focus_mode_repaired` (Bool one-time migration flag).
- `InstalledAppsRepository`: launchable apps via
  `<queries>` MAIN/LAUNCHER intent (**no** `QUERY_ALL_PACKAGES`).
- UI (`MainActivity.kt`, single-Activity Compose): Shizuku status card,
  Background service card, **Floating Edge Overlay card**, Now Playing section,
  Saved App Volumes section (with per-app "Allow Overlap / Mixing" switch),
  searchable "+ Add App" bottom-sheet picker.

### Foreground service — `MixerForegroundService.kt`
- `foregroundServiceType="specialUse"` +
  `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` (manifest), `START_STICKY`.
- Channel `channel_pixel_volume_mixer`, id `4040`, "Stop" action
  (`...ACTION_STOP_SERVICE`), content intent → `MainActivity`
  (`FLAG_ACTIVITY_SINGLE_TOP or FLAG_ACTIVITY_CLEAR_TOP`).
- **Hosts the overlay** (§4) and keeps the Shizuku UserService alive.
- Started by `VolumeMixerManager` when Shizuku is connected && background enabled;
  enabling the overlay also force-enables the background service.

---

## 4. Overlay system (current feature, latest commit)

`OverlayController.kt` — pure `WindowManager` + `ComposeView`, no Activity:

- **State 1 — collapsed edge pill:** a 12.dp × 64.dp semi-transparent Material You
  pill (primary @ 72% alpha) docked to the right edge. The window is exactly as wide
  as the pill, so no invisible strip takes touches from the app underneath. Vertical
  drag along the edge (`detectDragGestures`), tap-to-expand (`detectTapGestures`) —
  tap and drag are distinguished by Compose gesture consumption.
- **State 2 — expanded quick-mixer card:** ~330.dp Material 3 `Surface`
  (surfaceContainerHigh, tonal/shadow elevation) with:
  - Master media volume slider + percent (privileged, see below)
  - Now Playing app sliders + mute toggles (from manager `nowPlayingApps`)
  - "All Apps" button → `MainActivity` (`NEW_TASK | SINGLE_TOP`)
  - Collapse button.
- Window params: `TYPE_APPLICATION_OVERLAY`, `PixelFormat.TRANSLUCENT`,
  `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL | FLAG_LAYOUT_IN_SCREEN |
  FLAG_WATCH_OUTSIDE_TOUCH | FLAG_HARDWARE_ACCELERATED`,
  `gravity = TOP or END`, `layoutInDisplayCutoutMode = SHORT_EDGES`.
  Chrome/YouTube stays `RESUMED` because the window never takes focus.
- `MotionEvent.ACTION_OUTSIDE` on the root `FrameLayout` collapses the card
  without interrupting the app underneath.
- **Compose lifecycle inside `WindowManager`:** custom
  `OverlayViewTreeOwner : LifecycleOwner, SavedStateRegistryOwner`
  (`LifecycleRegistry` + `SavedStateRegistryController`, `performRestore(null)`
  before `CREATED`), attached with
  `androidx.lifecycle.setViewTreeLifecycleOwner` /
  `androidx.savedstate.setViewTreeSavedStateRegistryOwner`
  (lifecycle 2.9.x/savedstate 1.3.x — use the **extension functions**,
  the old `ViewTreeLifecycleOwner.set(...)` Java class is hidden).
  Sequence: `onCreate()` → `addView()` → `onStart()`/`onResume()`;
  `onDestroy()` after `removeView()`. `LocalLifecycleOwner` is also provided
  explicitly in the composition; `viewModel()` is never used in the overlay.
- Positioning: y clamped to `statusBarInset + 4dp .. screenHeight -
  navigationInset - height - 4dp` (uses `WindowMetrics` on API 30+, dp fallbacks on 29).
  `refreshMasterVolume()`/`refreshActiveApps()` are called on show/expand.
- Permission + layout robustness: `OverlayController` exposes a single
  `setEnabled(Boolean)` entry point (called by the FGS) that reconciles the window
  against **both** the pref and `Settings.canDrawOverlays()`, watches
  `AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW` so a revoked permission hides the pill
  immediately (and a later grant re-shows it), re-checks on expand, and re-applies
  its geometry on `ComponentCallbacks.onConfigurationChanged` via `relayout()`.
- Hosted by `MixerForegroundService` (created in its `onCreate`, destroyed in
  `onDestroy`); shows only when overlay pref enabled **and**
  `Settings.canDrawOverlays()` passes. Enabling the toggle from MainActivity:
  permission check → `ACTION_MANAGE_OVERLAY_PERMISSION` with
  `package:<applicationId>` URI (fallback to generic page) → enable on grant.
- **Quick Settings tile** (`MixerTileService`): the **Quick Mixer** tile shows or hides
  the pill without opening the app. It reads and writes the same
  `key_floating_overlay_enabled` preference as the in-app switch; the foreground service
  collector adds or removes the window. If the overlay permission is missing when the
  tile is turned on, it enables the setting first, opens this app's "Display over other
  apps" screen, and the existing app-op watcher shows the pill as soon as the user grants
  permission. The tile state and subtitle follow the stored setting ("Overlay on/off"),
  not the window, because the window also needs Shizuku and the FGS.

### Master volume (privileged)
- AIDL: `getMasterVolume()=8`, `getMasterMaxVolume()=9`, `setMasterVolume(int)=10`
  → `AudioManager.get/setStreamVolume(STREAM_MUSIC)` inside `VolumeUserService`.
- `VolumeMixerManager.refreshMasterVolume()` has a `@Volatile
  masterVolumeGeneration` guard so a slow binder read can't overwrite a slider
  value the user just dragged. `startMasterVolumeSync()` polls it every 1.5 s while
  bound so hardware volume keys are reflected (there is no public volume-changed
  callback); `isMasterVolumeAvailable` is true only once the UserService is bound,
  and the slider range is seeded from a local `AudioManager`
  (`getStreamMaxVolume(STREAM_MUSIC)` — read only; writes stay privileged) instead
  of a hardcoded 25.

---

## 5. AIDL contract (`app/src/main/aidl/...`)

```
interface IVolumeMixerService {
    void destroy() = 16777114;                       // Shizuku lifecycle
    List<ActiveAudioApp> getActiveAudioApps() = 1;
    void setUidVolume(int uid, float volume) = 2;
    void setPackageVolume(String packageName, float volume) = 3;
    void registerCallback(IVolumeMixerCallback callback) = 4;
    void unregisterCallback(IVolumeMixerCallback callback) = 5;
    boolean setIgnoreAudioFocus(String packageName, boolean ignore) = 6;
    boolean isAudioFocusIgnored(String packageName) = 7;
    int getMasterVolume() = 8;
    int getMasterMaxVolume() = 9;
    void setMasterVolume(int index) = 10;
}
interface IVolumeMixerCallback { oneway void onActiveAudioAppsChanged(in List<ActiveAudioApp> apps); }
parcelable ActiveAudioApp;
```

Keep txn ids stable; **bump `userServiceArgs.version(...)` in `VolumeMixerManager`
whenever this AIDL changes or the UserService behaviour changes** (currently `5`).
`app/src/main/keepRules/rules.keep` keeps `VolumeUserService.<init>(Context)`,
the AIDL stubs, and `ActiveAudioApp` (AGP auto-picks up `src/main/keepRules`).

---

## 6. File map

```
app/src/main/java/com/mahirxspencer/pixelvolumemixer/
  MainActivity.kt                 Compose UI (status/service/overlay cards, mixer lists, app picker)
  MixerForegroundService.kt       FGS hosting UserService binding + OverlayController
  OverlayController.kt            two-state WindowManager overlay (pill + quick-mixer card)
  MixerTileService.kt             Quick Settings tile that shows/hides the pill
  VolumeMixerManager.kt           Shizuku binding + all privileged calls + flows
  VolumeMixerViewModel.kt         UiState + ShizukuConnectionStatus enum + AppVolumeItem
  VolumeUserService.kt            privileged shell-UID service (AIDL impl, reflection)
  VolumePreferencesRepository.kt  DataStore (presets, background toggle, overlay toggle)
  InstalledAppsRepository.kt      launchable apps for the picker
  InstalledAppInfo.kt             picker row model
  ActiveAudioApp.kt               Parcelable payload across AIDL
  SavedAppVolumeItem.kt           saved-app row model
  ui/theme/*                      Material You theme (dynamic color on 12+)
app/src/main/aidl/...              IVolumeMixerService / IVolumeMixerCallback / ActiveAudioApp
app/src/main/keepRules/rules.keep  R8 keep rules for UserService + AIDL stubs
.gitignore                         comprehensive (build/, .idea/, local.properties, apks, ...)
README.md                          user-facing docs (features, setup, architecture, limits)
LICENSE                            MIT
.github/workflows/ci.yml           CI: debug + release build, unit tests, lint
docs/screenshots/*.png             main screen + quick mixer, used by README.md
signing.properties                 release signing (ignored): keystore path + passwords
keystore/*.jks                     release keystore (ignored); back it up, never commit it
local.properties                   SDK path (ignored; recreate per machine)
```

Note: `.idea/` is untracked+ignored; there are example `ExampleUnitTest.kt` /
`ExampleInstrumentedTest.kt` placeholders in the standard template locations.

---

## 7. Git / environment state

- Remote: `https://github.com/mahirxspencer/PixelVolumeMixer.git`, branch `master`.
- Pushed state: run `git log -1 --oneline origin/master`. This doc does not track
  the hash, so check the remote instead of trusting a hash written here.
- Release builds: `./gradlew assembleRelease` signs with
  `keystore/pixelvolumemixer-release.jks` through `signing.properties` (both git-ignored and
  only on this machine). Back both files up: without the key, later releases cannot update
  the app in place. R8 stays off for release, so the shipped code matches the tested debug
  build; the APK is about 23.5 MB.
- GitHub Release `v1.0` carries `PixelVolumeMixer-1.0.apk` (signed, versionCode 1). To ship
  the next version, bump `versionCode`/`versionName` in `app/build.gradle.kts`, tag
  `v<version>`, and attach the new APK.
- CI: `.github/workflows/ci.yml` runs on every push to `master`, on every pull request and
  on manual dispatch. It uses `ubuntu-24.04` with Temurin JDK 25 and
  `gradle/actions/setup-gradle`, then runs `assembleDebug assembleRelease testDebugUnitTest
  lintDebug`. The release APK is unsigned there because `signing.properties` stays local.
  `gradlew` is tracked as executable (`100755`) so Linux runners can run it.
- Check `git status` for the working-tree state; `.idea/` is ignored.
- Windows dev machine; the OpenCode shell (pwsh) occasionally fails to spawn with
  "Access is denied" — simply retry the command if that happens.

---

## 8. Verification status

- **2026-12-02 (crash report):** the user's logcat showed a FATAL
  `IllegalStateException: ViewTreeLifecycleOwner not found from
  android.widget.FrameLayout` from `WindowRecomposer_androidKt` while the overlay window was
  attaching. The overlay root view now gets the owners too (see §10). Re-verified with
  `./gradlew assembleDebug` ✅; the runtime re-check is still pending — no device/emulator is
  attached and `emulator -list-avds` is empty on this machine.
- **2026-12-02:** the §10 fixes listed below were verified with
  `./gradlew assembleDebug` ✅ and `./gradlew lintDebug` ✅ (no new warnings).
  Their runtime behaviour on a device is **not** verified — no device/emulator was
  attached.

- **2026-12-10 (audio focus):** overlap-off restores `allow`, the first connect repairs
  saved apps once, and `key_overlap_packages` restores focus for apps removed while the
  service was down. `userServiceArgs.version` is `5` so the old shell process is replaced.
  `./gradlew assembleDebug` ✅. Runtime still unverified here (no device attached).
- **2026-12-10 (overlay runtime):** the user confirmed on the phone that the edge pill
  shows, so the 2026-12-02 `ViewTreeLifecycleOwner` crash is fixed. The user also said
  the pill was too hard to grab, so the visible pill is now 12.dp and the window 48.dp.
- **2026-12-13 (overlay, screenshots):** phone screenshots show the edge pill on the right
  and the Quick Mixer open over a YouTube video in Chrome, so the pill draws and a tap
  opens the mixer. The build used is not recorded, and drag plus edge taps are still
  unchecked. The shots are in `docs/screenshots/` and lead the README.
- **2026-12-13 (release APK):** `./gradlew assembleRelease` ✅ (signed, 23.5 MB, R8 off).
  `apksigner verify` passes with APK Signature Scheme v2, RSA 3072, CN=PixelVolumeMixer.
  `aapt2 dump badging` shows `versionCode 1`, `versionName 1.0`, minSdk 29. Not yet installed
  on the phone; the debug build must be uninstalled first because the keys differ.
- **2026-12-13 (CI):** `.github/workflows/ci.yml` ran green on push `17a6d24`
  ([run 49081330246](https://github.com/mahirxspencer/PixelVolumeMixer/actions/runs/49081330246)):
  checkout, JDK 25, Gradle setup and the `assembleDebug assembleRelease testDebugUnitTest lintDebug`
  step all passed on `ubuntu-24.04`. The same command passed locally (`BUILD SUCCESSFUL in 1m 44s`).
- **2026-12-14 (pill window, Quick Settings tile):** the collapsed window is now only the
  visible 12.dp pill (the invisible 48.dp grab strip is gone), and the **Quick Mixer**
  Quick Settings tile (`MixerTileService`) shows or hides the pill without opening the
  app. `./gradlew assembleDebug` ✅ and `./gradlew lintDebug` ✅ (no new warnings).
  Phone runtime check of the tile and of edge touches in apps is still open.
- `./gradlew assembleDebug` ✅ (APK: `app/build/outputs/apk/debug/app-debug.apk`)
- `./gradlew lintDebug` ✅ (remaining warnings are pre-existing: OldTargetApi,
  PrivateApi reflection in UserService, unused template colors, dependency bumps)
- `./gradlew testDebugUnitTest` ✅ (template tests only)
- **Runtime overlay behavior:** the pill and tap-to-open are confirmed on the phone (see
  the 2026-12-10 and 2026-12-13 entries above); drag and taps near the screen edge are
  still open. The signed release APK has not been launched on a device yet.

---

## 9. Emulator test recipe (Pixel 9 AVD, API 35 "Google APIs" — no Play)

1. Install Shizuku APK; enable Developer options + **Wireless debugging**.
2. Start Shizuku: `adb shell sh /sdcard/Android/data/moe.shizuku.privileged.api/start.sh`
   (re-run after every emulator reboot).
3. Install app (Run ▶ or `adb install app\build\outputs\apk\debug\app-debug.apk`).
4. In-app: grant Shizuku permission → enable Background Mixer Service →
   enable Floating Edge Overlay → grant "Display over other apps" in the opened
   settings page (or `adb shell appops set com.mahirxspencer.pixelvolumemixer SYSTEM_ALERT_WINDOW allow`).
5. Play YouTube in Chrome, then verify: pill drag; tap-to-expand; master slider
   moves emulator media volume (`adb shell media volume --stream 3 --get`);
   app slider/mute changes volume; outside tap collapses the card; Chrome stays
   `RESUMED` and never pauses; "All Apps" opens MainActivity.
6. Tip: switch the emulator to 3-button navigation if the right-edge back swipe
   competes with the 12dp pill.

---

## 10. Known limitations / suggested next steps

### Fixed on 2026-12-14

- Removed the invisible grab strip: the collapsed window is now exactly the visible
  12.dp pill, so edge touches to its left reach the app underneath.
- Added the **Quick Mixer** Quick Settings tile (`MixerTileService`) to hide and show
  the pill without opening the app.

### Fixed on 2026-12-10

- Turning "Allow Overlap / Mixing" off restores `TAKE_AUDIO_FOCUS` to `allow` (it wrote
  `default`, which Android 16 treats as a denied focus request, so YouTube kept stopping
  immediately even after the switch went off). The first connect after this update
  repairs every saved app once; `key_overlap_packages` remembers bypass requests so a
  saved app removed while the service is down is restored on the next connect. The
  switch copy now warns that apps which need audio focus can stop playing.

- The collapsed edge pill was too hard to grab (user report). Its visible width is now
  12.dp and the window 48.dp, so a vertical drag can start well inside the screen edge.
  The 2026-12-13 screenshots confirm the pill draws and a tap opens the mixer; drag and
  edge taps are still unchecked.

### Fixed on 2026-12-02

- Overlay permission revocation is now actively detected (app-op watcher above).
- The Floating Edge Overlay card is always rendered in MainActivity — it only needs
  the overlay permission + the FGS, not a live Shizuku connection — and its copy
  says when the pill will actually appear.
- Master volume follows hardware volume keys (`startMasterVolumeSync()`); the overlay
  slider is disabled with "Waiting for the mixer service…" while unavailable instead
  of silently writing a local-only no-op.
- Master slider range is seeded from `AudioManager` instead of a default of 25.
- Rotation / density changes re-apply the overlay geometry immediately.
- The overlay window no longer crashes with `ViewTreeLifecycleOwner not found from
  android.widget.FrameLayout` when the pill is added: the window's root `FrameLayout` carries
  the view-tree lifecycle / saved-state owners in addition to the `ComposeView`.

### Still open

- Overlay appears only while the FGS is alive; if the user disables the
  Background Mixer Service the overlay disappears (pref stays on and returns
  when the service restarts).
- Possible UX work: master mute toggle, app icons in overlay rows, animation on
  expand/collapse, hiding overlay on lock screen.
- "Allow Overlap / Mixing" is a trade-off by design: an app whose `TAKE_AUDIO_FOCUS`
  is `ignore` cannot get focus, so a player that requires it (YouTube) stops. The
  switch warns about it; no app-op mixes audio and still grants focus.

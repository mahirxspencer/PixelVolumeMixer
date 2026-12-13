# PixelVolumeMixer

Per-app media volume control for Android, with a floating overlay pill. No root needed: it uses [Shizuku](https://shizuku.rikka.app/) to reach the hidden audio APIs.

Android has one media volume for all apps. PixelVolumeMixer lets you set the volume of each app on its own, so you can keep music quiet while a video stays loud, or mute one game without touching the rest.

## Screenshots

<p align="center">
  <img src="docs/screenshots/quick-mixer.png" width="300" alt="Quick Mixer open over a YouTube video in Chrome: master media at 100%, Chrome at 63%." />
  <img src="docs/screenshots/home.png" width="300" alt="Main screen: Chrome saved at 63% volume, with the floating pill on the right edge." />
</p>

## Features

- **Per-app volume** — set and mute the media volume of each app independently.
- **Floating pill** — a small, draggable overlay on the right edge. Tap it to open a quick mixer over any app. The window never takes focus, so the video or game under it keeps playing.
- **Saved apps** — pinned apps keep their volume across restarts.
- **Audio mixing (optional)** — let two apps play at once by turning off `TAKE_AUDIO_FOCUS` for a chosen app.
- **Material You UI** — Jetpack Compose with dynamic color on Android 12 and newer.

## Requirements

- Android 10 (API 29) or newer.
- [Shizuku](https://shizuku.rikka.app/) running on the device. Start Shizuku with wireless debugging (Android 11 or newer), ADB from a computer, or root.
- Permission to draw over other apps, for the pill.

The mixer is tested on a Pixel 9 with Android 16.

## Build and install

```bash
git clone https://github.com/mahirxspencer/PixelVolumeMixer.git
cd PixelVolumeMixer
./gradlew assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

On Windows, use `gradlew.bat assembleDebug`.

The build needs JDK 17 or newer and Android SDK 37. If Gradle cannot find the SDK, create `local.properties` with `sdk.dir=<your SDK path>`.

## Use

1. Install and start Shizuku on the device.
2. Open PixelVolumeMixer and grant Shizuku access.
3. Turn on **Background Mixer Service**.
4. Add apps with **+ Add App** and set their volume.
5. Turn on **Floating Edge Overlay** and grant the overlay permission. The pill appears on the right edge. Drag it up or down, and tap it to open the mixer.

## How it works

- The app binds a small **user service** through Shizuku. The service runs in a shell-level process (UID 2000) and implements a custom AIDL interface.
- The service lists `AudioPlaybackConfiguration` objects and calls the hidden `PlayerProxy.setVolume()` for each player. An unprivileged app only sees anonymized configurations, so this step needs the privileged process.
- Per-app audio focus uses `cmd appops set <package> TAKE_AUDIO_FOCUS ignore|allow`.
- The overlay is a `WindowManager` window with `FLAG_NOT_FOCUSABLE`, not an Activity. The app underneath stays resumed.
- Stack: Kotlin, Jetpack Compose, Material 3, DataStore.

Code map: `VolumeUserService` (privileged audio work), `VolumeMixerManager` (Shizuku binding and state), `OverlayController` (pill and quick mixer), `MainActivity` (Compose UI).

## Limits

- An app that requires audio focus stops when its focus is set to `ignore`. The overlap switch is a trade-off by design.
- Shizuku must be running. If it stops, the mixer stops until it comes back.
- Per-app volume works on players that expose a `PlayerProxy`.

## License

MIT — see [LICENSE](LICENSE).

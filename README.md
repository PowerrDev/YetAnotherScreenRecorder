# Android Screen Recorder

A lightweight screen recorder for Android 10+ with a One UI (Samsung SESL) look.
I built this because I am tired of downloading a screen recorder and it being **full of ads.**

## Features

- H.264 video capture via `MediaProjection`, capped at 1080p on the short side
- Audio: none, device media (playback capture), or media + microphone mixed into AAC
- Saves straight to `DCIM/Screen recordings` through MediaStore — no storage permission
- Optional "Show taps and touches" overlay during recording
- Foreground service with a Stop action in the notification

## Requirements

- Android 10 (API 29) or newer
- JDK 17 and the Android SDK (compile SDK 34)

## Build

```sh
./gradlew assembleDebug        # debug APK
./gradlew assembleRelease      # minified, resource-shrunk release APK
```

### Release signing

Copy `keystore.properties.example` to `keystore.properties` and fill in your keystore
details, or set `RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS` and
`RELEASE_KEY_PASSWORD` in the environment. Without either, release builds fall back to the
debug key and must not be distributed.

### Show taps and touches

This toggles a system setting and needs a permission that can only be granted over adb:

```sh
adb shell pm grant com.power.screenrecorder android.permission.WRITE_SECURE_SETTINGS
```

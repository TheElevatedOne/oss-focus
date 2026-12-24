# OSS Focus

![Static Badge](https://img.shields.io/badge/CLAUDE-VIBECODED?style=for-the-badge&logo=claude&label=VIBECODED&labelColor=%23333333&color=%23de7356)

<p align="center"><img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" alt="OSS Focus app icon" width="128"></p>

A camera app for Android that asks the phone for the most it can do and lets you cap it: every lens, the largest photo
and video sizes, the highest frame rates, RAW, HDR and the phone maker's own processing where other apps may use it.
It has no internet permission, no ads and no tracking.

> [!IMPORTANT]
> This is an alpha. It has been run on an emulator and on one phone, a Xiaomi 15T Pro. Much of it has not been seen
> working on other phones yet. If something fails on yours, a [report](#getting-your-phone-supported) shows why.

![Photo mode, Pro mode, the menu behind the arrow, the panorama kinds and the settings, taken on the emulator](docs/screenshots/overview.webp)

## Sections

- **[Features](#features)**
- **[Requirements](#requirements)**
- **[Install](#install)**
- **[Using it](#using-it)**
- **[Getting your phone supported](#getting-your-phone-supported)**
- **[Permissions](#permissions)**
- **[Known limitations](#known-limitations)**
- **[Building](#building)**
- **[Documentation](#documentation)**
- **[License](#license)**

## Features

- **14 modes**: Photo, Video, Pro, Night, Portrait, Hi-Res, Slow-mo, Time-lapse, Long exposure, Street, Panorama,
  Documents, Moon and Dual view. The order of the mode bar is yours.
- **Every lens**: one zoom control across all of them, as a slider or a wheel. Hold a lens button down and the app
  stays on that lens. Zoom goes to the camera's own limit, 100× or 200×.
- **Photo formats**: JPEG, HEIC, Ultra HDR, lossless PNG and RAW (DNG). RAW comes from the lens you are zoomed to, can
  be cropped to the zoom and can be merged from several frames.
- **Hi-Res**: the full sensor where the camera gives it to other apps. Where it does not, the app builds the larger
  picture from several frames.
- **Night**: the maker's night mode, or the app's own stack on lenses without one. *Stars* lays up to four minutes of
  long exposures on each other.
- **Panoramas**: a sweep to any of four sides, a 360° Photo Sphere, a wide angle picture and a fisheye.
- **Video**: up to the largest size and frame rate of the phone, HEVC, HDR (HLG, HDR10, HDR10+, Dolby Vision), a flat
  profile with a viewing table, horizon lock, auto framing, a teleprompter, and sound that follows the zoom.
- **Hold to record**: a tap starts and stops a video; held down, the button films until you let go, and sliding off it
  zooms.
- **Aids**: focus peaking, zebra, histogram, waveform, grid, level, tracking focus, and marks on faces and eyes.
- **Also**: motion photos, burst, intervalometer, tilt-shift, looks, watermark, QR codes, a movable shutter button and a
  shutter that listens for a clap.

The full list, next to what the camera apps of Xiaomi, Oppo, Samsung and Google offer, is in
[docs/FEATURES.md](docs/FEATURES.md).

## Requirements

- Android 8.0 (API 26) or newer
- What a mode can do depends on what your phone's camera gives to other apps. **Settings → This phone** lists it.

## Install

The app is in my own F-Droid repository, not on f-droid.org.

1. In the F-Droid app open **Settings → Repositories → +** and add the address shown at
   [droid.elevated.red](https://droid.elevated.red).
2. Install **OSS Focus**. Updates then arrive like those of any other app.

Or download the APK from the [latest release][releases] and open it on the phone. Both are the same file, so either one
updates the other.

## Using it

| To do this | Do that |
|---|---|
| See every quick setting | Tap the arrow in the middle of the top bar |
| Choose what sits on the top bar | **Settings → Top bar and menu** |
| Stay on one lens | Hold its lens button down |
| Put your most used modes first | **Settings → Camera modes** |
| Save space or battery | **Settings → Limits** caps sizes, frame rates and processing |
| Find a setting | The search field on the first page of the settings |
| Go back to plain, safe settings | **Settings → Device support → Compatibility mode** |

Everything runs at the most the phone gives until you cap it.

## Getting your phone supported

Phone makers keep lenses and sensor modes from other apps, each in their own way. A *device profile* tells the app what
a phone needs. Profiles for these phones are included:

| State | Phones |
|---|---|
| Confirmed on the phone | Xiaomi 15T Pro |
| Drafts from data sheets, not tried yet | Pixel 7, 8 and 9 · Galaxy S23, S23 Ultra, S24, S24 Ultra, A54 and A55 · OnePlus 11 and 12 · Realme GT5 Pro · Oppo Find X7 Ultra · Xiaomi 14, 13T Pro and 14T Pro · Redmi Note 13 Pro 5G · Poco X6 5G, X6 Pro and F6 |

To help with another phone:

1. Open **Settings → Device support** and tap **Run the active test**. It opens every camera and takes about a minute.
   Nothing is saved to the gallery.
2. Tap **Run the feature hunt** with the phone pointed at something detailed and well lit. It tries the makers' own ways
   to full sensor photos and higher frame rates, and keeps what works.
3. Tap **Share the report** and attach the zip to an [issue][issues]. It holds the test results, your settings and the
   app's log. It has no photos and no location.

[docs/PROFILES.md](docs/PROFILES.md) describes the profile format. **Import a profile** on the same page tries one
without rebuilding the app.

## Permissions

| Permission | What for |
|---|---|
| Camera | The app itself |
| Microphone | Sound in videos, and the shutter that listens for a clap |
| Location | GPS coordinates in photos and videos, when you turn on **Save location** |
| Storage | Saving photos, on Android 9 and older only |
| Vibration | Feedback on the shutter and the controls |

There is no internet permission, so nothing can leave the phone on its own.

## Known limitations

- The makers' ways to full sensor photos and high frame rates are read from their own camera apps. Which of them work
  has to be found out on each phone.
- A thing close to the camera can be cut or doubled in a panorama when the phone moved between frames.
- Portrait blur in video works only through the maker's own controls (Xiaomi so far). The app does not blur a video's
  background itself.
- There is no palm or smile shutter, no ID photo mode and no online look-up.

## Building

You need a JDK, the Android SDK with platform 37, NDK 28.2.13676358 and CMake 3.22.1.

```sh
./gradlew testDebugUnitTest   # unit tests
./gradlew assembleDebug       # app/build/outputs/apk/debug/, installs next to a release as red.elevated.ossfocus.debug
./gradlew assembleRelease     # app/build/outputs/apk/release/
```

The release APK is signed with your machine's debug key. To use your own, set `OSSFOCUS_KEYSTORE`,
`OSSFOCUS_KEYSTORE_PASSWORD`, `OSSFOCUS_KEY_ALIAS` and `OSSFOCUS_KEY_PASSWORD`, or put `storeFile`, `storePassword`,
`keyAlias` and `keyPassword` in `~/.android/oss-focus/release.properties`. An APK signed with another key does not
install over a release from this page.

## Documentation

- [docs/FEATURES.md](docs/FEATURES.md): every feature and its state
- [docs/PROFILES.md](docs/PROFILES.md): device profiles and recipes
- [CHANGELOG.md](CHANGELOG.md): what changed in each version

## License

GPL-3.0-or-later, see [LICENSE](LICENSE). The app is not affiliated with any phone maker.

[releases]: https://github.com/TheElevatedOne/oss-focus/releases/latest
[issues]: https://github.com/TheElevatedOne/oss-focus/issues

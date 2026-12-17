# JD10 Cam

Camera apps from Fundación JD10 that stream a phone's or tablet's camera over the local network
as an NDI® source:

- **Android** (`android/`): tested on Pixel 7a and Pixel 10
- **iOS / iPadOS** (`ios/`): iPhone and iPad, iOS 17+

Each source is named `DEVICE (label)`. The device part is the model and never changes
(`PIXEL-10`, `IPHONE-12-PRO`); the label defaults to the model and can be renamed in the app
(**Name ✎**), e.g. `PIXEL-10 (Stage Left)`, so several devices of the same model stay distinct.

NDI® is a registered trademark of Vizrt NDI AB. These apps use the NDI® SDK;
learn more about NDI® at [https://ndi.video/](https://ndi.video/).

## Getting the NDI® SDK

The NDI SDK is **not** included in this repository. Download it from NDI and accept the
NDI SDK License Agreement with:

```sh
scripts/fetch_ndi_sdk.sh android   # Android SDK -> android/app/src/main/cpp/ndi
scripts/fetch_ndi_sdk.sh apple     # Apple SDK (macOS only, ~470 MB) -> ios/NDI
scripts/fetch_ndi_sdk.sh all
```

The script asks you to confirm that you accept the license (or pass `--accept-license`).
A copy of the license is saved to `third_party/`.

## Android

Requirements: Android Studio (or its JDK), Android SDK 36, NDK 27, CMake 3.22.

```sh
cd android
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

With several phones connected: `adb -s <serial> install -r ...` (`adb devices` lists serials).

## iOS / iPadOS

Requirements: Xcode 26, iOS 17 or later.

1. `cp ios/Config/Local.xcconfig.example ios/Config/Local.xcconfig` and set your
   `DEVELOPMENT_TEAM` (a free personal team works; apps then need re-installing every 7 days).
2. Open `ios/JD10Cam.xcodeproj`, pick your device and press Run. Or from the command line:

```sh
cd ios
xcodebuild -project JD10Cam.xcodeproj -scheme JD10Cam -destination 'generic/platform=iOS' \
  -derivedDataPath build -allowProvisioningUpdates build
xcrun devicectl device install app --device <device-id> build/Build/Products/Debug-iphoneos/JD10Cam.app
```

The first launch asks for camera and local-network access (both needed). The microphone is
only requested if you turn audio on. Only real devices are supported (the NDI library has no
Apple Silicon simulator build).

## Controls (both apps)

| Control | What it does |
|---|---|
| ● LIVE / ■ STOPPED | **Hold 1 s** to stop NDI (receivers get black frames, then the source goes away) or to start it again. A tap does nothing. NDI starts automatically when the app opens. |
| Zoom rocker (right edge) | Touch anywhere on it and push up (T) or down (W); the further you push, the faster it zooms. Springs back and stops on release. The amber mark shows where you are in the zoom range. |
| 5× / 2× / 1× | Glide smoothly to a preset. Double-tapping the picture glides back to 1×. |
| Pinch / tap | Pinch zooms, a tap focuses there. |
| Resolution ▾ | 720p (default), 1080p, 4K, as the camera offers. Full-bandwidth NDI is ~2.25× the bitrate of 720p at 1080p and ~9× at 4K. |
| fps ▾ | 30 or 60, when the camera supports 60. |
| Lens ▾ | **Main** keeps to the main lens (no lens switching, so no colour or framing jumps). **All** allows ultrawide ... tele. |
| WB ▾ | White balance. A preset (Daylight, Cloudy, Tungsten, Fluorescent) gives constant colour from the first frame; Lock freezes the current auto value. |
| Camera ▾ | Back or front. |
| Zoom speed ▾ | Rocker speed at full push: Slow, Normal, Fast. |
| Audio ▾ | **Off by default** (no audio is sent). On: the microphone goes into the NDI stream; the status shows the mic level. |
| Name ✎ | Rename the source label: `DEVICE (label)`. Useful with several devices of the same model. |
| ⓘ About · NDI® | NDI® attribution and link. |
| Enable auto-restart (Android) | Opens the "Display over other apps" setting, which lets the app relaunch itself after a crash. |

Settings are remembered between launches.

## Reliability

- The NDI source name is fixed, so receivers reconnect to it after a restart.
- When Wi-Fi/Ethernet comes back after a drop, or the device joins a different network, the
  sender is recreated once (same name, usually the same port) so it re-announces itself and
  opens fresh connections. Mobile data alone is ignored.
- Receivers recover on their own, but not instantly: when Wi-Fi drops, the phone's connections
  are torn down while the link is down, so a receiver sits on a dead connection (showing the last
  frame) until its NDI library times out. Measured on 2026-12-13 after a 6 s Wi-Fi drop: OBS
  reconnected ~40 s after Wi-Fi returned. To get the picture back immediately, toggle the OBS
  source's visibility (or open its properties and press OK).
- Android: camera errors trigger an automatic rebind; Java crashes relaunch the app (needs the
  permission above). iOS: the sender is released in the background and recreated when the app
  returns, as NDI recommends.

## Bandwidth

Every receiver pulls its own full-bandwidth copy over Wi-Fi (about 50–60 Mbit/s each at 720p30).
With several receivers, route the device into one machine (e.g. OBS/vMix) and redistribute from there.

## Testing from the Mac

`tools/ndi_probe.c` lists NDI sources and measures a stream (uses the macOS NDI runtime in
/usr/local/lib, from NDI Tools or the NDI SDK for Apple):

```sh
cc -O2 -I android/app/src/main/cpp/ndi/include tools/ndi_probe.c -L/usr/local/lib -lndi -Wl,-rpath,/usr/local/lib -o build/ndi_probe
./build/ndi_probe                         # list sources
./build/ndi_probe "PIXEL-10" 10           # receive for 10 s: resolution, fps, audio frames
./build/ndi_probe "PIXEL-10" 60 watch     # per-second fps / connections / luma, like a long-lived receiver
```

## License

The code in this repository is © Fundación JD10. The NDI® SDK is licensed separately by
Vizrt NDI AB under the NDI SDK License Agreement and is downloaded by `scripts/fetch_ndi_sdk.sh`.

# LensLink · Android Wi-Fi Webcam for Windows

LensLink turns an Android phone into a wireless webcam for Windows over your local Wi-Fi. The Android app uses Camera2 and hardware H.264. The Windows receiver offers live preview and publishes a virtual camera called **LensLink Camera**, which you can select in apps such as OBS Studio and Discord. Pairing is confirmed on both devices, and video stays on your local network.

[Download LensLink for Windows and Android](https://github.com/parranoic/LensLink/releases/latest)

The Android **Pro** button opens the connected lens’s camera controls. On Windows, expand **Camera controls** in the sidebar and use **Monitor** above the preview for optional guides and exposure tools. See the [v2 release notes](docs/Release-Notes.md), [device diagnostics](docs/Device-Diagnostics.md), and [v1 checkpoint and architecture](docs/Architecture.md).

## Screenshots

| Windows receiver | Android app |
| --- | --- |
| ![LensLink for Windows showing the camera preview, phone connection controls, and virtual camera status](assets/screenshots/windows-receiver.png) | <img src="assets/screenshots/android-camera.png" alt="LensLink for Android showing the camera preview and streaming controls" width="270"> |

## Install

1. Extract the Windows ZIP into a folder you can keep. Open **LensLink.exe** and choose **Install camera**.
2. Install **LensLink.apk** on the phone. Connect the phone to the PC’s local network over Wi-Fi.
3. On the phone, tap **Start streaming**. Select the phone in Windows and click **Connect**, or enter the IPv4 address shown on the phone.
4. Enter the phone’s pairing code on Windows and tap **Allow** on the phone. Select **LensLink Camera** in your video app. Windows 11 may display **LensLink Camera (Windows Virtual Camera)**.

See [installation](docs/Installation.md), [troubleshooting](docs/Troubleshooting.md), [test results](docs/Test-Report.md), and [known limitations](docs/Known-Limitations.md).

## Tested devices

The Galaxy S7 Edge, Note10+ 5G, S24 Ultra, and Tab S7 FE each delivered live video to LensLink Camera on Windows. The Galaxy A56 and Z Fold3 were also tested with the Windows receiver. See the [compatibility matrix](docs/Compatibility-Matrix.md) for what was verified on each model.

## Build

Use JDK 21, the Android SDK with API 37, .NET SDK 10, Visual Studio 2022 C++ tools for x64 and x86, Windows SDK 10.0.22621 or later, and CMake. The scripts use installed tools and keep build products inside the project.

Run `scripts/Build-All.bat` from the source checkout. Individual PowerShell entry points build Android, Windows, and the camera DLLs. `scripts/Package-Release.ps1` assembles the Windows ZIP and checksums for both downloads. `tests/Test-WindowsPipeline.ps1` uses FFmpeg for synthetic input during development.

For a reproducible APK signing identity, set `LENSLINK_KEYSTORE`, `LENSLINK_KEY_ALIAS`, `LENSLINK_STORE_PASSWORD`, and `LENSLINK_KEY_PASSWORD`. On this Windows workspace the build can instead create a reusable local signing identity in `.tools/signing`, with its password protected for the current Windows user. Back up the signing identity separately to publish compatible Android updates.

See [dependency licensing](THIRD_PARTY_NOTICES.md) and the [network protocol](shared/Protocol.md).

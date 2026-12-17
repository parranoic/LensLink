# Android diagnostics

Run `scripts/Test-AndroidDevice.bat` to choose an authorized ADB device. You can also run `scripts/Test-AndroidDevice.ps1 -DeviceModel SM-G935F -Screenshot` or pass `-Serial` to distinguish identical devices. Keep the device unlocked during the hardware probe.

The script uses the separate LensLink Diagnostics APK. Place `LensLink-Diagnostics.apk` in `releases` or pass its path with `-DiagnosticApk`. In a development checkout the script can build the APK using Gradle. Diagnostic installation leaves the production app and settings in place. Pass `-InstallRelease` to update the production APK in place using the existing signing identity.

Use `-CameraId` and `-Mode` to probe a reported camera and video mode. Use `-Front` for the default front-facing camera or `-SkipCapture` to export capabilities alone. The mode ID is in `supported-video-modes.json`, for example `1920x1080:30-30`. A successful local encoder probe does not validate network streaming.

Reports are grouped under `diagnostics/<model>/Android-<version>/`. They include Camera2 and encoder capabilities, the actual camera ID and measured local encoder FPS, selected application logs, and an optional screenshot of the diagnostic screen. Reports exclude pairing tokens, device serials, Wi-Fi addresses, and private settings. The matrix script consolidates reports into `diagnostics/Compatibility-Matrix.csv`.

# LensLink v2

## 2.0.4

- The Windows sidebar widens with the window. The device list grows with its contents and has a compact empty state.
- The Android APK has the matching release version so it remains available through the update checker.

## 2.0.3

- Windows finds phones automatically on the local network. **Scan** refreshes the list immediately, and **Use IP** is still available.
- Added Windows tooltips, including when to install or repair the virtual camera. **Connect** is green and **Disconnect** is red.
- **Settings → Check for updates** on Windows and **Settings → Updates** on Android check GitHub for the latest release and open the downloads in your browser.

## 2.0.2

- Refreshed the Android and Windows layouts. Windows follows the system theme, including the Monitor menu and camera settings, and has a LensLink app icon.
- The resolution picker shows supported standard presets from 480p to 4K.
- White balance offers a Kelvin slider on lenses with native Camera2 color-temperature control.
- Exiting LensLink with Android Back or dismissing it from Recents stops streaming and releases camera and power resources. The Home button keeps a stream running.
- Windows camera setup appears near the top of the receiver. The Windows ZIP includes its runtime, and the release page offers one Windows download and one Android download.

See the [device test results](Test-Report.md).

## 2.0.1

The Windows receiver flushes its existing decoder at the next keyframe after a queue drop. Automatic Android recovery stays at or below 1080p and leaves the saved manual mode intact. The S24 Ultra passed live Wi-Fi playback and Windows virtual camera capture.

## 2.0

The Android app has a capability-driven Pro panel with native video modes, lens selection, exposure, white balance, focus, zoom, stabilization, lighting, and processing controls. The layout uses the available window instead of the model name. On supported foldables it uses Jetpack WindowManager to keep controls clear of the hinge.

Windows adds remote Pro controls, receiver drop statistics, phone telemetry, and optional preview guides, a histogram, zebras, and focus peaking. Presets are stored per camera on the phone and can be managed from either app. The existing virtual camera still publishes a stable 1080p30 canvas as input quality changes.

See the [test report](Test-Report.md), [compatibility matrix](Compatibility-Matrix.md), [diagnostic instructions](Device-Diagnostics.md), and [limitations](Known-Limitations.md).

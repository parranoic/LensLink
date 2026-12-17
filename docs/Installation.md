# Install LensLink

## Windows

1. Extract the entire `LensLink-Windows-x64.zip` to a regular local folder. Double-click `LensLink.exe`.
2. Click **Install camera** and approve Windows’ administrator prompt. Windows 11 registers a Media Foundation camera. Windows 10 uses the included 64-bit and 32-bit DirectShow filters.
3. Open your video app and select **LensLink Camera**. Windows 11 adds **(Windows Virtual Camera)** in some camera lists. Relaunch the video app if it was open during setup.

Normal use runs under your Windows account. The camera components install under Program Files so moving the portable folder leaves the camera registration usable. Repair and removal are available from the UI. Close camera consumers before repair or removal.

## Android

1. Transfer `LensLink.apk` to the phone. Open it using the phone’s file manager. Allow that file manager to install apps from this source if Android asks.
2. Join the same LAN as the PC over Wi-Fi. On the phone, open LensLink and tap **Start streaming**. Grant the camera permission.
3. LensLink on Windows looks for phones automatically. Select your phone and click **Connect**. Click **Scan** to refresh the list immediately, or enter the IPv4 address shown on the phone and click **Use IP**.
4. Enter the eight-digit code displayed by the phone, choose **Pair** on Windows, and tap **Allow** on the phone. Later connections use the saved trust relationship.

Tap **Black screen** and double-tap the black display to return. You can stop the camera from the app or its ongoing notification. Minimizing the Windows window sends LensLink to the tray.

## Updates

In Windows, open **Settings → Check for updates**. In Android, open **Settings → Updates**. Both check the latest LensLink release on GitHub and open downloads in your browser. Close LensLink before extracting a Windows update into its existing folder. Open the downloaded APK on Android and approve the update to keep your saved pairing.

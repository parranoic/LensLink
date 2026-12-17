# LensLink v2 test report

## v0 interface and Android shutdown review

- The Galaxy Note10+ 5G (SM-N976B, Android 12) streamed live 1080p video through the redesigned Windows receiver. FFmpeg captured 150 frames from LensLink Camera. All 150 differed from the disconnected image, with 138 distinct hashes.
- Pressing Back to exit LensLink on the Note10+ released the camera, foreground service, partial wake lock, and Wi-Fi lock. On the Android 17 emulator, Back and dismissal from Recents both stopped the foreground service and released the wake lock.
- Windows UI automation verified the preview controls, Pro controls expansion, and fullscreen transitions. The Monitor menu resolved high-contrast text and backgrounds in both Windows theme modes.

## 2.0.1 device and pipeline checks

- Both APKs built. The signed release targets API 35 and retains API 26 as the minimum.
- The S24 Ultra (SM-S928B, Android 17) produced 234 hardware H.264 frames in the initial local Camera2 probe at 1920 × 1080 and 29.85 fps. Its public Camera2 and encoder capability report included 4K30 candidates.
- LensLink 2.0.1 passed live S24 Ultra Wi-Fi receive tests at 1920 × 1080 (29.99 fps) and 3840 × 2160 (22.85 fps for the requested 24 fps), using D3D11. The tests accepted the requested modes and decoded at least 40 frames in each.
- The final 2.0.1 Android APK and Windows desktop application passed a separate 1080p30 LensLink Camera test. The desktop reported 29.6 fps, 10.71 Mb/s, D3D11 and zero receiver drops at the sampled instant. FFmpeg opened the registered Windows camera at 1920 × 1080 at 30 fps and received 150 frames. All 150 differed from the disconnected image, with 101 distinct live checksums.
- The desktop switched the same phone to 4K24 through the remote camera panel and reported 24.2 fps. FFmpeg continued to receive the negotiated 1080p30 virtual camera output. All 120 sampled buffers differed from the disconnected image, with 93 distinct live checksums. The test restored the phone to 1080p30.
- The signed 2.0.1 APK was tested on the Note10+ 5G (SM-N976B, Android 12). The packaged Windows desktop client decoded the live 1920 × 1080 Wi-Fi feed using D3D11 and reported 30.2 fps at 10.10 Mb/s, with zero receiver drops at the sampled instant. FFmpeg received 150 frames at the negotiated 1080p30 LensLink Camera output. All 150 differed from the disconnected image, with 147 distinct live hashes.
- The signed 2.0.1 APK was tested on the S7 Edge (SM-G935F, Android 8/API 26). The packaged Windows desktop client connected over Wi-Fi, decoded the 1920 × 1080 feed using D3D11, and published it to LensLink Camera. After startup, the desktop sampled 30.3 fps at 10.14 Mb/s. FFmpeg received 150 frames at the negotiated 1080p30 output. All 150 differed from the disconnected image, with 141 distinct live hashes.
- The Tab S7 FE (SM-T733, Android 14) connected after reconnecting its Wi-Fi. Windows reported 1080p at 29.6 fps, and FFmpeg captured 150 live virtual-camera frames with 143 distinct hashes. The wide tablet layout was observed. Discord playback was not verified.
- The Galaxy A56 (SM-A566B, Android 17) connected and decoded live video. After hardware-decoder stutter, software decoding at 720p held about 30 fps with no new receiver drops during the follow-up. FFmpeg captured no frames while Discord held the camera. Playback into Discord remains unverified.
- The Galaxy Z Fold3 (SM-F926B, Android 15) streamed 1080p at 29.5 fps to the desktop while folded. With the inner front camera active, the wider mode dropped to about 7 fps. At 16:9 720p with software decoding, the desktop reported about 30 fps with zero receiver drops in the follow-up. Discord held the camera during the FFmpeg check, so independent virtual-camera capture, image proportions in Discord, and uninterrupted folding remain unverified.
- The Windows x64 WPF client and both DirectShow architectures built. Synthetic H.264 tests exercised D3D11 decode, forced software decode, publication to the existing virtual camera path, and pixel/corner placement for the four clockwise rotations. The synthetic D3D11 run decoded 181 of 210 access units under the bounded queue; the software run decoded all 210.
- Uninterrupted fold and cover-screen transitions, multi-consumer camera concurrency, a long soak, and glass-to-glass latency remain unverified.

Local encoder probes, synthetic video tests, and live Wi-Fi tests are reported separately. Camera2 characteristics are capability candidates, not proof of sustained streaming at every listed setting.

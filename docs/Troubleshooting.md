# Troubleshooting

| Symptom | Check |
| --- | --- |
| The phone is missing from discovery | Keep LensLink running on the phone and join the same IPv4 subnet. Guest networks with client isolation and some VPNs block LAN discovery. Use the phone's displayed IPv4 address with **Use IP**. |
| Manual connection times out | Verify the address and check that local TCP port 47826 is reachable from the PC. Discovery uses UDP port 47827 on the phone. |
| Pairing was revoked or the phone identity changed | Use **Forget the last phone** in Windows Settings. If the phone still lists the PC, revoke it on the phone and pair again by comparing the new code. |
| LensLink Camera is absent | Install or repair the camera in LensLink, then restart the camera consumer. Check Windows camera privacy permissions for desktop apps. |
| Windows cannot start the decoder | Run on a Windows edition with Media Foundation. On Windows N, install Microsoft’s Media Feature Pack. |
| The preview is unstable | Select **Use software decoder on the next connection** in Windows Settings and reconnect. If the bitrate or frame rate repeatedly drops, check the Wi-Fi signal and retry with both devices close to the access point. |
| The picture points sideways | Hold the phone upright in its new orientation briefly. The phone’s gravity sensor controls outgoing orientation, and **Rotate 90°** on Windows provides a manual override. |
| Black screen is active | Double-tap the phone display to restore its controls. |
| Windows warns before opening the EXE | The release EXE has no publisher signature. Verify the archive hash before running it. |

**RTT** is the measured network round trip. It does not include camera capture, encoding, decoding, or display.

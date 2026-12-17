# Known limitations

- Calibrated Kelvin and tint controls are omitted. Supported Camera2 white balance presets and lock are available.
- Public Camera2 access determines which optical cameras can be opened individually. A logical camera may expose additional physical IDs or offer optical transitions through its zoom-ratio API.
- Quality uses normal Camera2 sessions. Advertised high-speed-only modes are excluded. Ultra HD is capped at 30 fps. Electronic stabilization is offered through 1080p30, and the Windows virtual camera remains a 1080p30 output.
- A camera may require encoder-only capture at some modes. LensLink reports the missing local preview while Windows continues receiving the stream. Hardware may reject a configuration that individual capability checks allow.
- Some newer phones use a fresh elliptic-curve identity to work with modern Android Keystore providers. A previously saved desktop trust relationship for such a phone may require re-pairing. The Android 8 RSA identity stays compatible.
- LensLink 2.0.1 verified Windows virtual camera playback on the S7 Edge, Note10+ and S24 Ultra, plus remote mode selection on the S24 Ultra. Other v2 camera commands still need end-to-end verification.
- Fold and Flex Mode layouts use the reported separating feature. Closed-screen execution depends on the device and One UI. Samsung documents a FlexWindow launcher through Labs and MultiStar. Camera operation while closed has not been validated. [Samsung FlexWindow documentation](https://www.samsung.com/us/support/answer/ANS10006881/)
- Windows 10 runtime, mixed simultaneous consumers, extended stability, and end-to-end video latency require further tests. RTT measures network travel only. The Windows binaries are unsigned.

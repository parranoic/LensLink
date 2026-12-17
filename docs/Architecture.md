# Architecture and v1 checkpoint

LensLink v1 used an Android foreground service with Camera2, a MediaCodec input surface, and a separate TextureView surface. H.264 Annex B access units crossed a paired TLS connection. Windows decoded them with Media Foundation, rendered a WPF preview, and shared NV12 frames with the Windows virtual camera. Android capture, Wi-Fi, native decode, WPF, and the platform virtual camera implementations retain the same architecture in v2.

The preserved v1 APK, Windows ZIP, source ZIP, and original SHA-256 manifest are under `.checkpoints/v1` in the development workspace. Verify the archive checksums before restoring. Extract the v1 source into a separate checkout. Android normally blocks installation of an older version code over a newer release. To retain existing Android data when reverting, build the recovered v1 source with a higher version code and the original signing identity. Do not copy private signing files into a source archive.

In v2 the capture thread owns the active camera epoch and accepted settings. UI and TLS requests use the same validation, and an incompatible mode request is rejected or rolled back. The Android service owns Camera2 and the encoder across activity changes. Window and fold posture changes alter the view hierarchy’s measured regions, while preview surface changes only reconfigure camera outputs. The encoder and network session stay separate from the preview.

Windows uses negotiated camera capabilities to construct its controls. Video and control data share TLS framing, with bounded video queues and a bounded command window. Capability changes and accepted settings flow back from the phone. Preview-only tools operate on the display buffer after virtual camera publication.

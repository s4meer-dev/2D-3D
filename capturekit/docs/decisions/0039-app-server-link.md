# 0039: The app talks to the Room Scan server directly; Compose UI; portrait capture

- 2026-12-01. Owner request: app and backend connected. One zip per scan (ADR 0034 archive form, `ScanZip`) goes by tus to the server in roomscan-recon (`server/`, its docs/SERVER.md owns the API). Replaces the Android use of tusd + MinIO + verifier + bridge; those stay for `ckit` and CI.
- Pairing: 6-digit code over Wi-Fi, or no code over the USB cable (`adb reverse`). Sending needs the upload consent. Cleartext HTTP is allowed because the address is not known at build time.
- UI: Jetpack Compose (native Android, so AGENTS.md C holds). Views remain for the AR surface, overlays and the two developer screens. Capture is portrait; keyframes stay sensor-native.

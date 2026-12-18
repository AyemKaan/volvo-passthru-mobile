# Volvo PassThru Mobile (Android USB OTG)

Lightweight Android companion app for the **Teensy 4.0 Dual-CAN J2534** adapter over **USB OTG** (no Bluetooth bridge or extra hardware required, no Teensy firmware changes required).

## Features
- **USB OTG Dual-CAN Connection:** Talks directly to `teensy4_j2534_fw` (`HS-CAN 500 kbps` + `MS-CAN 125 kbps`, `0x000FFFFE` D2 KeepDiagSession).
- **Live Telemetry & Fast Tuning Log (~50 ms):** `RPM`, `Speed`, `Boost (hPa)`, `Rail (bar)`, `MAF (g/s)`, `Pedal (%)`, `IAT`, `Coolant`, `Load`, `Throttle`, `Ambient`, `Battery` with one-click CSV recording & Android Share export (`elapsed_ms`, `poll_ms`, `mode`).
- **16-Module DTC Scan & Clear:** Native Volvo D2-on-CAN (`0xAE 0x11 / 0x01 / 0x02 / 0x03`, `0xAF 0x11 / 0x01`) + OBD Mode `04`.
- **Console:** Quick `PING`, `VER`, `VBATT` checks.
- **Safety:** Read, live-log, and DTC-clear only. No ECU/CEM Flash write (`RAM-SBL`) on mobile.
- **Bilingual UI:** Turkish / English toggle.

## Cloud APK Build (GitHub Actions)
Every push to `main` builds `VolvoPassThruMobile-debug.apk` automatically under the **Actions** tab.

# Volvo PassThru Mobile (`v2.3.0`)

<div align="center">

### Open-Source Android USB OTG Companion App for Teensy 4.0 Dual-CAN Volvo Diagnostics, Performance Chrono, Live Charts, Offline `11,167`-Code DTC Catalog & PIN-Free P1 `CarConfig`
**Lead Systems Engineer:** [Ayem Kaan Yildirim — Automotive Systems & Energy Storage Engineer](https://kaanyildirim.com/)  
**Zero Cloud Dependency (`127.0.0.1:8090` + CSRF) · Simultaneous HS-CAN 500k + MS-CAN 125k · Volvo D2-on-CAN & ISO-TP (OBD-II / Service `0x22`)**

[![Release](https://img.shields.io/badge/Release-v2.3.0-blue.svg)](https://github.com/AyemKaan/volvo-passthru-mobile/releases/tag/v2.3.0)
[![Download APK](https://img.shields.io/badge/Download-APK%20v2.3.0-16a34a.svg)](https://github.com/AyemKaan/volvo-passthru-mobile/releases/download/v2.3.0/VolvoPassThruMobile-v2.3.0.apk)
[![Platform](https://img.shields.io/badge/Android-7.0%2B%20(API%2024%2B)-lightgrey.svg)](#-7-installation--build-from-source)
[![Recommended VCI](https://img.shields.io/badge/Recommended%20VCI-Teensy%204.0%20Dual--CAN%20J2534-0284c7.svg)](https://github.com/AyemKaan/teensy4-dual-can-j2534)
[![Live Verified](https://img.shields.io/badge/Live%20Verified-2010%20Volvo%20V50%201.6D%20(P1)-10b981.svg)](#-5-multi-ecu-dtc-freeze-frame--offline-catalog-tab-2)
[![License](https://img.shields.io/badge/License-GPL--3.0-green.svg)](LICENSE)

</div>

---

## 1. Mobile UI Screenshots (`v2.3.0` — Full Bilingual `EN` / `TR`)

| Tab 1 · Live Telemetry, Chart & Performance Chrono | Tab 2 · 16-Module DTC, Freeze-Frame & Offline Search | Tab 3 · Read-Only VIN, ECU IDs & PIN-Free `CarConfig` |
| :---: | :---: | :---: |
| <img src="docs/screenshots/01_live_tuning_en.png" width="275" alt="Tab 1 Live Telemetry, Chart and Performance Chrono" /> | <img src="docs/screenshots/02_dtc_scan_en.png" width="275" alt="Tab 2 Multi-ECU DTC, Freeze-Frame and Offline Catalog Search" /> | <img src="docs/screenshots/03_vehicle_carconfig_en.png" width="275" alt="Tab 3 Vehicle Profile, ECU Identities and P1 CarConfig" /> |

---

## 2. Executive Overview & What's New in `v2.3.0`

**Volvo PassThru Mobile** is a fully open-source (**GNU GPL-3.0**) Kotlin/Android companion app for **[Teensy 4.0 Dual-CAN J2534](https://github.com/AyemKaan/teensy4-dual-can-j2534)** hardware over **USB OTG**. Version **`v2.3.0`** expands the app to **3 full bilingual (`EN` / `TR`) diagnostic tabs**:

- **Tab 1 — Live Diesel Telemetry, Rolling Chart, Performance Chrono & 28-Column CSV Logger:**
  - **18 Live Metrics:** `RPM`, **Calculated Manual Gear (`1–5 / N`)**, **Actual Net Boost**, **Target Boost (`D2 0x007E`) & Boost Error (`Actual - Target`)**, `Rail Pressure`, `MAF (mg/str & g/s)`, `Accel Pedal (APP)`, `Vehicle Speed`, `IAT`, `ECT`, **Ambient Temp**, **Diesel Fuel Temp (`0x0064`/`0x0062`)**, `Engine Load`, `EGR Command`, `Baro Pressure`, **DPF Soot (`0x003F`)**, **DPF Diff Pressure (`0x00AE`) & EGT (`0x00A7`)**, and `Battery Voltage`.
  - **Live Dual-Line Rolling Canvas Chart** (`120` samples: `Boost: Actual vs Target`, `RPM & MAF`, `Rail & Pedal`).
  - **Performance Chrono (`0–100`, `60–100`, `80–120 km/h`)** with configurable vehicle mass (`kg`) and live estimated **`HP / Nm`**.
- **Tab 2 — Multi-ECU DTC Scanner, `Mode 02` Freeze-Frame & Offline `11,167`-Code Search:**
  - Embeds **`app/src/main/assets/dtc_catalog.tsv`** (deflate-compressed inside the APK, built from **`30,236` OEM variants** + **`332` legacy fallback entries** = **`11,167` unique bilingual `(module, code)` rows**).
  - **OBD-II `Mode 02` Freeze-Frame** snapshot card (`DTC`, `RPM`, `Speed`, `ECT / Load`, `Rail / MAP`).
  - **100% Offline DTC Search** (`/api/lookup_dtc`) with module filter (`ALL`, `ECM`, `CEM`, `DIM`, `BCM`, `ADM`, `SRS`, `CCM`, `DDM`, `PDM`, `SWM`, `PAM`).
  - Experimental read-only **`MY2011–2012 PJB 0x4F` (MS-CAN)** DTC fallback (auto-latches `READ_ONLY_SESSION_LOCK`).
- **Tab 3 — Read-Only Vehicle Profile, `16`-Module ECU IDs & PIN-Free P1 `CarConfig`:**
  - Multi-protocol read-only **VIN reader** (`D2 0xB9 FB/F0/F8` — **never `0xB8`** — + `UDS 0x22 F1 90` + `OBD Mode 09 PID 02`).
  - **16-Module HS+MS ECU Identity Table** (`D2 0xB9 F0/F5` BCD+ASCII part numbers & `UDS 0x22`).
  - **PIN-Free Live `142-Byte` P1 `CarConfig` Explorer** (`D2 0xB9 FC`, strict `142 B` + `0x8C` + `$C101` checksum + **2× repeatable double-read verification**, `68` decoded parameters in `EN` & `TR` including all `6` OEM `JC` DRL modes, live filter, and JSON share export).
- **Android Stability, Localization & Security Hardening (`v2.3.0`):**
  - **Complete `EN` / `TR` Localization:** Full instant UI and backend message switching between English and Turkish.
  - **`FLAG_KEEP_SCREEN_ON`** auto-enabled during live polling/CSV recording (+ manual `☀ Wake` toggle).
  - **`DiagForegroundService`** (`connectedDevice`) keeps USB OTG sessions alive in background on Android 14+ / HyperOS.
  - **Loopback CSRF & Strict Headers:** Per-launch CSPRNG `X-Volvo-Token`, constant-time validation, strict `Host`/`Origin`, `POST`-only `/api/*`, no wildcard CORS, and `escapeHtml()` across all rendered tables.
  - **Transport-Layer `Read-Only` Lock:** Stops periodic `0xD8` keepalives and blocks `0xAF`, `0xB2`, `0xB8`, `0xBE`, `0xFF`, and `Mode 04` inside `TeensyCanClient` before frames reach USB.

---

## 3. Recommended Hardware & Architecture

```mermaid
flowchart LR
    UI["3-Tab Mobile WebView UI<br/>(EN / TR · Canvas Chart · CSRF)"] <-->|"127.0.0.1:8090 POST + X-Volvo-Token"| SRV["LocalDiagHttpServer<br/>(11,167 Offline DTCs)"]
    SRV <-->|"Kotlin Thread-Safe Client<br/>Read-Only Transport Allowlist"| CAN["TeensyCanClient<br/>(USB OTG CDC-ACM · 115200)"]
    CAN <-->|"Foreground Service (connectedDevice)"| TEENSY["Teensy 4.0 Dual-CAN<br/>(DIAG_ONLY + PTX KeepAlive)"]
    TEENSY <-->|"Pins 6 & 14 · 500 kbps"| HS["HS-CAN Bus"]
    TEENSY <-->|"Pins 3 & 11 · 125 kbps"| MS["MS-CAN Bus"]
```

- Hardware companion: **[AyemKaan/teensy4-dual-can-j2534](https://github.com/AyemKaan/teensy4-dual-can-j2534)**
- Desktop companion: **[AyemKaan/volvo-passthru-cem](https://github.com/AyemKaan/volvo-passthru-cem)**

---

## 4. CSV Export Format (28 Columns)

```csv
time,elapsed_ms,poll_ms,mode,rpm,speed_kmh,gear,pedal_pos,boost_rel_bar,boost_target_bar,boost_abs_mbar,boost_target_mbar,boost_err_mbar,baro_mbar,rail_bar,maf_gps,maf_mg_str,iat_c,ect_c,ambient_c,fuel_temp_c,engine_load,egr_pct,dpf_soot_g,dpf_diff_hpa,dpf_temp_c,batt_v,est_hp
```

---

## 5. Multi-ECU DTC, Freeze-Frame & Offline Catalog *(Tab 2)*

- Scans **OBD Mode `03`/`07`**, **HS-CAN & MS-CAN Volvo D2 `0xAE 0x11 / 0x01 / 0x02 / 0x03`**, and **read-only `PJB 0x4F`** fallback.
- Reads **`OBD Mode 02` Freeze-Frame** (`DTC`, `RPM`, `Speed`, `Load`, `ECT`, `Rail`, `MAP`, `VBATT`).
- Instant offline search across **`11,167` `(module, code)` entries** compiled via [`tools/build_dtc_asset.py`](tools/build_dtc_asset.py).

---

## 6. Safety Boundaries

- **Read-only diagnostics, live logging, DTC reading/clearing, and PIN-free `CarConfig` viewing only.**
- ❌ No ECU flashing or memory writing
- ❌ No `CarConfig` coding writes (`D2 0xB9 0xFC` read-only)
- ❌ No immobilizer, key/transponder, or odometer routines

---

## 7. Installation & Build From Source

### Install Prebuilt APK
1. Download **[`VolvoPassThruMobile-v2.3.0.apk`](https://github.com/AyemKaan/volvo-passthru-mobile/releases/download/v2.3.0/VolvoPassThruMobile-v2.3.0.apk)** from [GitHub Releases](https://github.com/AyemKaan/volvo-passthru-mobile/releases/tag/v2.3.0) (`Android 7.0+ / API 24+` with USB Host / OTG).
2. Connect **[Teensy 4.0 Dual-CAN J2534](https://github.com/AyemKaan/teensy4-dual-can-j2534)** via USB OTG and grant the USB permission prompt.

### Build From Source (JDK 17 + Android SDK 34 + Gradle 8.7)
```powershell
# Optional: regenerate offline DTC catalog TSV from volvo-passthru-cem headers
python tools/build_dtc_asset.py --src-dir ../volvo-passthru-cem

# Build APK
gradle --no-daemon assembleDebug
```

---

## 8. License & Mandatory Attribution (GNU GPL-3.0 Section 7(b))

- **Author:** [Kaan Yıldırım (Ayem Kaan Yildirim)](https://kaanyildirim.com/) · [GitHub](https://github.com/AyemKaan) · [Repository](https://github.com/AyemKaan/volvo-passthru-mobile)
- **License:** Copyright (C) 2026 [Kaan Yıldırım](https://kaanyildirim.com/) — Licensed under the **GNU General Public License v3.0 (GPL-3.0)** (`SPDX-License-Identifier: GPL-3.0-or-later`). See [LICENSE](LICENSE) and [NOTICE](NOTICE).

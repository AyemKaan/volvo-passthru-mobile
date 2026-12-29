# Volvo PassThru Mobile (`v2.2.0`)

<div align="center">

### Open-Source Android USB OTG Companion App for Teensy 4.0 Dual-CAN Volvo Diagnostics & Fast Tuning CSV Logs
**Lead Systems Engineer:** [Ayem Kaan Yildirim — Automotive Systems & Energy Storage Engineer](https://kaanyildirim.com/)  
**Zero Cloud Dependency (`127.0.0.1:8090`) · Simultaneous HS-CAN 500k + MS-CAN 125k · Volvo D2-on-CAN & ISO-TP (OBD-II / Service `0x22`)**

[![Release](https://img.shields.io/badge/Release-v2.2.0-blue.svg)](https://github.com/AyemKaan/volvo-passthru-mobile/releases/tag/v2.2.0)
[![Platform](https://img.shields.io/badge/Android-7.0%2B%20(API%2024%2B)-lightgrey.svg)](#-6-installation--build-from-source)
[![Recommended VCI](https://img.shields.io/badge/Recommended%20VCI-Teensy%204.0%20Dual--CAN%20J2534-0284c7.svg)](https://github.com/AyemKaan/teensy4-dual-can-j2534)
[![Live Verified](https://img.shields.io/badge/Live%20Verified-2010%20Volvo%20V50%201.6D%20(P1)-10b981.svg)](#-4-multi-ecu-dtc-scanner--verified-clear-tab-2)
[![License](https://img.shields.io/badge/License-GPL--3.0-green.svg)](LICENSE)

<table>
  <tr>
    <td align="center"><img src="docs/screenshots/01_live_tuning_en.png" alt="Tab 1: Live Logging and Fast Tuning" width="320" /><br/><sub><strong>Tab 1: Live Diesel Telemetry &amp; Fast Tuning CSV Logger</strong></sub></td>
    <td align="center"><img src="docs/screenshots/02_dtc_scan_en.png" alt="Tab 2: Multi-ECU DTC Read and Clear" width="320" /><br/><sub><strong>Tab 2: 16-Module HS+MS DTC Scanner &amp; Clear</strong></sub></td>
  </tr>
</table>

*UI captures rendered in English (`EN`) with simulated WOT pull telemetry and sample P1 diesel DTCs.*

</div>

---

## 1. Executive Overview & Architecture

**Volvo PassThru Mobile** is a fully open-source (**GNU GPL-3.0**) Kotlin/Android companion app for **[Teensy 4.0 Dual-CAN J2534](https://github.com/AyemKaan/teensy4-dual-can-j2534)** hardware over **USB OTG**. Built for fast road-test tuning logs and quick fault checks without carrying a laptop, it pairs a lightweight embedded WebView UI (`TR` / `EN`) with a strict localhost HTTP engine (`127.0.0.1:8090`) and a deterministic dual-bus CAN transport layer.

### End-to-End Hardware & Software Data Flow

```mermaid
flowchart LR
    UI["2-Tab Mobile WebView UI<br/>(EN / TR · Auto Locale)"] <-->|"Localhost HTTP / JSON<br/>127.0.0.1:8090"| SRV["LocalDiagHttpServer<br/>(Android Loopback)"]
    SRV <-->|"Kotlin Thread-Safe Client"| CAN["TeensyCanClient<br/>(USB OTG CDC-ACM · 115200)"]
    CAN <-->|"usb-serial-for-android 3.8.1<br/>VID 0x16C0 · PID 0x0483..0x048A"| TEENSY["Teensy 4.0 Dual-CAN<br/>(DIAG_ONLY + PTX KeepAlive)"]
    TEENSY <-->|"Pins 6 & 14 · 500 kbps"| HS["HS-CAN Bus<br/>(ECM, BCM, CEM, EPS, SWM, ADM...)"]
    TEENSY <-->|"Pins 3 & 11 · 125 kbps"| MS["MS-CAN Bus<br/>(DIM, CCM, SRS, DDM, PDM, AUD...)"]
```

### Core Engineering Principles
- **Strict Loopback Binding & Zero Cloud:** `LocalDiagHttpServer` binds exclusively to `127.0.0.1:8090`, requires zero internet permissions, and stores zero vehicle data remotely.
- **Zero-Split Fast Diagnostic RX Parser:** `parseDiagnosticRxLineFast()` parses Teensy ASCII `RX` frames in place without string splitting or allocations for broadcast traffic, keeping non-diagnostic vehicle frames out of the `512`-frame diagnostic queue.
- **Hardware-Side Diagnostic Filtering:** Automatically enables `DIAG_ONLY 1` when supported (`Teensy FW >= 1.30.01`), dramatically reducing USB serial traffic and latency on busy 500 kbps HS-CAN buses. Graceful no-op on older firmware.
- **Fail-Closed Diagnostics:** Missing PIDs, negative ECU responses (`0x7F`), or timeouts render as `--` rather than interpolated or fake values. Module clear confirmations require explicit positive acknowledgments (`0x44` / `0xEF`).
- **Bilingual `TR` / `EN` Interface:** Automatically picks Turkish or English from the device locale (or `?lang=en` / `?lang=tr`), with an instant runtime language switcher in the top bar.

---

## 2. Recommended Hardware & USB OTG Protocol

> [!TIP]
> ### Built & Live-Tested With [`teensy4-dual-can-j2534`](https://github.com/AyemKaan/teensy4-dual-can-j2534)
> Every live road log, multi-bus scan, and DTC clear in this project was **physically verified on a live `2010 Volvo V50 1.6D` (EDC16C34)** using my custom open-hardware interface:  
> 👉 **[https://github.com/AyemKaan/teensy4-dual-can-j2534](https://github.com/AyemKaan/teensy4-dual-can-j2534)** *(Designed & built by Ayem Kaan Yildirim)*  
>  
> Standard single-bus OBD adapters cannot reach Volvo **MS-CAN (Pins 3 & 11)** simultaneously with **HS-CAN (Pins 6 & 14)** or offload periodic `0x000FFFFE` Volvo D2 keep-alive frames.

- **USB Auto-Probe & VID/PID Matching (`usb-serial-for-android:3.8.1`):** Automatically detects PJRC Teensy USB CDC/ACM devices (`VID 0x16C0`, `PID 0x0483`, `0x0486`, `0x0487`, `0x0489`, `0x048A`) via `device_filter.xml` and a custom `ProbeTable`.
- **Android 14+ Compliant USB Permissions:** Uses explicit package-scoped `PendingIntent` with `FLAG_MUTABLE | FLAG_UPDATE_CURRENT` on Android 12+ (API 31+) and `RECEIVER_NOT_EXPORTED` on Android 13+ (API 33+) to prevent broadcast crashes.
- **Simultaneous Dual-Bus Initialization (`initDualCan`):**
  1. Verifies hardware link with `PING` → `PONG` and reads firmware version (`VER`).
  2. Opens **HS-CAN (`OPEN 1 500000`)** and **MS-CAN (`OPEN 2 125000`)** concurrently.
  3. Attempts `DIAG_ONLY 1` hardware filtering (`FW >= 1.30.01`).
  4. Wakes Volvo D2 diagnostic sessions immediately (`0x000FFFFE`: `D8 00 00 00 00 00 00 00`) on both buses and schedules hardware periodic keep-alive frames (`PTX_ADD`, `1800 ms` interval).
- **Auto-Locked OBD Addressing:** Probes `29-bit` physical ECM (`0x18DA10F1` → `0x18DAF110`, EDC16C34), `29-bit` functional (`0x18DB33F1`), `11-bit` physical (`0x7E0` → `0x7E8`), and `11-bit` functional (`0x7DF`), then caches supported PID masks (`0x00`, `0x20`, `0x40`) and locks the active mode to cut polling latency.

---

## 3. Live Diesel Telemetry, Fast Tuning Mode & CSV Export *(Tab 1)*

Designed specifically for road-test logging on Volvo **1.6D (`D4164T` / Bosch `EDC16C34`)** and general OBD-II diesel/petrol ECUs, Tab 1 combines high-rate telemetry with **Peak Hold** tracking and one-tap **CSV sharing**.

### Supported Metrics & Protocol Fallbacks

| Metric | Unit | Primary Protocol | Volvo EDC16C34 / D2 Fallback | Notes |
| :--- | :---: | :--- | :--- | :--- |
| **Engine Speed (RPM)** | `rpm` | Mode `01` PID `0x0C` | — | Core fast-loop metric |
| **Net Boost / Abs MAP** | `bar` / `mbar` | Mode `01` PID `0x0B` | — | `Net Boost = (MAP - Baro) / 1000` |
| **Fuel Rail Pressure** | `bar` | Mode `01` PID `0x23` | — | Common rail pressure (`× 0.1 bar`) |
| **MAF Air Flow** | `mg/str` / `g/s` | Mode `01` PID `0x10` | Service `0x22` DID `0x0010` | 4-cyl 4-stroke: `mg/str = (g/s × 30000) / RPM` |
| **Accel Pedal (APP)** | `%` | Mode `01` PID `0x49` | D2 `0xA6` DID `0x0049` → PID `0x11` | Direct 1-frame RAM read (`0..8192`) on EDC16C34 |
| **Vehicle Speed** | `km/h` | Mode `01` PID `0x0D` | — | Core fast-loop metric |
| **Intake Temp (IAT)** | `°C` | Mode `01` PID `0x0F` | — | Core fast-loop metric |
| **Coolant Temp (ECT)** | `°C` | Mode `01` PID `0x05` | — | Round-robin cached in Fast Tuning mode |
| **Engine Load** | `%` | Mode `01` PID `0x04` | — | Round-robin cached in Fast Tuning mode |
| **EGR Command** | `%` | Mode `01` PID `0x2C` | Service `0x22` DID `0x0939` → `0x002C` | Round-robin cached in Fast Tuning mode |
| **Baro Pressure** | `mbar` | Mode `01` PID `0x33` | Service `0x22` DID `0x1442` → key-on MAP | Auto-captures ambient pressure when `RPM == 0` |
| **Battery Voltage (`KL30`)** | `V` | Hardware `VBATT` ADC | Mode `01` `0x42` → `0x22` `0x1172` → D2 `0xA6` `0x002F` | Shown in both card and top status bar |

### Fast Tuning Mode (`~50 ms`) & Peak Values
- **Fast Tuning Mode:** Prioritizes core road-tuning signals (`RPM`, `Speed`, `Boost`, `Rail`, `MAF`, `APP`, `IAT`) on every cycle while rotating slow sensors (`ECT`, `Baro`, `Battery`, `EGR`, `Load`) round-robin across cycles (`pollCounter % 25`). Displays live loop timing and frequency (`ms · Hz`).
- **Peak Values Strip:** Continuously captures maximum **Boost (`bar`)**, **Rail (`bar`)**, **MAF (`mg/str`)**, and **IAT (`°C`)** values during a pull, with one-tap **Reset** (also auto-resets when starting a new CSV recording).

### 18-Column CSV Export & Share Sheet
Recording saves timestamped rows in memory and exports via Android `FileProvider` (`text/csv`) to Google Drive, email, messaging apps, or local storage (`Volvo_16D_Log_<timestamp>.csv`):

```csv
time,elapsed_ms,poll_ms,mode,rpm,speed_kmh,pedal_pos,boost_rel_bar,boost_abs_mbar,baro_mbar,rail_bar,maf_gps,maf_mg_str,iat_c,ect_c,engine_load,egr_pct,batt_v
```

---

## 4. Multi-ECU DTC Scanner & Verified Clear *(Tab 2)*

Tab 2 combines **OBD-II ECM fault scanning** with **Volvo P1 HS-CAN + MS-CAN native D2 diagnostics** in one pass, displaying responded module chips (green = clean, red = active DTC) and bilingual TR/EN fault descriptions.

| Step | Bus | Protocol & Services | Target Modules |
| :--- | :---: | :--- | :--- |
| **1. OBD-II Engine Scan** | `HS-CAN 500k` | `Mode 03` (Stored) & `Mode 07` (Pending), ISO-TP multi-frame | `ECM` (29-bit `0x18DA10F1` / `0x18DB33F1` + 11-bit `0x7E0` / `0x7DF` fallback) |
| **2. Volvo D2 HS-CAN Scan** | `HS-CAN 500k` | `0x000FFFFE` D2 `0xAE 0x11 / 0x01 / 0x02 / 0x03` (word + bitfield) | `ECM (0x11/0x7A)`, `BCM (0x01)`, `TCM (0x6E)`, `CEM (0x50/0x40)`, `SAS (0x02/0x1C)`, `DEM (0x1A)`, `EPS (0x30)`, `SWM (0x49/0x48)`, `ADM (0x0B/0x7B)` |
| **3. Volvo D2 MS-CAN Scan** | `MS-CAN 125k` | `0x000FFFFE` D2 `0xAE 0x11 / 0x01 / 0x02 / 0x03` (word + bitfield) | `DIM (0x51)`, `CCM (0x29)`, `SRS (0x58)`, `DDM (0x43)`, `PDM (0x44/0x45)`, `REM (0x46)`, `UEM (0x47)`, `ICM (0x54)`, `PAM (0x63)`, `PSM (0x2E)`, `KVM (0x57)`, `IAM (0x72/0x64)`, `AUD (0x6D)` |
| **4. Confirmed Clear All** | `HS + MS` | OBD-II `Mode 04` (`0x44` ACK) + D2 `0xAF 0x11 / 0x01` (`0xEF` ACK) | Only modules returning an explicit positive ACK are listed as cleared |

Includes built-in English & Turkish descriptions for common diesel tuning OBD-II codes (`P0087..P2563`), Volvo `EDC16C34` native `ECM-xxxx` codes, and frequent P1 `CEM`, `ADM`, `SWM`, and `DDM` codes.

---

## 5. Safety Boundaries & Companion Desktop Suite

This mobile app is intentionally limited to **read-only live telemetry**, **CSV logging**, **DTC scanning**, and **DTC clearing**.
- ❌ **No ECU flashing or memory writing**
- ❌ **No `CarConfig` / hidden-feature coding writes**
- ❌ **No immobilizer, key/transponder, or odometer routines**

For Windows **32-bit SAE J2534** full diagnostics, factory `CarConfig` management, `30,236`-variant module-aware DTC lookup, and guarded `CEM` / `CEML` / `DIM` memory backups, use the companion desktop suite:  
👉 **[AyemKaan/volvo-passthru-cem](https://github.com/AyemKaan/volvo-passthru-cem)** *(Open Source GPL-3.0)*

---

## 6. Installation & Build From Source

### Quick Install (Prebuilt APK)
1. Download **`VolvoPassThruMobile-v2.2.0.apk`** from **[Releases](https://github.com/AyemKaan/volvo-passthru-mobile/releases/tag/v2.2.0)**.
2. Allow installing from unknown sources on your Android phone (`Android 7.0+ / API 24+` with **USB Host / OTG** support).
3. Connect **[Teensy 4.0 Dual-CAN J2534](https://github.com/AyemKaan/teensy4-dual-can-j2534)** via a USB OTG adapter/cable, turn ignition to **Position II** (or start engine for live road logging), and grant the USB permission prompt.

> [!NOTE]
> **Xiaomi / MIUI / HyperOS Users:** Some phones automatically disable USB OTG after 10 minutes of inactivity or hide the permission prompt. Enable **Additional settings → OTG** before connecting the Teensy adapter.

### Build From Source (JDK 17 + Gradle 8.7)
The repository builds cleanly with GitHub Actions ([`.github/workflows/build-apk.yml`](.github/workflows/build-apk.yml)) on every push to `main` and `v*` tags, or locally with the Android SDK:

```bash
# Requires JDK 17, Gradle 8.7, and Android SDK (compileSdk 34, minSdk 24)
gradle --no-daemon assembleDebug
# Output: app/build/outputs/apk/debug/app-debug.apk
```

### Project Structure
```text
volvo-passthru-mobile/
├── app/src/main/
│   ├── AndroidManifest.xml          # USB host feature, FileProvider, MainActivity intents
│   ├── assets/
│   │   ├── index.html               # 2-tab bilingual (EN / TR) WebView UI
│   │   └── logo.png                 # In-app brand logo
│   ├── java/com/ayemkaan/volvopassthrumobile/
│   │   ├── MainActivity.kt          # USB OTG lifecycle, Android 14+ permissions, CSV share bridge
│   │   ├── LocalDiagHttpServer.kt   # 127.0.0.1:8090 API server & bilingual DTC catalog
│   │   └── TeensyCanClient.kt       # Dual-CAN serial transport, OBD-II/D2/0x22 polling & DTCs
│   └── res/xml/
│       ├── device_filter.xml        # PJRC Teensy USB VID 0x16C0 filter
│       └── file_paths.xml           # FileProvider CSV share cache path
├── docs/screenshots/                # English mobile UI screenshots
├── .github/workflows/build-apk.yml  # Automated CI APK build (JDK 17 + Gradle 8.7)
└── LICENSE                          # GNU General Public License v3.0
```

---

## 7. Engineering Credits & License

- **Systems Architecture & Engineering:** [Ayem Kaan Yildirim](https://kaanyildirim.com/) (*Automotive Systems & Energy Storage Engineer*)
- **Hardware Companion:** [teensy4-dual-can-j2534](https://github.com/AyemKaan/teensy4-dual-can-j2534)
- **Desktop Suite:** [volvo-passthru-cem](https://github.com/AyemKaan/volvo-passthru-cem)
- **USB Serial Driver:** [`usb-serial-for-android`](https://github.com/mik3y/usb-serial-for-android) (`v3.8.1`)
- **License:** Licensed under the **GNU General Public License v3.0 (GPL-3.0)**. See [LICENSE](LICENSE).
- **Disclaimer:** Volvo® and related model names are trademarks of their respective owners. This independent open-source project is not affiliated with or endorsed by Volvo Car Corporation. Use at your own risk.

---

## License & Mandatory Attribution (GNU GPL-3.0 Section 7(b))

- **Author:** [Kaan Yıldırım (Ayem Kaan Yildirim)](https://kaanyildirim.com/) · [GitHub](https://github.com/AyemKaan) · [Repository](https://github.com/AyemKaan/volvo-passthru-mobile)
- **License:** Copyright (C) 2026 [Kaan Yıldırım](https://kaanyildirim.com/) — Licensed under the **GNU General Public License v3.0 (GPL-3.0)** (`SPDX-License-Identifier: GPL-3.0-or-later`). See [LICENSE](LICENSE).
- **Mandatory Attribution Notice (GNU GPL-3.0 Section 7(b)):** Any copy, fork, redistribution, or derivative work must visibly retain **`Kaan Yıldırım`**, **`https://kaanyildirim.com/`**, and **`https://github.com/AyemKaan/volvo-passthru-mobile`** in source headers, documentation, exported reports, console banners, and interactive user interfaces (*Appropriate Legal Notices*). Removing attribution or closing the source terminates license rights. See [NOTICE](NOTICE).

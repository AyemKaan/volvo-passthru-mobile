// ============================================================================
// Volvo PassThru Mobile — Android USB OTG J2534 Companion
// Author  : Kaan Yıldırım (Ayem Kaan Yildirim)
// Website : https://kaanyildirim.com/
// Repo    : https://github.com/AyemKaan/volvo-passthru-mobile
// Copyright (C) 2026 Kaan Yıldırım (Ayem Kaan Yildirim) — Licensed under GNU GPL-3.0
// SPDX-License-Identifier: GPL-3.0-or-later
// GPL-3.0 Sec. 7(b): Mandatory attribution — retain Kaan Yıldırım, https://kaanyildirim.com/ & https://github.com/AyemKaan/volvo-passthru-mobile in all copies, UIs & forks.
// ============================================================================
package com.ayemkaan.volvopassthrumobile

import com.hoho.android.usbserial.driver.UsbSerialPort
import java.io.IOException
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

data class CanFrame(
    val bus: Int,
    val extended: Boolean,
    val id: Long,
    val data: ByteArray,
    val isEcho: Boolean
)

data class D2Target(val name: String, val nodeId: Int, val msCan: Boolean)

data class DtcResult(
    val respondedModules: List<String>,
    val dtcs: List<Pair<String, String>>
)

data class EcuIdentItem(
    val module: String,
    val bus: String,
    val partNumber: String,
    val hwInfo: String,
    val swInfo: String,
    val serial: String,
    val protocol: String
)

data class P1CarConfigRow(
    val byteIndex: Int,
    val cpuAddr: String,
    val value: Int,
    val hex: String,
    val nameTr: String,
    val nameEn: String,
    val valueTr: String,
    val valueEn: String,
    val criticalHw: Boolean
)

data class P1CarConfigResult(
    val success: Boolean,
    val source: String = "",
    val readOnly: Boolean = false,
    val checksumHex: String = "",
    val checksumValid: Boolean = false,
    val rawHex: String = "",
    val rows: List<P1CarConfigRow> = emptyList(),
    val error: String = "",
    val errorCode: String = ""
)

class TeensyCanClient(
    private val port: UsbSerialPort,
    private val onLog: (String) -> Unit
) {
    private val ioLock = Any()
    private val diagLock = Any()
    private val diagRxFrames = LinkedBlockingQueue<CanFrame>(512)
    private val cmdResponses = LinkedBlockingQueue<String>(64)

    @Volatile
    private var running = false
    private var readerThread: Thread? = null

    @Volatile
    var fwVersion: String = ""
        private set
    @Volatile
    var hwDiagFilterActive: Boolean = false
        private set

    // Transport-layer read-only safety lock (enforced before frames hit USB serial)
    @Volatile
    var readOnlySession: Boolean = false
        private set
    @Volatile
    var hardwareReadOnlyLatched: Boolean = false
        private set
    @Volatile
    var readOnlyReason: String = ""
        private set

    // 0 = 29-bit physical ECM 0x18DA10F1, 1 = 29-bit functional 0x18DB33F1, 2 = 11-bit 0x7E0, 3 = 11-bit 0x7DF
    @Volatile private var lastObdMode: Int = -1
    @Volatile private var lockedObdMode: Int = -1
    @Volatile private var supportedPids: Set<Int>? = null
    @Volatile private var pidMask40Checked: Boolean = false

    // Secondary sensor caches (refreshed round-robin in fast tuning mode, every cycle in full mode)
    @Volatile private var cachedCoolant: Int? = null
    @Volatile private var cachedAmbient: Double? = null
    @Volatile private var cachedBaro: Int = 1013
    @Volatile private var cachedBatt: Double? = null
    @Volatile private var cachedEgr: Double? = null
    @Volatile private var cachedLoad: Double? = null
    @Volatile private var cachedFuelTemp: Double? = null
    @Volatile private var cachedDpfSoot: Double? = null
    @Volatile private var cachedDpfDiff: Int? = null
    @Volatile private var cachedDpfTemp: Int? = null
    private var pollCounter: Int = 0

    val isRunning: Boolean
        get() = running

    companion object {
        val P1_D2_TARGETS = listOf(
            // HS-CAN (500 kbps) - P1 EDC16C34 responds at D2 node 0x11; P2 ECM responds at 0x7A
            D2Target("ECM", 0x11, false), D2Target("ECM", 0x7A, false),
            D2Target("BCM", 0x01, false),
            D2Target("TCM", 0x6E, false),
            D2Target("CEM", 0x50, false), D2Target("CEM", 0x40, false),
            D2Target("SAS", 0x02, false), D2Target("SAS", 0x1C, false),
            D2Target("DEM", 0x1A, false),
            D2Target("EPS", 0x30, false),
            D2Target("SWM", 0x49, false), D2Target("SWM", 0x48, false),
            D2Target("ADM", 0x0B, false), D2Target("ADM", 0x7B, false),
            // MS-CAN (125 kbps)
            D2Target("DIM", 0x51, true),
            D2Target("CCM", 0x29, true),
            D2Target("SRS", 0x58, true),
            D2Target("DDM", 0x43, true),
            D2Target("PDM", 0x44, true), D2Target("PDM", 0x45, true),
            D2Target("REM", 0x46, true),
            D2Target("UEM", 0x47, true),
            D2Target("ICM", 0x54, true),
            D2Target("PAM", 0x63, true),
            D2Target("PSM", 0x2E, true),
            D2Target("KVM", 0x57, true),
            D2Target("IAM", 0x72, true), D2Target("IAM", 0x64, true),
            D2Target("AUD", 0x6D, true)
        )

        private val P1_READ_ONLY_D2_SERVICES = intArrayOf(0xB9, 0xAE, 0xA6, 0xA7)

        private data class IdentTarget(
            val name: String,
            val udsTx: Long,
            val udsRx: Long,
            val udsMsCan: Boolean,
            val d2Node1: Int,
            val d2Node2: Int,
            val d2MsCan: Boolean
        )

        private val IDENT_TARGETS = listOf(
            IdentTarget("ECM", 0x7E0L, 0x7E8L, false, 0x11, 0x7A, false),
            IdentTarget("CEM", 0x726L, 0x72EL, false, 0x50, 0x40, false),
            IdentTarget("TCM", 0x7E1L, 0x7E9L, false, 0x6E, 0x00, false),
            IdentTarget("BCM", 0x760L, 0x768L, false, 0x01, 0x00, false),
            IdentTarget("SRS", 0x737L, 0x73FL, false, 0x58, 0x00, true),
            IdentTarget("DIM", 0x720L, 0x728L, false, 0x51, 0x00, true),
            IdentTarget("SAS", 0x762L, 0x76AL, false, 0x02, 0x1C, false),
            IdentTarget("DEM", 0x792L, 0x79AL, false, 0x1A, 0x00, false),
            IdentTarget("CCM", 0x733L, 0x73BL, true, 0x29, 0x00, true),
            IdentTarget("DDM", 0x740L, 0x748L, true, 0x43, 0x00, true),
            IdentTarget("PDM", 0x741L, 0x749L, true, 0x44, 0x45, true),
            IdentTarget("KVM", 0x731L, 0x739L, true, 0x57, 0x00, true),
            IdentTarget("EPS", 0x730L, 0x738L, false, 0x30, 0x00, false),
            IdentTarget("ICM", 0x725L, 0x72DL, true, 0x54, 0x00, true),
            IdentTarget("PAM", 0x736L, 0x73EL, true, 0x63, 0x62, true),
            IdentTarget("SWM", 0x710L, 0x718L, false, 0x49, 0x48, false),
            IdentTarget("ADM", 0x7E2L, 0x7EAL, false, 0x0B, 0x7B, false),
            IdentTarget("IAM", 0x727L, 0x72FL, true, 0x72, 0x64, true),
            IdentTarget("AUD", 0x782L, 0x78AL, true, 0x6D, 0x00, true)
        )

        private data class CcMeta(val idx: Int, val nameEn: String, val nameTr: String, val critical: Boolean)

        private val P1_CC_META = listOf(
            CcMeta(0, "CarConfig Byte Count", "CarConfig Veri Uzunluğu", true),
            CcMeta(1, "CarConfig Checksum", "CarConfig Checksum", true),
            CcMeta(2, "Car Type", "Araç Kasa Tipi", true),
            CcMeta(3, "Doors", "Kapı Sayısı", true),
            CcMeta(4, "Gearbox", "Şanzıman Tipi", true),
            CcMeta(5, "Gearbox Variant", "Şanzıman Varyantı", true),
            CcMeta(6, "Tyre Circumference", "Lastik Yuvarlanma Çevresi", true),
            CcMeta(7, "Brake System", "Fren Sistemi", true),
            CcMeta(8, "Cruise Control", "Hız Sabitleyici (Cruise)", false),
            CcMeta(9, "Speed Warning Device", "Yüksek Hız Sesli Uyarı (GCC)", false),
            CcMeta(10, "Cluster Calibration", "Gösterge Kalibrasyon Sınıfı", true),
            CcMeta(11, "Steering Position", "Direksiyon Yönü (LHD/RHD)", true),
            CcMeta(12, "Climate Unit (CCM)", "Klima Ünitesi (CCM)", false),
            CcMeta(13, "Additional Heater", "Ek Yakıtlı Isıtıcı (Webasto)", false),
            CcMeta(14, "Extra Heater (PTC)", "Elektrikli Ek Isıtıcı (PTC)", false),
            CcMeta(15, "Mirror Puddle Lights", "Ayna Altı Zemin Işığı", false),
            CcMeta(16, "Seatbelt Reminder", "Emniyet Kemeri Uyarısı", false),
            CcMeta(17, "Auto-Dimming Mirror", "Otomatik Kararan İç Ayna", false),
            CcMeta(19, "Power Fold Mirrors", "Elektrikli Katlanır Ayna", false),
            CcMeta(20, "Memory Function", "Hafızalı Koltuk / Ayna", false),
            CcMeta(21, "Fuel Type", "Yakıt Türü", true),
            CcMeta(22, "Central Locking Type", "Merkezi Kilit Tipi", false),
            CcMeta(23, "Engine Code", "Motor Kodu / Hacmi", true),
            CcMeta(24, "Remote Key Frequency", "Kumanda RF Frekansı", true),
            CcMeta(25, "Trip Computer", "Yol Bilgisayarı", false),
            CcMeta(26, "Automatic Locking", "Hıza Duyarlı Otomatik Kilit", false),
            CcMeta(27, "Lock/Alarm Ack Signal", "Kilit/Alarm Onay Sinyali", false),
            CcMeta(29, "Factory Alarm", "Fabrika Sirenli Alarm", false),
            CcMeta(32, "Power / Charging Mgmt", "Akıllı Şarj Yönetimi", true),
            CcMeta(34, "Headlights Symmetry", "Far Işık Simetrisi", false),
            CcMeta(35, "DRL / Auto Headlight (JC)", "Gündüz Farı (DRL / JC Modu)", false),
            CcMeta(36, "Headlamp Level Adjuster", "Far Yükseklik Motoru", false),
            CcMeta(37, "Front Fog Lights", "Ön Sis Farları", false),
            CcMeta(38, "CEM Lighting Option", "CEM Aydınlatma Seçeneği", false),
            CcMeta(39, "Seat Heat Calibration", "Koltuk Isıtma Kalibrasyonu", false),
            CcMeta(40, "Display Language", "Gösterge Dili", false),
            CcMeta(41, "Fuel Tank Capacity", "Yakıt Deposu Hacmi", true),
            CcMeta(42, "Child Lock", "Arka Çocuk Kilidi", false),
            CcMeta(47, "Rain Sensor (RSM)", "Yağmur Sensörü (RSM)", false),
            CcMeta(48, "Keyless Entry/Go", "Anahtarsız Giriş (Keyless)", false),
            CcMeta(50, "CEM Body Parameter", "CEM Gövde Parametresi", false),
            CcMeta(53, "Audio Equipment", "Ses Sistemi / Amfi Profili", false),
            CcMeta(56, "Subwoofer", "Bagaj Subwoofer Yetkisi", false),
            CcMeta(57, "Rear Park Assist (PAM)", "Park Mesafe Sensörü (PAM)", false),
            CcMeta(60, "CEM System Option", "CEM Sistem Seçeneği", false),
            CcMeta(64, "CEM System Option", "CEM Sistem Seçeneği", false),
            CcMeta(68, "TPMS Mode", "Lastik Basınç İzleme (TPMS)", false),
            CcMeta(71, "CEM System Option", "CEM Sistem Seçeneği", false),
            CcMeta(76, "Headlamp Type", "Far Teknolojisi (Halojen/Xenon)", false),
            CcMeta(77, "Speed Limiter", "Hız Sınırlandırıcı", false),
            CcMeta(78, "CEM Lighting Option", "CEM Aydınlatma Seçeneği", false),
            CcMeta(79, "Headlamp Washer", "Far Yıkama Sistemi", false),
            CcMeta(80, "Unlock Setting", "Kapı Kilit Açma Kademesi", false),
            CcMeta(82, "Fog Light Function", "Sis Farı Fonksiyonu", false),
            CcMeta(85, "Service Interval", "Servis Aralığı", false),
            CcMeta(86, "Trailer Module (TRM)", "Çeki Demiri Modülü (TRM)", false),
            CcMeta(87, "Steering Wheel Module", "Direksiyon Tuş Modülü (SWM)", false),
            CcMeta(88, "Roof Hatch / Sunroof", "Sunroof / Tavan", false),
            CcMeta(91, "Dimmed Dipped Beams", "Kısılmış Gündüz Kısa Farı", false),
            CcMeta(96, "Sunroof Global Closing", "Kumandadan Sunroof Kapatma", false),
            CcMeta(97, "Power Steering Type", "Direksiyon Pompa Tipi", true),
            CcMeta(98, "DPF & ADM System", "DPF & ADM Katkı Sistemi", true),
            CcMeta(99, "Infotainment Protection", "Medya Hırsızlık Koruması", false),
            CcMeta(105, "CEM Extended Option", "CEM Genişletilmiş Parametre", false),
            CcMeta(110, "CEM Extended Option", "CEM Genişletilmiş Parametre", false),
            CcMeta(113, "CEM Extended Option", "CEM Genişletilmiş Parametre", false),
            CcMeta(114, "CEM Extended Option", "CEM Genişletilmiş Parametre", false),
            CcMeta(117, "CEM Extended Option", "CEM Genişletilmiş Parametre", false)
        )

        fun calculateV50ManualGear(speedKmh: Int?, rpm: Int?): String {
            if (speedKmh == null || rpm == null || speedKmh < 2 || rpm < 550) return "N"
            val k = speedKmh.toDouble() / (rpm.toDouble() / 1000.0)
            return when {
                k in 6.0..12.0 -> "1"
                k > 12.0 && k <= 19.8 -> "2"
                k > 19.8 && k <= 28.8 -> "3"
                k > 28.8 && k <= 38.8 -> "4"
                k > 38.8 && k <= 56.0 -> "5"
                else -> "N"
            }
        }

        fun calculateP1CarConfigChecksum(cc: ByteArray): Int {
            var sum = cc[0].toInt() and 0xFF
            val limit = cc.size.coerceAtMost(142)
            for (i in 2 until limit) {
                sum = (sum + (cc[i].toInt() and 0xFF)) and 0xFF
            }
            return sum
        }

        fun decodeVolvoBcdPartNumber(data: ByteArray, bcdOff: Int, bcdLen: Int, suffixOff: Int, suffixLen: Int): String {
            if (bcdOff < 0 || bcdLen <= 0 || bcdOff + bcdLen > data.size) return ""
            val sb = StringBuilder()
            for (i in 0 until bcdLen) {
                val b = data[bcdOff + i].toInt() and 0xFF
                val hi = (b shr 4) and 0x0F
                val lo = b and 0x0F
                if (hi > 9 || lo > 9) return ""
                sb.append(('0' + hi)).append(('0' + lo))
            }
            var digits = sb.toString().trimStart('0')
            if (digits.isEmpty()) digits = "0"
            if (suffixOff >= 0 && suffixLen > 0 && suffixOff + suffixLen <= data.size) {
                val sfx = StringBuilder()
                for (i in 0 until suffixLen) {
                    val c = (data[suffixOff + i].toInt() and 0xFF).toChar()
                    if (c in ' '..'~') sfx.append(c)
                }
                val sfxStr = sfx.toString().trim()
                if (sfxStr.isNotEmpty()) return "$digits $sfxStr"
            }
            return digits
        }

        fun decodeVolvoVinInfo(vin: String): Map<String, Any> {
            var model = "Volvo V50"
            var platform = "P1"
            var engine = "1.6D / D2 Diesel"
            var year = 2010
            if (vin.length >= 10) {
                when (vin.substring(3, 5).uppercase(Locale.US)) {
                    "MS" -> { model = "Volvo S40 II"; platform = "P1" }
                    "MW" -> { model = "Volvo V50"; platform = "P1" }
                    "MK" -> { model = "Volvo C30"; platform = "P1" }
                    "MC" -> { model = "Volvo C70 II"; platform = "P1" }
                    "MV" -> { model = "Volvo V40 II"; platform = "P1" }
                    "RS" -> { model = "Volvo S60 I"; platform = "P2" }
                    "SW" -> { model = "Volvo V70 II"; platform = "P2" }
                    "SZ" -> { model = "Volvo XC70 II"; platform = "P2" }
                    "TS" -> { model = "Volvo S80 I"; platform = "P2" }
                    "CM", "CZ", "CN", "CT" -> { model = "Volvo XC90 I"; platform = "P2" }
                    "FS" -> { model = "Volvo S60 II"; platform = "P3" }
                    "FW" -> { model = "Volvo V60"; platform = "P3" }
                    "DZ" -> { model = "Volvo XC60"; platform = "P3" }
                    "AS", "AR" -> { model = "Volvo S80 II"; platform = "P3" }
                    "BW" -> { model = "Volvo V70 III"; platform = "P3" }
                    "BZ" -> { model = "Volvo XC70 III"; platform = "P3" }
                }
                val yrTable = "ABCDEFGHJKLMNPRSTVWXY123456789"
                val yIdx = yrTable.indexOf(vin[9].uppercaseChar())
                if (yIdx >= 0) year = 2010 + yIdx
                if (vin.length >= 8) {
                    val ec = vin.substring(5, 7)
                    engine = when {
                        ec == "76" -> "1.6D D4164T (109 hp)"
                        ec == "84" -> "1.6 DRIVe D4162T (115 hp)"
                        ec == "75" -> "2.0D D4204T (136 hp)"
                        ec == "58" -> "D3 D5204T5 (150 hp)"
                        ec == "77" -> "D4 / D5 5-cyl"
                        else -> "Code $ec"
                    }
                }
            }
            return linkedMapOf(
                "vin" to vin,
                "model" to model,
                "platform" to platform,
                "year" to year,
                "engine" to engine
            )
        }
    }

    private fun latchReadOnly(reason: String, hwLatched: Boolean = false) {
        readOnlySession = true
        if (hwLatched) hardwareReadOnlyLatched = true
        if (readOnlyReason.isEmpty() || hwLatched) readOnlyReason = reason
        try {
            sendCommand("PTX_DEL 0", 150)
            sendCommand("PTX_DEL 1", 150)
        } catch (_: Exception) {
        }
    }

    fun setReadOnlyMode(enable: Boolean): Boolean {
        synchronized(diagLock) {
            if (enable) {
                latchReadOnly("USER_REQUESTED_READ_ONLY", false)
                return true
            }
            if (hardwareReadOnlyLatched) return false
            readOnlySession = false
            readOnlyReason = ""
            if (running) {
                try {
                    sendCommand("PTX_ADD 0 1 1 000FFFFE 1800 8 D800000000000000", 250, "OK PTX_ADD")
                    sendCommand("PTX_ADD 1 2 1 000FFFFE 1800 8 D800000000000000", 250, "OK PTX_ADD")
                } catch (_: Exception) {
                }
            }
            return true
        }
    }

    fun start() {
        port.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        port.dtr = true
        port.rts = true
        running = true
        readerThread = Thread({ readLoop() }, "TeensyRxReader").apply {
            isDaemon = true
            start()
        }
    }

    fun close() {
        running = false
        try { sendCommand("PTX_DEL 0", 120) } catch (_: Exception) {}
        try { sendCommand("PTX_DEL 1", 120) } catch (_: Exception) {}
        try { sendCommand("CLOSE 0", 200) } catch (_: Exception) {}
        try { readerThread?.interrupt() } catch (_: Exception) {}
        try { port.close() } catch (_: Exception) {}
    }

    private fun readLoop() {
        val tmp = ByteArray(8192)
        val lineBuf = StringBuilder(320)
        while (running) {
            try {
                val n = port.read(tmp, 40)
                if (n <= 0) continue
                for (i in 0 until n) {
                    val ch = tmp[i].toInt().and(0xFF).toChar()
                    if (ch == '\n') {
                        val line = lineBuf.toString().trim()
                        lineBuf.setLength(0)
                        if (line.isNotEmpty()) handleLine(line)
                    } else if (ch != '\r') {
                        if (lineBuf.length < 320) lineBuf.append(ch) else lineBuf.setLength(0)
                    }
                }
            } catch (e: IOException) {
                if (running) onLog("USB read error: ${e.message}")
                break
            } catch (_: Exception) {
                break
            }
        }
        running = false
    }

    private fun isDiagnosticCanId(extended: Boolean, id: Long): Boolean {
        return if (extended) {
            (id and 0xFFFF0000L) == 0x18DA0000L || (id and 1L) == 1L
        } else {
            id in 0x700L..0x7FFL
        }
    }

    private fun handleLine(line: String) {
        if (line.startsWith("RX ")) {
            parseDiagnosticRxLineFast(line)?.let { frame ->
                if (!diagRxFrames.offer(frame)) {
                    diagRxFrames.poll()
                    diagRxFrames.offer(frame)
                }
            }
        } else if (line.startsWith("KRX ")) {
            return
        } else {
            if (!cmdResponses.offer(line)) {
                cmdResponses.poll()
                cmdResponses.offer(line)
            }
        }
    }

    private fun parseDiagnosticRxLineFast(line: String): CanFrame? {
        val len = line.length
        if (len < 13) return null
        if (line[len - 1] == '1' && line[len - 2] == ' ') return null
        var p = 3
        if (p >= len) return null
        val bus = line[p] - '0'
        if (bus != 1 && bus != 2) return null
        p += 2
        if (p >= len) return null
        val ext = line[p] != '0'
        p += 2
        if (p >= len) return null
        var id = 0L
        var idDigits = 0
        while (p < len && line[p] != ' ') {
            val c = line[p]
            val nib = when {
                c in '0'..'9' -> c - '0'
                c in 'A'..'F' -> c - 'A' + 10
                c in 'a'..'f' -> c - 'a' + 10
                else -> return null
            }
            id = (id shl 4) or nib.toLong()
            idDigits++
            p++
        }
        if (idDigits == 0 || !isDiagnosticCanId(ext, id)) return null
        p++
        while (p < len && line[p] != ' ') p++
        p++
        if (p >= len) return null
        val dlc = line[p] - '0'
        if (dlc < 0 || dlc > 8) return null
        p += 2
        if (p >= len) return null
        val data = if (dlc == 0 || line[p] == '-') {
            ByteArray(0)
        } else {
            val out = ByteArray(dlc)
            for (i in 0 until dlc) {
                if (p + 1 >= len) break
                val hi = hexNib(line[p])
                val lo = hexNib(line[p + 1])
                out[i] = ((hi shl 4) or lo).toByte()
                p += 2
            }
            out
        }
        return CanFrame(bus, ext, id, data, false)
    }

    private fun hexNib(c: Char): Int = when {
        c in '0'..'9' -> c - '0'
        c in 'A'..'F' -> c - 'A' + 10
        c in 'a'..'f' -> c - 'a' + 10
        else -> 0
    }

    fun sendCommand(cmd: String, timeoutMs: Long = 500, expectedPrefix: String? = null): String? {
        synchronized(ioLock) {
            cmdResponses.clear()
            val bytes = (cmd + "\n").toByteArray(Charsets.US_ASCII)
            port.write(bytes, 300)
            if (expectedPrefix == null) {
                return cmdResponses.poll(timeoutMs, TimeUnit.MILLISECONDS)
            }
            val cmdToken = cmd.substringBefore(' ')
            val errPrefix = "ERR $cmdToken"
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0) return null
                val line = cmdResponses.poll(rem, TimeUnit.MILLISECONDS) ?: return null
                if (line.startsWith(expectedPrefix) || line.startsWith(errPrefix) || line == "ERR UNKNOWN_CMD") {
                    return line
                }
            }
        }
    }

    fun initDualCan(startReadOnly: Boolean = false): Pair<Boolean, String> {
        synchronized(diagLock) {
            val pong = sendCommand("PING", 500, "PONG") ?: return Pair(false, "No PING response from Teensy")
            val verResp = sendCommand("VER", 300, "OK VER")
            fwVersion = if (verResp != null && verResp.startsWith("OK VER")) {
                verResp.removePrefix("OK VER").trim()
            } else {
                pong.removePrefix("PONG").trim()
            }
            val hs = sendCommand("OPEN 1 500000", 500, "OK OPEN 1") ?: return Pair(false, "HS-CAN open failed")
            val ms = sendCommand("OPEN 2 125000", 500, "OK OPEN 2") ?: return Pair(false, "MS-CAN open failed")
            val diagResp = sendCommand("DIAG_ONLY 1", 200, "OK DIAG_ONLY")
            hwDiagFilterActive = (diagResp != null && diagResp.startsWith("OK DIAG_ONLY 1"))

            readOnlySession = startReadOnly
            hardwareReadOnlyLatched = false
            readOnlyReason = if (startReadOnly) "USER_REQUESTED_READ_ONLY" else ""

            if (!startReadOnly) {
                val keep = byteArrayOf(0xD8.toByte(), 0, 0, 0, 0, 0, 0, 0)
                txFrame(1, true, 0x000FFFFEL, keep)
                txFrame(2, true, 0x000FFFFEL, keep)
                sendCommand("PTX_ADD 0 1 1 000FFFFE 1800 8 D800000000000000", 300, "OK PTX_ADD")
                sendCommand("PTX_ADD 1 2 1 000FFFFE 1800 8 D800000000000000", 300, "OK PTX_ADD")
            }

            lastObdMode = -1
            lockedObdMode = -1
            supportedPids = null
            pidMask40Checked = false
            cachedCoolant = null; cachedAmbient = null; cachedBatt = null
            cachedEgr = null; cachedLoad = null; cachedFuelTemp = null
            cachedDpfSoot = null; cachedDpfDiff = null; cachedDpfTemp = null
            pollCounter = 0
            return Pair(hs.startsWith("OK") && ms.startsWith("OK"), if (fwVersion.isNotEmpty()) fwVersion else pong)
        }
    }

    private fun readHardwareVbattVolts(): Double? {
        val resp = sendCommand("VBATT", 250, "OK VBATT") ?: return null
        if (!resp.startsWith("OK VBATT ")) return null
        val mv = resp.removePrefix("OK VBATT ").trim().toIntOrNull() ?: return null
        return if (mv in 4500..20000) (mv / 100.0).roundToInt() / 10.0 else null
    }

    fun readVbattVolts(): Double? {
        synchronized(diagLock) {
            return readBatteryVoltageLocked()
        }
    }

    private fun readBatteryVoltageLocked(): Double? {
        readHardwareVbattVolts()?.let { cachedBatt = it; return it }
        if (supportedPids != null && isPidSupported(0x42)) {
            val batRx = queryObdPidLocked(0x42, 70)
            if (batRx != null && batRx.size >= 5) {
                val v = round1((((batRx[3].toInt() and 0xFF) * 256) + (batRx[4].toInt() and 0xFF)) / 1000.0)
                if (v in 5.0..20.0) { cachedBatt = v; return v }
            }
        }
        queryEcmDid22Locked(0x1172, 90)?.let { data ->
            if (data.isNotEmpty()) {
                val raw = if (data.size >= 2) {
                    ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                } else data[0].toInt() and 0xFF
                val v = round1(raw * (0.02 * 8192.0 / 2562.0))
                if (v in 5.0..20.0) { cachedBatt = v; return v }
            }
        }
        queryEcmD2WordSignalLocked(0x002F, 65)?.let { raw ->
            val v = round1(raw * 0.02)
            if (v in 5.0..20.0) { cachedBatt = v; return v }
        }
        return cachedBatt
    }

    private fun bytesToHexNoSpaces(data: ByteArray): String {
        if (data.isEmpty()) return "-"
        val sb = StringBuilder(data.size * 2)
        for (b in data) sb.append(String.format(Locale.US, "%02X", b.toInt() and 0xFF))
        return sb.toString()
    }

    private fun txFrame(bus: Int, extended: Boolean, id: Long, data: ByteArray): Boolean {
        val extFlag = if (extended) 1 else 0
        val cmd = "TX $bus $extFlag ${id.toString(16).uppercase(Locale.US)} ${data.size} ${bytesToHexNoSpaces(data)}"
        val resp = sendCommand(cmd, 250, "OK TX") ?: return false
        return resp == "OK TX"
    }

    private fun queryEcmD2WordSignalLocked(sigId: Int, timeoutMs: Long = 55): Int? {
        val hi = (sigId shr 8) and 0xFF
        val lo = sigId and 0xFF
        val req = intArrayOf(0xA6, hi, lo, 0x01)
        var resp = sendReceiveD2Locked(false, 0x11, req, timeoutMs)
        if (resp == null && !readOnlySession) {
            val keep = byteArrayOf(0xD8.toByte(), 0, 0, 0, 0, 0, 0, 0)
            if (txFrame(1, true, 0x000FFFFEL, keep)) {
                try { Thread.sleep(6) } catch (_: Exception) {}
                resp = sendReceiveD2Locked(false, 0x11, req, timeoutMs + 15)
            }
        }
        if (resp != null && resp.size >= 5 &&
            (resp[1].toInt() and 0xFF) == 0xE6 &&
            (resp[2].toInt() and 0xFF) == hi &&
            (resp[3].toInt() and 0xFF) == lo
        ) {
            return if (resp.size >= 6) {
                (resp[4].toInt() shl 8) or (resp[5].toInt() and 0xFF)
            } else {
                resp[4].toInt()
            }
        }
        return null
    }

    private fun drainRx(bus: Int? = null) {
        if (bus == null) {
            diagRxFrames.clear()
        } else {
            val keep = mutableListOf<CanFrame>()
            diagRxFrames.drainTo(keep)
            for (f in keep) if (f.bus != bus) diagRxFrames.offer(f)
        }
    }

    private fun parsePidMask(basePid: Int, rx: ByteArray, out: MutableSet<Int>) {
        if (rx.size < 7) return
        val mask = ((rx[3].toInt() and 0xFF) shl 24) or
            ((rx[4].toInt() and 0xFF) shl 16) or
            ((rx[5].toInt() and 0xFF) shl 8) or
            (rx[6].toInt() and 0xFF)
        for (bit in 0 until 32) {
            if ((mask and (1 shl (31 - bit))) != 0) out.add(basePid + bit + 1)
        }
    }

    private fun discoverSupportedPidsLocked() {
        val payload00 = byteArrayOf(0x02, 0x01, 0x00, 0, 0, 0, 0, 0)
        var rx00: ByteArray? = null
        for (m in 0..3) {
            tryObdMode(m, 0x00, payload00, 140)?.let {
                lockedObdMode = m
                lastObdMode = m
                rx00 = it
            }
            if (rx00 != null) break
        }
        val first = rx00 ?: return
        val found = mutableSetOf<Int>()
        parsePidMask(0x00, first, found)
        if (0x20 in found) {
            (queryObdPidLocked(0x20, 140) ?: queryObdPidLocked(0x20, 160))?.let { parsePidMask(0x20, it, found) }
        }
        if (0x40 in found) {
            val rx40 = queryObdPidLocked(0x40, 140) ?: queryObdPidLocked(0x40, 160)
            if (rx40 != null) { parsePidMask(0x40, rx40, found); pidMask40Checked = true }
        } else {
            pidMask40Checked = false
        }
        supportedPids = found
    }

    private fun isPidSupported(pid: Int): Boolean {
        val s = supportedPids ?: return true
        return pid in s
    }

    private fun queryObdPidLocked(pid: Int, timeoutMs: Long = 65): ByteArray? {
        val payload = byteArrayOf(0x02, 0x01, (pid and 0xFF).toByte(), 0, 0, 0, 0, 0)
        val locked = lockedObdMode
        if (locked in 0..3) return tryObdMode(locked, pid, payload, timeoutMs)
        val cached = lastObdMode
        if (cached in 0..3) tryObdMode(cached, pid, payload, timeoutMs)?.let { return it }
        for (m in 0..3) {
            if (m == cached) continue
            tryObdMode(m, pid, payload, timeoutMs)?.let { lastObdMode = m; return it }
        }
        return null
    }

    private fun tryObdMode(mode: Int, pid: Int, payload: ByteArray, timeoutMs: Long): ByteArray? {
        val ext = (mode == 0 || mode == 1)
        val txId = when (mode) {
            0 -> 0x18DA10F1L
            1 -> 0x18DB33F1L
            2 -> 0x7E0L
            else -> 0x7DFL
        }
        drainRx(1)
        if (!txFrame(1, ext, txId, payload)) return null
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val rem = deadline - System.currentTimeMillis()
            if (rem <= 0) return null
            val f = diagRxFrames.poll(rem, TimeUnit.MILLISECONDS) ?: return null
            if (f.bus != 1 || f.data.size < 4) continue
            val idMatch = when (mode) {
                0 -> f.extended && f.id == 0x18DAF110L
                1 -> f.extended && (f.id == 0x18DAF110L || (f.id and 0xFFFF0000L) == 0x18DA0000L)
                else -> !f.extended && f.id == 0x7E8L
            }
            if (!idMatch) continue
            if ((f.data[1].toInt() and 0xFF) == 0x41 && (f.data[2].toInt() and 0xFF) == (pid and 0xFF)) {
                return f.data
            }
        }
    }

    private fun queryEcmDid22Locked(did: Int, timeoutMs: Long = 75): ByteArray? {
        return queryIsoTpDid22Locked(false, 0x18DA10F1L, 0x18DAF110L, 0x7E0L, 0x7E8L, did, timeoutMs)
    }

    private fun queryIsoTpDid22Locked(
        msCan: Boolean,
        tx29: Long, rx29: Long,
        tx11: Long, rx11: Long,
        did: Int, timeoutMs: Long
    ): ByteArray? {
        val bus = if (msCan) 2 else 1
        val hi = (did shr 8) and 0xFF
        val lo = did and 0xFF
        val req = byteArrayOf(0x03, 0x22, hi.toByte(), lo.toByte(), 0, 0, 0, 0)
        val targets = if (!msCan && tx29 != 0L) {
            val prefer29 = (lockedObdMode != 2 && lockedObdMode != 3)
            if (prefer29) listOf(Triple(true, tx29, rx29), Triple(false, tx11, rx11))
            else listOf(Triple(false, tx11, rx11), Triple(true, tx29, rx29))
        } else {
            listOf(Triple(false, tx11, rx11))
        }

        for ((ext, txId, rxId) in targets) {
            drainRx(bus)
            if (!txFrame(bus, ext, txId, req)) continue
            var receivingMulti = false
            var expectedLen = 0
            val assembled = ArrayList<Byte>()
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0) break
                val f = diagRxFrames.poll(rem, TimeUnit.MILLISECONDS) ?: break
                if (f.bus != bus || f.extended != ext || f.id != rxId || f.data.size < 4) continue
                val pci = f.data[0].toInt() and 0xFF
                val ft = pci and 0xF0
                if (!receivingMulti && ft == 0x00) {
                    val sfLen = pci and 0x0F
                    val sid = f.data[1].toInt() and 0xFF
                    if (sid == 0x7F && (f.data[2].toInt() and 0xFF) == 0x22) return null
                    if (sfLen >= 4 && sid == 0x62 &&
                        (f.data[2].toInt() and 0xFF) == hi &&
                        (f.data[3].toInt() and 0xFF) == lo
                    ) {
                        val endIdx = (1 + sfLen).coerceAtMost(f.data.size)
                        return f.data.copyOfRange(4, endIdx)
                    }
                } else if (!receivingMulti && ft == 0x10 && f.data.size >= 6) {
                    val sid = f.data[2].toInt() and 0xFF
                    if (sid == 0x62 &&
                        (f.data[3].toInt() and 0xFF) == hi &&
                        (f.data[4].toInt() and 0xFF) == lo
                    ) {
                        receivingMulti = true
                        expectedLen = (((pci and 0x0F) shl 8) or (f.data[1].toInt() and 0xFF)) - 3
                        assembled.clear()
                        for (i in 5 until f.data.size) assembled.add(f.data[i])
                        txFrame(bus, ext, txId, byteArrayOf(0x30, 0x00, 0x00, 0, 0, 0, 0, 0))
                        if (assembled.size >= expectedLen) return assembled.take(expectedLen).toByteArray()
                    }
                } else if (receivingMulti && ft == 0x20) {
                    for (i in 1 until f.data.size) assembled.add(f.data[i])
                    if (assembled.size >= expectedLen) return assembled.take(expectedLen).toByteArray()
                }
            }
            if (!msCan && lockedObdMode in 0..1 && ext) break
        }
        return null
    }

    private fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0
    private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0

    fun readObdMetrics(fastMode: Boolean): Map<String, Any?> {
        synchronized(diagLock) {
            val out = linkedMapOf<String, Any?>()
            if (supportedPids == null) {
                discoverSupportedPidsLocked()
            } else if (!pidMask40Checked && (0x20 in (supportedPids ?: emptySet()))) {
                val cur = supportedPids!!.toMutableSet()
                if (0x40 !in cur) queryObdPidLocked(0x20, 100)?.let { parsePidMask(0x20, it, cur) }
                if (0x40 in cur) {
                    queryObdPidLocked(0x40, 100)?.let { parsePidMask(0x40, it, cur); pidMask40Checked = true }
                } else pidMask40Checked = true
                supportedPids = cur
            }
            pollCounter++

            // Core fast signals
            var rpm: Int? = null
            if (isPidSupported(0x0C)) {
                val rx = queryObdPidLocked(0x0C)
                if (rx != null && rx.size >= 5) rpm = (((rx[3].toInt() and 0xFF) * 256) + (rx[4].toInt() and 0xFF)) / 4
            }
            if (rpm == null) {
                queryEcmD2WordSignalLocked(0x002D, 50)?.let { if (it in 0..7500) rpm = it }
            }
            out["rpm"] = rpm

            var speed: Int? = null
            if (isPidSupported(0x0D)) {
                val rx = queryObdPidLocked(0x0D)
                if (rx != null && rx.size >= 4) speed = rx[3].toInt() and 0xFF
            }
            if (speed == null) {
                queryEcmD2WordSignalLocked(0x0032, 50)?.let { if (it in 0..30000) speed = (it / 100.0).roundToInt() }
            }
            out["speed_kmh"] = speed

            var boostAbs: Int? = null
            if (isPidSupported(0x0B)) {
                val rx = queryObdPidLocked(0x0B)
                if (rx != null && rx.size >= 4) boostAbs = (rx[3].toInt() and 0xFF) * 10
            }
            if (boostAbs == null) {
                queryEcmD2WordSignalLocked(0x003A, 50)?.let { if (it in 500..4000) boostAbs = it }
            }
            out["boost_abs_mbar"] = boostAbs
            out["boost_actual"] = boostAbs

            if (!isPidSupported(0x33) && rpm == 0 && boostAbs != null && boostAbs!! in 850..1080) {
                cachedBaro = boostAbs!!
            }

            // Target Boost Pressure (Volvo D2 0xA6 DID 0x007E on ECM 0x11)
            var boostTarget: Int? = null
            queryEcmD2WordSignalLocked(0x007E, 45)?.let { if (it in 500..4000) boostTarget = it }
            out["boost_target"] = boostTarget

            // Rail Pressure (bar)
            val railRx = if (isPidSupported(0x23)) queryObdPidLocked(0x23) else null
            val railBar = if (railRx != null && railRx.size >= 5) {
                round1((((railRx[3].toInt() and 0xFF) * 256) + (railRx[4].toInt() and 0xFF)) * 0.1)
            } else null
            out["rail_bar"] = railBar
            out["rail_pressure"] = railBar

            // MAF (g/s)
            var mafGps: Double? = null
            if (isPidSupported(0x10)) {
                val mafRx = queryObdPidLocked(0x10)
                if (mafRx != null && mafRx.size >= 5) {
                    mafGps = round2((((mafRx[3].toInt() and 0xFF) * 256) + (mafRx[4].toInt() and 0xFF)) / 100.0)
                }
            }
            if (mafGps == null) {
                queryEcmDid22Locked(0x0010)?.let { d ->
                    if (d.size >= 2) {
                        val raw = ((d[0].toInt() and 0xFF) shl 8) or (d[1].toInt() and 0xFF)
                        if (raw != 0xFFFF) mafGps = round2(raw / 100.0)
                    }
                }
            }
            if (mafGps == null) {
                queryEcmD2WordSignalLocked(0x002E, 45)?.let { if (it in 0..18000) mafGps = round2(it / 36.0) }
            }
            out["maf_gps"] = mafGps

            // Accelerator Pedal Position (%)
            var pedal: Double? = null
            if (supportedPids != null && isPidSupported(0x49)) {
                val rx = queryObdPidLocked(0x49)
                if (rx != null && rx.size >= 4) pedal = round1((rx[3].toInt() and 0xFF) * 100.0 / 255.0)
            }
            if (pedal == null) {
                queryEcmD2WordSignalLocked(0x0049, 50)?.let { raw ->
                    if (raw in -100..8600) pedal = round1(raw.coerceIn(0, 8192) * 100.0 / 8192.0)
                }
            }
            if (pedal == null && supportedPids != null && isPidSupported(0x11)) {
                val rx = queryObdPidLocked(0x11)
                if (rx != null && rx.size >= 4) pedal = round1((rx[3].toInt() and 0xFF) * 100.0 / 255.0)
            }
            out["pedal_pos"] = pedal

            // IAT (°C)
            var iat: Int? = null
            if (isPidSupported(0x0F)) {
                val rx = queryObdPidLocked(0x0F)
                if (rx != null && rx.size >= 4) iat = (rx[3].toInt() and 0xFF) - 40
            }
            if (iat == null) {
                queryEcmD2WordSignalLocked(0x0038, 45)?.let {
                    if (it in 2000..4500) iat = ((it * 0.1) - 273.15).roundToInt()
                }
            }
            out["intake_temp"] = iat

            // Secondary / Thermal / DPF / Voltage slots (time-sliced in fast mode)
            val firstCycle = (pollCounter <= 2)
            val slot = pollCounter % 30
            if (firstCycle || !fastMode || slot == 1) {
                var updated = false
                if (isPidSupported(0x05)) {
                    val rx = queryObdPidLocked(0x05)
                    if (rx != null && rx.size >= 4) { cachedCoolant = (rx[3].toInt() and 0xFF) - 40; updated = true }
                }
                if (!updated) {
                    queryEcmD2WordSignalLocked(0x002C, 45)?.let {
                        if (it in 2000..4500) cachedCoolant = ((it * 0.1) - 273.15).roundToInt()
                    }
                }
            }
            if (firstCycle || !fastMode || slot == 4) {
                var baroUpdated = false
                if (isPidSupported(0x33)) {
                    val rx = queryObdPidLocked(0x33)
                    if (rx != null && rx.size >= 4) {
                        val b = (rx[3].toInt() and 0xFF) * 10
                        if (b in 700..1150) { cachedBaro = b; baroUpdated = true }
                    }
                }
                if (!baroUpdated) {
                    queryEcmDid22Locked(0x1442)?.let { d ->
                        if (d.size >= 2) {
                            val raw = ((d[0].toInt() and 0xFF) shl 8) or (d[1].toInt() and 0xFF)
                            val mbar = if (raw in 70..115) raw * 10 else raw
                            if (mbar in 700..1150) { cachedBaro = mbar; baroUpdated = true }
                        }
                    }
                }
                if (!baroUpdated) {
                    queryEcmD2WordSignalLocked(0x0067, 45)?.let { if (it in 700..1150) cachedBaro = it }
                }
            }
            if (firstCycle || !fastMode || slot == 8) {
                readBatteryVoltageLocked()
            }
            if (firstCycle || !fastMode || slot == 12) {
                var egrUpdated = false
                if (isPidSupported(0x2C)) {
                    val rx = queryObdPidLocked(0x2C)
                    if (rx != null && rx.size >= 4) { cachedEgr = round1((rx[3].toInt() and 0xFF) * 100.0 / 255.0); egrUpdated = true }
                }
                if (!egrUpdated) {
                    queryEcmDid22Locked(0x0939)?.let { d ->
                        if (d.isNotEmpty()) { cachedEgr = round1((d[0].toInt() and 0xFF) * 100.0 / 255.0); egrUpdated = true }
                    }
                }
                if (!egrUpdated) {
                    queryEcmD2WordSignalLocked(0x00C8, 45)?.let {
                        if (it in -200..8600) cachedEgr = round1(it.coerceIn(0, 8192) * 100.0 / 8192.0)
                    }
                }
            }
            if (firstCycle || !fastMode || slot == 16) {
                if (isPidSupported(0x04)) {
                    val rx = queryObdPidLocked(0x04)
                    if (rx != null && rx.size >= 4) cachedLoad = round1((rx[3].toInt() and 0xFF) * 100.0 / 255.0)
                }
            }
            if (firstCycle || !fastMode || slot == 19) {
                var ambUpdated = false
                if (isPidSupported(0x46)) {
                    val rx = queryObdPidLocked(0x46)
                    if (rx != null && rx.size >= 4) { cachedAmbient = ((rx[3].toInt() and 0xFF) - 40).toDouble(); ambUpdated = true }
                }
                if (!ambUpdated) {
                    queryEcmD2WordSignalLocked(0x00F3, 45)?.let {
                        if (it in 2130..3580) { cachedAmbient = round1((it * 0.1) - 273.15); ambUpdated = true }
                    }
                }
                if (!ambUpdated) {
                    queryEcmD2WordSignalLocked(0x00EE, 45)?.let {
                        if (it in 2130..3580) cachedAmbient = round1((it * 0.1) - 273.15)
                    }
                }
            }
            if (firstCycle || !fastMode || slot == 22) {
                val ftRaw = queryEcmD2WordSignalLocked(0x0064, 45) ?: queryEcmD2WordSignalLocked(0x0062, 45)
                if (ftRaw != null && ftRaw in 2130..4330) cachedFuelTemp = round1((ftRaw * 0.1) - 273.15)
            }
            if (firstCycle || !fastMode || slot == 25) {
                queryEcmD2WordSignalLocked(0x003F, 45)?.let {
                    if (it in -500..5000) cachedDpfSoot = round1((it * 0.05).coerceAtLeast(0.0))
                }
            }
            if (firstCycle || !fastMode || slot == 28) {
                queryEcmD2WordSignalLocked(0x00AE, 45)?.let {
                    if (it in -100..2000) cachedDpfDiff = it.coerceAtLeast(0)
                }
                queryEcmD2WordSignalLocked(0x00A7, 45)?.let {
                    if (it in 2130..13000) cachedDpfTemp = ((it * 0.1) - 273.15).roundToInt()
                }
            }

            out["coolant_temp"] = cachedCoolant
            out["ambient_temp"] = cachedAmbient
            out["baro_mbar"] = cachedBaro
            out["battery_voltage"] = cachedBatt
            out["egr_pct"] = cachedEgr
            out["engine_load"] = cachedLoad
            out["fuel_temp"] = cachedFuelTemp
            out["dpf_soot_g"] = cachedDpfSoot
            out["dpf_diff_hpa"] = cachedDpfDiff
            out["dpf_temp_c"] = cachedDpfTemp

            out["boost_rel_bar"] = if (boostAbs != null) round2((boostAbs!! - cachedBaro) / 1000.0) else null
            out["boost_target_bar"] = if (boostTarget != null) round2((boostTarget!! - cachedBaro) / 1000.0) else null
            out["boost_err_mbar"] = if (boostAbs != null && boostTarget != null) (boostAbs!! - boostTarget!!) else null
            out["maf_mg_str"] = if (mafGps != null && rpm != null && rpm!! > 200) round1((mafGps!! * 30000.0) / rpm!!) else null
            out["gear_engaged"] = calculateV50ManualGear(speed, rpm)
            return out
        }
    }

    fun readFreezeFrame(): Map<String, Any?>? {
        synchronized(diagLock) {
            fun qFf(pid: Int): ByteArray? {
                val req = byteArrayOf(0x03, 0x02, (pid and 0xFF).toByte(), 0x00, 0, 0, 0, 0)
                val modes = listOf(Triple(true, 0x18DA10F1L, 0x18DAF110L), Triple(false, 0x7E0L, 0x7E8L))
                for ((ext, txId, rxId) in modes) {
                    drainRx(1)
                    if (!txFrame(1, ext, txId, req)) continue
                    val deadline = System.currentTimeMillis() + 140
                    while (true) {
                        val rem = deadline - System.currentTimeMillis()
                        if (rem <= 0) break
                        val f = diagRxFrames.poll(rem, TimeUnit.MILLISECONDS) ?: break
                        if (f.bus != 1 || f.extended != ext || f.id != rxId || f.data.size < 5) continue
                        if ((f.data[1].toInt() and 0xFF) == 0x42 && (f.data[2].toInt() and 0xFF) == pid) {
                            return f.data
                        }
                    }
                }
                return null
            }

            val dtcRx = qFf(0x02) ?: return null
            if (dtcRx.size < 6) return null
            val ffCode = decodeObdDtcWord(dtcRx[4].toInt() and 0xFF, dtcRx[5].toInt() and 0xFF) ?: return null
            val map = linkedMapOf<String, Any?>("code" to ffCode)
            qFf(0x0C)?.let { if (it.size >= 6) map["rpm"] = (((it[4].toInt() and 0xFF) * 256) + (it[5].toInt() and 0xFF)) / 4 }
            qFf(0x0D)?.let { if (it.size >= 5) map["speed_kmh"] = it[4].toInt() and 0xFF }
            qFf(0x04)?.let { if (it.size >= 5) map["load_pct"] = round1((it[4].toInt() and 0xFF) * 100.0 / 255.0) }
            qFf(0x05)?.let { if (it.size >= 5) map["coolant_temp"] = (it[4].toInt() and 0xFF) - 40 }
            qFf(0x23)?.let { if (it.size >= 6) map["fuel_pressure_bar"] = round1((((it[4].toInt() and 0xFF) * 256) + (it[5].toInt() and 0xFF)) * 0.1) }
            qFf(0x0B)?.let { if (it.size >= 5) map["map_mbar"] = (it[4].toInt() and 0xFF) * 10 }
            qFf(0x42)?.let { if (it.size >= 6) map["battery_v"] = round1((((it[4].toInt() and 0xFF) * 256) + (it[5].toInt() and 0xFF)) / 1000.0) }
            return map
        }
    }

    private fun decodeObdDtcWord(b1: Int, b2: Int): String? {
        if (b1 == 0 && b2 == 0) return null
        val prefix = when ((b1 shr 6) and 0x03) {
            0 -> 'P'
            1 -> 'C'
            2 -> 'B'
            else -> 'U'
        }
        val d1 = (b1 shr 4) and 0x03
        val d2 = b1 and 0x0F
        val d3 = (b2 shr 4) and 0x0F
        val d4 = b2 and 0x0F
        return String.format(Locale.US, "%c%d%X%X%X", prefix, d1, d2, d3, d4)
    }

    private fun queryObdDtcModeLocked(mode: Int, expectedResp: Int, out: MutableSet<Pair<String, String>>): Boolean {
        val req = byteArrayOf(0x01, (mode and 0xFF).toByte(), 0, 0, 0, 0, 0, 0)
        val targets = listOf(
            Triple(true, 0x18DA10F1L, true),
            Triple(true, 0x18DB33F1L, true),
            Triple(false, 0x7E0L, false),
            Triple(false, 0x7DFL, false)
        )
        var anyResp = false
        for ((ext, txId, is29) in targets) {
            drainRx(1)
            if (!txFrame(1, ext, txId, req)) continue
            var receivingMulti = false
            var lockedRxId = -1L
            var expectedLen = 0
            val payload = ArrayList<Int>()
            var txFcSent = false
            var gotThisTarget = false
            val deadline = System.currentTimeMillis() + 240
            while (true) {
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0) break
                val f = diagRxFrames.poll(rem, TimeUnit.MILLISECONDS) ?: break
                if (f.bus != 1 || f.extended != ext || f.data.size < 2) continue
                val idOk = if (is29) {
                    f.id == 0x18DAF110L || (txId == 0x18DB33F1L && (f.id and 0xFFFF0000L) == 0x18DA0000L)
                } else f.id == 0x7E8L
                if (!idOk) continue
                val pci = f.data[0].toInt() and 0xFF
                val ft = pci and 0xF0
                if (!receivingMulti && ft == 0x00) {
                    val sfLen = pci and 0x0F
                    val sid = f.data[1].toInt() and 0xFF
                    if (sfLen >= 1 && sid == expectedResp) {
                        anyResp = true; gotThisTarget = true; payload.clear()
                        for (i in 1..sfLen.coerceAtMost(f.data.size - 1)) payload.add(f.data[i].toInt() and 0xFF)
                        break
                    } else if (sfLen >= 3 && sid == 0x7F && f.data.size >= 4 && (f.data[2].toInt() and 0xFF) == mode) {
                        anyResp = true; gotThisTarget = true; break
                    }
                } else if (!receivingMulti && ft == 0x10 && f.data.size >= 5) {
                    if ((f.data[2].toInt() and 0xFF) == expectedResp) {
                        anyResp = true; gotThisTarget = true; receivingMulti = true; lockedRxId = f.id
                        expectedLen = ((pci and 0x0F) shl 8) or (f.data[1].toInt() and 0xFF)
                        payload.clear()
                        for (i in 2 until f.data.size) payload.add(f.data[i].toInt() and 0xFF)
                        if (!txFcSent) {
                            txFrame(1, ext, if (is29) 0x18DA10F1L else 0x7E0L, byteArrayOf(0x30, 0x00, 0x00, 0, 0, 0, 0, 0))
                            txFcSent = true
                        }
                    }
                } else if (receivingMulti && ft == 0x20 && f.id == lockedRxId) {
                    for (i in 1 until f.data.size) payload.add(f.data[i].toInt() and 0xFF)
                    if (payload.size >= expectedLen) break
                }
            }
            if (payload.size >= 3) {
                val trimmed = if (expectedLen > 0 && payload.size > expectedLen) payload.subList(0, expectedLen) else payload
                val startIdx = if ((trimmed.size - 2) % 2 == 0 && trimmed[1] * 2 <= (trimmed.size - 2)) 2 else 1
                var idx = startIdx
                while (idx + 1 < trimmed.size) {
                    decodeObdDtcWord(trimmed[idx], trimmed[idx + 1])?.let { out.add(Pair(it, "ECM")) }
                    idx += 2
                }
            }
            if (gotThisTarget) break
        }
        return anyResp
    }

    private fun sendReceiveD2Locked(msCan: Boolean, ecuAddr: Int, serviceBytes: IntArray, timeoutMs: Long): ByteArray? {
        if (serviceBytes.isEmpty()) return null
        val reqSrv = serviceBytes[0] and 0xFF
        // Transport-layer read-only allowlist (blocks 0xAF, 0xB2, 0xB8, 0xBE, 0xFF, etc. before USB write)
        if (readOnlySession && reqSrv !in P1_READ_ONLY_D2_SERVICES) {
            return null
        }

        val bus = if (msCan) 2 else 1
        val fullReq = ByteArray(1 + serviceBytes.size)
        fullReq[0] = (ecuAddr and 0xFF).toByte()
        for (i in serviceBytes.indices) fullReq[1 + i] = (serviceBytes[i] and 0xFF).toByte()

        drainRx(bus)
        val numFrames = (fullReq.size + 6) / 7
        for (f in 0 until numFrames) {
            val chunkLen = when {
                numFrames == 1 -> fullReq.size
                f == numFrames - 1 -> fullReq.size - f * 7
                else -> 7
            }
            val pci = when {
                numFrames == 1 -> 0xC8 or (chunkLen and 0x07)
                f == 0 -> 0x8F
                f == numFrames - 1 -> 0x48 or (chunkLen and 0x07)
                else -> 0x08 or (f and 0x07)
            }
            val frame = ByteArray(8)
            frame[0] = pci.toByte()
            for (b in 0 until chunkLen) frame[1 + b] = fullReq[f * 7 + b]
            if (!txFrame(bus, true, 0x000FFFFEL, frame)) return null
            if (numFrames > 1 && f + 1 < numFrames) Thread.sleep(4)
        }

        var receivingMulti = false
        var lockedRxId = -1L
        val assembled = ArrayList<Byte>()
        var deadline = System.currentTimeMillis() + timeoutMs

        while (true) {
            val rem = deadline - System.currentTimeMillis()
            if (rem <= 0) return null
            val fr = diagRxFrames.poll(rem, TimeUnit.MILLISECONDS) ?: return null
            if (fr.bus != bus || !fr.extended || fr.data.size < 3) continue
            if ((fr.id and 1L) == 0L) continue

            val pci = fr.data[0].toInt() and 0xFF
            val frameType = pci and 0xC0
            val msgType = (pci shr 3) and 0x07
            val isLast = (frameType == 0x40)
            if (!(msgType == 1 || msgType == 2 || (isLast && msgType == 0))) continue

            if (!receivingMulti && frameType == 0xC0) {
                if ((fr.data[1].toInt() and 0xFF) != (ecuAddr and 0xFF)) continue
                val sfLen = pci and 0x07
                if (sfLen < 2 || sfLen + 1 > fr.data.size) continue
                val respSrv = fr.data[2].toInt() and 0xFF
                if (respSrv == 0x7E && fr.data.size >= 4 && (fr.data[3].toInt() and 0xFF) == reqSrv) {
                    deadline = System.currentTimeMillis() + timeoutMs
                    continue
                }
                return fr.data.copyOfRange(1, 1 + sfLen)
            } else if (!receivingMulti && frameType == 0x80) {
                if ((fr.data[1].toInt() and 0xFF) != (ecuAddr and 0xFF)) continue
                receivingMulti = true
                lockedRxId = fr.id
                assembled.clear()
                for (i in 1 until fr.data.size) assembled.add(fr.data[i])
                deadline = System.currentTimeMillis() + timeoutMs
            } else if (receivingMulti && fr.id == lockedRxId) {
                val len = if (isLast) (pci and 0x07) else 7
                val copyLen = len.coerceAtMost(fr.data.size - 1)
                for (i in 1..copyLen) assembled.add(fr.data[i])
                if (isLast) return assembled.toByteArray()
                deadline = System.currentTimeMillis() + timeoutMs
            }
        }
    }

    private fun parseWordDtcs(modName: String, resp: ByteArray, subFn: Int, out: MutableSet<Pair<String, String>>) {
        val off = if (resp.size >= 3 && (resp[2].toInt() and 0xFF) == subFn) 3 else 2
        var idx = off
        while (idx + 1 < resp.size) {
            val dtc16 = ((resp[idx].toInt() and 0xFF) shl 8) or (resp[idx + 1].toInt() and 0xFF)
            if (dtc16 != 0 && dtc16 != 0xFFFF) {
                out.add(Pair(String.format(Locale.US, "%s-%04X", modName, dtc16), modName))
            }
            idx += 2
        }
    }

    private fun parseBitfieldDtcs(modName: String, resp: ByteArray, out: MutableSet<Pair<String, String>>) {
        val startIdx = if (resp.size >= 3 && (resp[2].toInt() and 0xFF) == 0x03) 3 else 2
        for (byteIdx in 0 until (resp.size - startIdx)) {
            val mask = resp[startIdx + byteIdx].toInt() and 0xFF
            for (bit in 0..7) {
                if ((mask and (1 shl bit)) != 0) {
                    val num = byteIdx * 8 + bit + 1
                    out.add(Pair(String.format(Locale.US, "%s-%04X", modName, num), modName))
                }
            }
        }
    }

    fun scanAllDtcs(): DtcResult {
        synchronized(diagLock) {
            val responded = linkedSetOf<String>()
            val dtcs = linkedSetOf<Pair<String, String>>()

            if (queryObdDtcModeLocked(0x03, 0x43, dtcs)) responded.add("ECM")
            if (queryObdDtcModeLocked(0x07, 0x47, dtcs)) responded.add("ECM")
            if ("ECM" !in responded && queryObdPidLocked(0x00, 120) != null) responded.add("ECM")

            if (!readOnlySession) {
                val keep = byteArrayOf(0xD8.toByte(), 0, 0, 0, 0, 0, 0, 0)
                txFrame(1, true, 0x000FFFFEL, keep)
                txFrame(2, true, 0x000FFFFEL, keep)
                try { Thread.sleep(15) } catch (_: Exception) {}
            }

            val d2DoneNames = hashSetOf<String>()
            for (t in P1_D2_TARGETS) {
                if (t.name in d2DoneNames) continue
                val r11 = sendReceiveD2Locked(t.msCan, t.nodeId, intArrayOf(0xAE, 0x11), 220)
                if (r11 != null && r11.size >= 2) {
                    val srv = r11[1].toInt() and 0xFF
                    if (srv == 0xEE) {
                        responded.add(t.name); d2DoneNames.add(t.name)
                        parseWordDtcs(t.name, r11, 0x11, dtcs)
                        continue
                    } else if (srv == 0x7F) {
                        responded.add(t.name)
                    }
                }
                val r01 = sendReceiveD2Locked(t.msCan, t.nodeId, intArrayOf(0xAE, 0x01), 150)
                if (r01 != null && r01.size >= 2) {
                    val srv = r01[1].toInt() and 0xFF
                    if (srv == 0xEE) {
                        responded.add(t.name); d2DoneNames.add(t.name)
                        parseWordDtcs(t.name, r01, 0x01, dtcs)
                    } else if (srv == 0x7F) {
                        responded.add(t.name)
                        val r02 = sendReceiveD2Locked(t.msCan, t.nodeId, intArrayOf(0xAE, 0x02), 130)
                        if (r02 != null && r02.size >= 2 && (r02[1].toInt() and 0xFF) == 0xEE) {
                            d2DoneNames.add(t.name); parseWordDtcs(t.name, r02, 0x02, dtcs)
                        } else {
                            val r03 = sendReceiveD2Locked(t.msCan, t.nodeId, intArrayOf(0xAE, 0x03), 130)
                            if (r03 != null && r03.size >= 2 && (r03[1].toInt() and 0xFF) == 0xEE) {
                                d2DoneNames.add(t.name); parseBitfieldDtcs(t.name, r03, dtcs)
                            }
                        }
                    }
                }
            }

            // MY2011-2012 P1 PJB 0x4F MS-CAN read-only fallback (auto-latches READ_ONLY_SESSION_LOCK)
            if ("CEM" !in responded) {
                val r4f = sendReceiveD2Locked(true, 0x4F, intArrayOf(0xAE, 0x11), 220)
                if (r4f != null && r4f.size >= 2) {
                    val srv = r4f[1].toInt() and 0xFF
                    if (srv == 0xEE || srv == 0x7F) {
                        latchReadOnly("PJB_0x4F_MS_CAN", true)
                        responded.add("CEM")
                        if (srv == 0xEE) parseWordDtcs("CEM", r4f, 0x11, dtcs)
                    }
                }
            }
            return DtcResult(responded.toList(), dtcs.toList())
        }
    }

    private fun clearObdMode04Locked(): Boolean {
        if (readOnlySession) return false
        val obd04 = byteArrayOf(0x01, 0x04, 0, 0, 0, 0, 0, 0)
        val targets = listOf(
            Triple(true, 0x18DA10F1L, true),
            Triple(true, 0x18DB33F1L, true),
            Triple(false, 0x7E0L, false),
            Triple(false, 0x7DFL, false)
        )
        for ((ext, txId, is29) in targets) {
            drainRx(1)
            if (!txFrame(1, ext, txId, obd04)) continue
            val deadline = System.currentTimeMillis() + 260
            while (true) {
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0) break
                val f = diagRxFrames.poll(rem, TimeUnit.MILLISECONDS) ?: break
                if (f.bus != 1 || f.extended != ext || f.data.size < 2) continue
                val idOk = if (is29) (f.id and 0xFFFF0000L) == 0x18DA0000L else f.id == 0x7E8L
                if (!idOk) continue
                if ((f.data[1].toInt() and 0xFF) == 0x44) return true
            }
        }
        return false
    }

    fun clearAllDtcs(): List<String> {
        synchronized(diagLock) {
            if (readOnlySession) return emptyList()
            val cleared = linkedSetOf<String>()
            if (clearObdMode04Locked()) cleared.add("ECM")
            val keep = byteArrayOf(0xD8.toByte(), 0, 0, 0, 0, 0, 0, 0)
            txFrame(1, true, 0x000FFFFEL, keep)
            txFrame(2, true, 0x000FFFFEL, keep)
            try { Thread.sleep(20) } catch (_: Exception) {}
            for (t in P1_D2_TARGETS) {
                val r11 = sendReceiveD2Locked(t.msCan, t.nodeId, intArrayOf(0xAF, 0x11), 240)
                if (r11 != null && r11.size >= 2 && (r11[1].toInt() and 0xFF) == 0xEF) {
                    cleared.add(t.name); continue
                }
                val r01 = sendReceiveD2Locked(t.msCan, t.nodeId, intArrayOf(0xAF, 0x01), 180)
                if (r01 != null && r01.size >= 2 && (r01[1].toInt() and 0xFF) == 0xEF) {
                    cleared.add(t.name)
                }
            }
            return cleared.toList()
        }
    }

    private fun extractVin(resp: ByteArray, skipHeader: Int): String? {
        if (resp.size < skipHeader + 17) return null
        val sb = StringBuilder()
        for (i in skipHeader until resp.size) {
            val c = (resp[i].toInt() and 0xFF).toChar()
            if (c in '0'..'9' || c in 'A'..'Z') sb.append(c)
            if (sb.length == 17) break
        }
        if (sb.length != 17) return null
        val cand = sb.toString()
        if (cand.startsWith("YV1") || cand.startsWith("YV4")) return cand
        val rev = cand.reversed()
        if (rev.startsWith("YV1") || rev.startsWith("YV4")) return rev
        return null
    }

    fun readVehicleVin(): String? {
        synchronized(diagLock) {
            val d2Nodes = intArrayOf(0x40, 0x50, 0x7A, 0x11)
            val blocks = intArrayOf(0xFB, 0xF0, 0xF8)
            for (node in d2Nodes) {
                for (blk in blocks) {
                    val r = sendReceiveD2Locked(false, node, intArrayOf(0xB9, blk), 220)
                    if (r != null && r.size >= 20 && (r[1].toInt() and 0xFF) == 0xF9) {
                        extractVin(r, 3)?.let { return it }
                    }
                }
            }
            // MS-CAN PJB 0x4F read-only VIN check (never 0xB8!)
            for (blk in blocks) {
                val r = sendReceiveD2Locked(true, 0x4F, intArrayOf(0xB9, blk), 240)
                if (r != null && r.size >= 20 && (r[1].toInt() and 0xFF) == 0xF9) {
                    latchReadOnly("PJB_0x4F_MS_CAN", true)
                    extractVin(r, 3)?.let { return it }
                }
            }
            // UDS 0x22 F1 90 on CEM / ECM
            queryIsoTpDid22Locked(false, 0x18DA10F1L, 0x18DAF110L, 0x7E0L, 0x7E8L, 0xF190, 280)?.let { d ->
                extractVin(byteArrayOf(0, 0, 0) + d, 3)?.let { return it }
            }
            queryIsoTpDid22Locked(false, 0L, 0L, 0x726L, 0x72EL, 0xF190, 280)?.let { d ->
                extractVin(byteArrayOf(0, 0, 0) + d, 3)?.let { return it }
            }
            return readVinObdLocked(350)
        }
    }

    private fun readVinObdLocked(timeoutMs: Long): String? {
        val req = byteArrayOf(0x02, 0x09, 0x02, 0, 0, 0, 0, 0)
        val modes = listOf(
            Triple(true, 0x18DA10F1L, true),
            Triple(true, 0x18DB33F1L, true),
            Triple(false, 0x7E0L, false),
            Triple(false, 0x7DFL, false)
        )
        for ((ext, txId, is29) in modes) {
            drainRx(1)
            if (!txFrame(1, ext, txId, req)) continue
            val vinBytes = ArrayList<Byte>()
            var txFcSent = false
            var lockedRxId = -1L
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0) break
                val f = diagRxFrames.poll(rem, TimeUnit.MILLISECONDS) ?: break
                if (f.bus != 1 || f.extended != ext || f.data.size < 4) continue
                val idOk = if (is29) (f.id and 0xFFFF0000L) == 0x18DA0000L else f.id == 0x7E8L
                if (!idOk) continue
                val pci = f.data[0].toInt() and 0xFF
                val ft = pci and 0xF0
                if (ft == 0x10 && f.data.size >= 8 && (f.data[2].toInt() and 0xFF) == 0x49 && (f.data[3].toInt() and 0xFF) == 0x02) {
                    lockedRxId = f.id
                    vinBytes.clear()
                    for (i in 5 until f.data.size) vinBytes.add(f.data[i])
                    if (!txFcSent) {
                        txFrame(1, ext, if (is29) 0x18DA10F1L else 0x7E0L, byteArrayOf(0x30, 0x00, 0x00, 0, 0, 0, 0, 0))
                        txFcSent = true
                    }
                } else if (ft == 0x20 && f.id == lockedRxId) {
                    for (i in 1 until f.data.size) vinBytes.add(f.data[i])
                    if (vinBytes.size >= 17) {
                        val vin = String(vinBytes.take(17).toByteArray(), Charsets.US_ASCII)
                            .trim { it <= ' ' || it == '\u0000' }
                        if (vin.length == 17 && vin.all { it.isLetterOrDigit() }) return vin
                        break
                    }
                }
            }
        }
        return null
    }

    private fun formatIdentBytes(buf: ByteArray, startIdx: Int): String {
        val ascii = StringBuilder()
        var printable = 0
        var total = 0
        for (i in startIdx until buf.size) {
            val c = buf[i].toInt() and 0xFF
            if (c == 0x00 || c == 0xFF) continue
            total++
            if (c in 0x20..0x7E) {
                printable++
                ascii.append(c.toChar())
            }
        }
        val str = ascii.toString().trim()
        if (str.isNotEmpty() && printable * 2 >= total) return str
        val hex = StringBuilder()
        val end = (startIdx + 12).coerceAtMost(buf.size)
        for (i in startIdx until end) {
            if (hex.isNotEmpty()) hex.append(' ')
            hex.append(String.format(Locale.US, "%02X", buf[i].toInt() and 0xFF))
        }
        return hex.toString()
    }

    fun readAllEcuIdentities(): List<EcuIdentItem> {
        synchronized(diagLock) {
            val out = ArrayList<EcuIdentItem>()
            if (!readOnlySession) {
                val keep = byteArrayOf(0xD8.toByte(), 0, 0, 0, 0, 0, 0, 0)
                txFrame(1, true, 0x000FFFFEL, keep)
                txFrame(2, true, 0x000FFFFEL, keep)
                try { Thread.sleep(15) } catch (_: Exception) {}
            }
            for (t in IDENT_TARGETS) {
                var found: EcuIdentItem? = null
                val nodes = if (t.d2Node2 != 0) intArrayOf(t.d2Node1, t.d2Node2) else intArrayOf(t.d2Node1)
                for (node in nodes) {
                    val f0 = sendReceiveD2Locked(t.d2MsCan, node, intArrayOf(0xB9, 0xF0), 170)
                    if (f0 != null && f0.size >= 11 && (f0[1].toInt() and 0xFF) == 0xF9) {
                        var pn = decodeVolvoBcdPartNumber(f0, 3, 5, 8, 3)
                        if (pn.isEmpty()) pn = formatIdentBytes(f0, 3)
                        val diag = if (f0.size >= 18) decodeVolvoBcdPartNumber(f0, 11, 4, 15, 3) else ""
                        val swParts = mutableListOf<String>()
                        val f5 = sendReceiveD2Locked(t.d2MsCan, node, intArrayOf(0xB9, 0xF5), 170)
                        if (f5 != null && f5.size >= 11 && (f5[1].toInt() and 0xFF) == 0xF9) {
                            var off = 3
                            while (off + 8 <= f5.size) {
                                val sw = decodeVolvoBcdPartNumber(f5, off, 5, off + 5, 3)
                                if (sw.isNotEmpty()) swParts.add(sw)
                                off += 12
                            }
                        }
                        val swStr = listOfNotNull(
                            diag.ifEmpty { null },
                            swParts.takeIf { it.isNotEmpty() }?.joinToString(", ")
                        ).joinToString(" | ")
                        found = EcuIdentItem(
                            module = t.name,
                            bus = if (t.d2MsCan) "MS-CAN" else "HS-CAN",
                            partNumber = pn,
                            hwInfo = String.format(Locale.US, "D2 0x%02X", node),
                            swInfo = swStr,
                            serial = "",
                            protocol = "D2 B9"
                        )
                        break
                    }
                    val b00 = sendReceiveD2Locked(t.d2MsCan, node, intArrayOf(0xB9, 0x00), 130)
                        ?: sendReceiveD2Locked(t.d2MsCan, node, intArrayOf(0xB9, 0xF1), 130)
                    if (b00 != null && b00.size > 3 && (b00[1].toInt() and 0xFF) == 0xF9) {
                        val b01 = sendReceiveD2Locked(t.d2MsCan, node, intArrayOf(0xB9, 0x01), 130)
                        found = EcuIdentItem(
                            module = t.name,
                            bus = if (t.d2MsCan) "MS-CAN" else "HS-CAN",
                            partNumber = formatIdentBytes(b00, 3),
                            hwInfo = String.format(Locale.US, "D2 0x%02X", node),
                            swInfo = if (b01 != null && b01.size > 3 && (b01[1].toInt() and 0xFF) == 0xF9) formatIdentBytes(b01, 3) else "",
                            serial = "",
                            protocol = "D2 B9"
                        )
                        break
                    }
                }
                if (found == null && t.name == "CEM") {
                    val f0pjb = sendReceiveD2Locked(true, 0x4F, intArrayOf(0xB9, 0xF0), 200)
                    if (f0pjb != null && f0pjb.size >= 11 && (f0pjb[1].toInt() and 0xFF) == 0xF9) {
                        latchReadOnly("PJB_0x4F_MS_CAN", true)
                        var pn = decodeVolvoBcdPartNumber(f0pjb, 3, 5, 8, 3)
                        if (pn.isEmpty()) pn = formatIdentBytes(f0pjb, 3)
                        found = EcuIdentItem("CEM", "MS-CAN", pn, "PJB 0x4F (RO)", "", "", "D2 B9")
                    }
                }
                if (found == null) {
                    val udsPn = queryIsoTpDid22Locked(t.udsMsCan, 0L, 0L, t.udsTx, t.udsRx, 0xF187, 130)
                    if (udsPn != null && udsPn.isNotEmpty()) {
                        val udsSw = queryIsoTpDid22Locked(t.udsMsCan, 0L, 0L, t.udsTx, t.udsRx, 0xF195, 130)
                        found = EcuIdentItem(
                            module = t.name,
                            bus = if (t.udsMsCan) "MS-CAN" else "HS-CAN",
                            partNumber = formatIdentBytes(udsPn, 0),
                            hwInfo = String.format(Locale.US, "UDS 0x%03X", t.udsTx),
                            swInfo = if (udsSw != null) formatIdentBytes(udsSw, 0) else "",
                            serial = "",
                            protocol = "UDS 22"
                        )
                    }
                }
                if (found != null) out.add(found)
            }
            return out
        }
    }

    private fun describeCcValue(idx: Int, v: Int, tr: Boolean): String = when (idx) {
        0 -> if (tr) "Parametre Uzunluğu ($v bayt)" else "Byte Count ($v bytes)"
        1 -> if (tr) "8-bit Toplam Checksum" else "8-bit Additive Checksum"
        2 -> when (v) {
            1 -> "Volvo S40 II"
            2 -> "Volvo V50 / C30"
            3 -> "Volvo V50"
            4 -> "Volvo C70 II"
            5 -> "Volvo C30"
            else -> if (tr) "Kasa #$v" else "Body #$v"
        }
        3 -> if (v == 2) (if (tr) "5 Kapı" else "5-Door") else "#$v"
        6 -> when (v) {
            0x01 -> "1905 mm"
            0x02 -> "1920 mm"
            0x03 -> "1935 mm"
            0x04 -> "1950 mm"
            0x05 -> "1965 mm"
            0x06 -> "1980 mm"
            0x07 -> "1995 mm (205/50 R17)"
            0x08 -> "2010 mm (245/40 R18 Std)"
            0x09 -> "2025 mm"
            0x0A -> "2040 mm (245/40 R18 GPS)"
            else -> if (tr) "Lastik Sınıf #$v" else "Tyre Class #$v"
        }
        8 -> if (v <= 1) (if (tr) "Kapalı" else "Off") else (if (v == 2) "Cruise Control" else "ACC")
        9 -> if (v <= 1) (if (tr) "Kapalı" else "Off") else (if (tr) "Açık (120 km/s)" else "On (120 km/h)")
        11 -> if (v == 1) "LHD" else "RHD"
        12 -> if (v == 3) "ECC" else if (v <= 1) (if (tr) "Yok/Temel" else "None") else "CCM #$v"
        15 -> if (v <= 1) (if (tr) "Kapalı" else "Off") else (if (tr) "Açık (Ayna Altı)" else "On (Puddle)")
        16 -> if (v <= 1) (if (tr) "Sessiz" else "Silent") else (if (tr) "Açık" else "On")
        19 -> if (v <= 1) (if (tr) "Kapalı" else "Off") else (if (tr) "Katlanır Açık" else "Power Fold On")
        21 -> if (v == 2) (if (tr) "Dizel" else "Diesel") else (if (v == 1) (if (tr) "Benzin" else "Petrol") else "#$v")
        23 -> if (v == 0x29) "1.6D D4164T" else String.format(Locale.US, "0x%02X", v)
        25 -> if (v <= 1) (if (tr) "Kapalı" else "Off") else (if (tr) "Açık (Tip-$v)" else "On (Type-$v)")
        26 -> if (v <= 1) (if (tr) "Kapalı" else "Off") else (if (tr) "Açık" else "On")
        29 -> if (v <= 1) (if (tr) "Yok" else "None") else (if (tr) "Alarm Açık" else "Alarm On")
        35 -> when (v) {
            0x01 -> "0x01 ZERO/DIP"
            0x02 -> "0x02 STDLIGHT"
            0x03 -> "0x03 ALL/DIP"
            0x04 -> "0x04 DRL 0P"
            0x05 -> "0x05 DRL A"
            0x06 -> "0x06 DRL DA"
            else -> String.format(Locale.US, "JC 0x%02X", v)
        }
        37 -> if (v <= 1) (if (tr) "Yok/Kapalı" else "Off") else (if (tr) "Ön Sis Açık" else "Front Fog On")
        47 -> if (v <= 1) (if (tr) "Yok" else "Off") else (if (tr) "RSM Açık" else "RSM On")
        48 -> if (v <= 1) (if (tr) "Yok" else "Off") else "Keyless On"
        56 -> if (v <= 1) (if (tr) "Yok" else "Off") else "Subwoofer On"
        57 -> if (v <= 1) (if (tr) "Yok" else "Off") else (if (v == 2) "PAM Rear" else "PAM F+R")
        68 -> if (v <= 1) (if (tr) "Kapalı" else "Off") else (if (v == 2) "iTPMS" else "dTPMS")
        76 -> when {
            v <= 1 -> "Halogen T1"
            v == 2 -> "Halogen T2"
            v == 3 -> "Bi-Xenon"
            else -> "ABL Xenon/LED"
        }
        77 -> if (v <= 1) (if (tr) "Yok" else "Off") else "Limiter #$v"
        79 -> if (v <= 1) (if (tr) "Yok" else "Off") else (if (tr) "Açık" else "On")
        80 -> if (v <= 1) (if (tr) "Tek Kademe" else "Single") else (if (tr) "2 Kademe" else "Two-Step")
        86 -> if (v <= 1) (if (tr) "Yok" else "Off") else "TRM On"
        96 -> if (v <= 1) (if (tr) "Kapalı" else "Off") else (if (tr) "Açık" else "On")
        98 -> if (v == 2) "DPF + ADM" else "#$v"
        else -> if (v == 0) "0x00" else if (v == 1) (if (tr) "Tip-1 / Kapalı" else "Type-1 / Off") else if (v == 2) (if (tr) "Tip-2 / Açık" else "Type-2 / On") else "$v"
    }

    fun readP1CarConfig(isTr: Boolean = false): P1CarConfigResult {
        synchronized(diagLock) {
            val candidates = listOf(
                Triple(false, 0x50, "CEM 0x50 (HS-CAN)"),
                Triple(false, 0x40, "CEM 0x40 (HS-CAN)"),
                Triple(true, 0x4F, "PJB 0x4F (MS-CAN · RO)")
            )
            for ((msCan, node, label) in candidates) {
                val r1 = sendReceiveD2Locked(msCan, node, intArrayOf(0xB9, 0xFC), 600) ?: continue
                if (r1.size < 4 || (r1[1].toInt() and 0xFF) != 0xF9 || (r1[2].toInt() and 0xFF) != 0xFC) continue
                val cc1 = r1.copyOfRange(3, r1.size)
                if (cc1.size != 142 || (cc1[0].toInt() and 0xFF) != 0x8C) {
                    return P1CarConfigResult(
                        success = false,
                        errorCode = "INVALID_LENGTH",
                        error = if (isTr) {
                            "Geçersiz CarConfig boyutu/başlığı (${cc1.size} B, beklenen 142 B & 0x8C)."
                        } else {
                            "Invalid CarConfig length/header (${cc1.size} B, expected 142 B & 0x8C)."
                        }
                    )
                }
                val r2 = sendReceiveD2Locked(msCan, node, intArrayOf(0xB9, 0xFC), 600)
                if (r2 == null || r2.size != r1.size || !r2.contentEquals(r1)) {
                    return P1CarConfigResult(
                        success = false,
                        errorCode = "READ_MISMATCH",
                        error = if (isTr) {
                            "Ardışık 2x CarConfig okuması birebir eşleşmedi; tekrar deneyin."
                        } else {
                            "Consecutive 2x CarConfig reads did not match identically; please retry."
                        }
                    )
                }
                if (msCan && node == 0x4F) {
                    latchReadOnly("PJB_0x4F_MS_CAN", true)
                }
                val stored = cc1[1].toInt() and 0xFF
                val calc = calculateP1CarConfigChecksum(cc1)
                val rows = P1_CC_META.map { m ->
                    val v = cc1[m.idx].toInt() and 0xFF
                    P1CarConfigRow(
                        byteIndex = m.idx,
                        cpuAddr = String.format(Locale.US, "$%04X", 0xC100 + m.idx),
                        value = v,
                        hex = String.format(Locale.US, "0x%02X", v),
                        nameTr = m.nameTr,
                        nameEn = m.nameEn,
                        valueTr = describeCcValue(m.idx, v, true),
                        valueEn = describeCcValue(m.idx, v, false),
                        criticalHw = m.critical
                    )
                }
                val rawHex = cc1.joinToString(" ") { String.format(Locale.US, "%02X", it.toInt() and 0xFF) }
                return P1CarConfigResult(
                    success = true,
                    source = label,
                    readOnly = readOnlySession || (msCan && node == 0x4F),
                    checksumHex = String.format(Locale.US, "0x%02X", stored),
                    checksumValid = (stored == calc),
                    rawHex = rawHex,
                    rows = rows
                )
            }
            return P1CarConfigResult(
                success = false,
                errorCode = "NO_RESPONSE",
                error = if (isTr) {
                    "CEM / PJB (0x50 / 0x40 / 0x4F) CarConfig B9 FC yanıtı alınamadı."
                } else {
                    "No CarConfig B9 FC response from CEM / PJB (0x50 / 0x40 / 0x4F)."
                }
            )
        }
    }
}

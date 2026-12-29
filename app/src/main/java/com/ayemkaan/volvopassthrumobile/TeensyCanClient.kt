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

class TeensyCanClient(
    private val port: UsbSerialPort,
    private val onLog: (String) -> Unit
) {
    private val ioLock = Any()
    private val diagLock = Any()
    // Dedicated diagnostic RX queue so high-rate normal vehicle CAN frames never evict diagnostic replies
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

    // 0 = 29-bit physical ECM 0x18DA10F1, 1 = 29-bit functional 0x18DB33F1, 2 = 11-bit 0x7E0, 3 = 11-bit 0x7DF
    @Volatile
    private var lastObdMode: Int = -1
    @Volatile
    private var lockedObdMode: Int = -1
    @Volatile
    private var supportedPids: Set<Int>? = null
    @Volatile
    private var pidMask40Checked: Boolean = false

    // Slow PID / DID background caches (refreshed round-robin in fast mode, every cycle in full mode)
    @Volatile private var cachedCoolant: Int? = null
    @Volatile private var cachedBaro: Int = 1013
    @Volatile private var cachedBatt: Double? = null
    @Volatile private var cachedEgr: Double? = null
    @Volatile private var cachedLoad: Double? = null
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
        try {
            sendCommand("CLOSE 0", 200)
        } catch (_: Exception) {
        }
        try {
            readerThread?.interrupt()
        } catch (_: Exception) {
        }
        try {
            port.close()
        } catch (_: Exception) {
        }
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
            // 29-bit ISO 15765-4 OBD/UDS replies (0x18DAF1xx) or Volvo D2 replies (odd 29-bit CAN IDs, e.g. 0x00400021)
            (id and 0xFFFF0000L) == 0x18DA0000L || (id and 1L) == 1L
        } else {
            // 11-bit OBD/UDS replies (0x700..0x7FF)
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
            // Ignore K-Line unsolicited frames while operating Dual-CAN on Volvo P1/P2
            return
        } else {
            if (!cmdResponses.offer(line)) {
                cmdResponses.poll()
                cmdResponses.offer(line)
            }
        }
    }

    /**
     * Zero-split fast parser for Teensy "RX <bus> <ext> <hexId> <tsUs> <dlc> <hexPayload> <echo>" lines.
     * Rejects non-diagnostic broadcast CAN traffic before allocating Lists or ByteArrays.
     */
    private fun parseDiagnosticRxLineFast(line: String): CanFrame? {
        val len = line.length
        if (len < 13) return null
        // Quick echo rejection: last char is '1' on loopback echo ("... 1")
        if (line[len - 1] == '1' && line[len - 2] == ' ') return null

        var p = 3 // skip "RX "
        if (p >= len) return null
        val bus = line[p] - '0'
        if (bus != 1 && bus != 2) return null
        p += 2 // skip "<bus> "
        if (p >= len) return null
        val ext = line[p] != '0'
        p += 2 // skip "<ext> "
        if (p >= len) return null

        // Parse hex CAN ID in-place without substring allocation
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

        p++ // skip space before timestamp
        while (p < len && line[p] != ' ') p++ // skip timestamp
        p++ // skip space before dlc
        if (p >= len) return null
        val dlc = line[p] - '0'
        if (dlc < 0 || dlc > 8) return null
        p += 2 // skip "<dlc> "
        if (p >= len) return null

        val data = if (dlc == 0 || line[p] == '-') {
            ByteArray(0)
        } else {
            val out = ByteArray(dlc)
            for (i in 0 until dlc) {
                if (p + 1 >= len) break
                val hiC = line[p]
                val loC = line[p + 1]
                val hi = when {
                    hiC in '0'..'9' -> hiC - '0'
                    hiC in 'A'..'F' -> hiC - 'A' + 10
                    hiC in 'a'..'f' -> hiC - 'a' + 10
                    else -> 0
                }
                val lo = when {
                    loC in '0'..'9' -> loC - '0'
                    loC in 'A'..'F' -> loC - 'A' + 10
                    loC in 'a'..'f' -> loC - 'a' + 10
                    else -> 0
                }
                out[i] = ((hi shl 4) or lo).toByte()
                p += 2
            }
            out
        }
        return CanFrame(bus, ext, id, data, false)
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

    fun initDualCan(): Pair<Boolean, String> {
        synchronized(diagLock) {
            val pong = sendCommand("PING", 500, "PONG") ?: return Pair(false, "No PING response from Teensy")
            onLog("<< $pong")
            val verResp = sendCommand("VER", 300, "OK VER")
            if (verResp != null && verResp.startsWith("OK VER")) {
                fwVersion = verResp.removePrefix("OK VER").trim()
                onLog("<< $verResp")
            } else {
                fwVersion = pong.removePrefix("PONG").trim()
            }
            val hs = sendCommand("OPEN 1 500000", 500, "OK OPEN 1") ?: return Pair(false, "HS-CAN open failed")
            onLog("<< $hs")
            val ms = sendCommand("OPEN 2 125000", 500, "OK OPEN 2") ?: return Pair(false, "MS-CAN open failed")
            onLog("<< $ms")

            // Enable hardware/MCU diagnostic-only CAN RX filter on Teensy FW >= 1.30.01 (graceful no-op on older FW)
            val diagResp = sendCommand("DIAG_ONLY 1", 200, "OK DIAG_ONLY")
            hwDiagFilterActive = (diagResp != null && diagResp.startsWith("OK DIAG_ONLY 1"))

            // Wake Volvo D2 diagnostic session immediately at t=0ms on both HS-CAN and MS-CAN,
            // then maintain with 1800ms periodic keepalive (EDC16C34 D2 timeout @ 0x06F3AC is 1000*5ms = 5000ms)
            val keep = byteArrayOf(0xD8.toByte(), 0, 0, 0, 0, 0, 0, 0)
            txFrame(1, true, 0x000FFFFEL, keep)
            txFrame(2, true, 0x000FFFFEL, keep)
            sendCommand("PTX_ADD 0 1 1 000FFFFE 1800 8 D800000000000000", 300, "OK PTX_ADD")
            sendCommand("PTX_ADD 1 2 1 000FFFFE 1800 8 D800000000000000", 300, "OK PTX_ADD")

            lastObdMode = -1
            lockedObdMode = -1
            supportedPids = null
            pidMask40Checked = false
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
        // 1. Hardware ADC pin on Teensy (if voltage divider is wired)
        readHardwareVbattVolts()?.let {
            cachedBatt = it
            return it
        }
        // 2. Standard OBD Mode 01 PID 0x42 (if supported on vehicle)
        if (supportedPids != null && isPidSupported(0x42)) {
            val batRx = queryObdPidLocked(0x42, 70)
            if (batRx != null && batRx.size >= 5) {
                val v = round1((((batRx[3].toInt() and 0xFF) * 256) + (batRx[4].toInt() and 0xFF)) / 1000.0)
                if (v in 5.0..20.0) {
                    cachedBatt = v
                    return v
                }
            }
        }
        // 3. EDC16C34 Service 0x22 DID 0x1172 (ComDia 0x002F -> RAM 0x007F89FE BattCD_u:
        //    ROM TOC+252 @ 0x1C6398 = 20 mV/LSB; ComDia @ 0x1C10A8 scales out = (raw * 2562) / 8192 -> 0.06395004 V/LSB!)
        queryEcmDid22Locked(0x1172, 90)?.let { data ->
            if (data.isNotEmpty()) {
                val raw = if (data.size >= 2) {
                    ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                } else {
                    data[0].toInt() and 0xFF
                }
                val v = round1(raw * (0.02 * 8192.0 / 2562.0))
                if (v in 5.0..20.0) {
                    cachedBatt = v
                    return v
                }
            }
        }
        // 4. Volvo D2 Service 0xA6 DID 0x002F on ECM 0x11 (direct unscaled s16 RAM 0x007F89FE = 20 mV/LSB)
        queryEcmD2WordSignalLocked(0x002F, 65)?.let { raw ->
            val v = round1(raw * 0.02)
            if (v in 5.0..20.0) {
                cachedBatt = v
                return v
            }
        }
        return cachedBatt
    }

    private fun bytesToHexNoSpaces(data: ByteArray): String {
        if (data.isEmpty()) return "-"
        val sb = StringBuilder(data.size * 2)
        for (b in data) {
            sb.append(String.format(Locale.US, "%02X", b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    private fun txFrame(bus: Int, extended: Boolean, id: Long, data: ByteArray): Boolean {
        val extFlag = if (extended) 1 else 0
        val cmd = "TX $bus $extFlag ${id.toString(16).uppercase(Locale.US)} ${data.size} ${bytesToHexNoSpaces(data)}"
        val resp = sendCommand(cmd, 250, "OK TX") ?: return false
        return resp == "OK TX"
    }

    /**
     * Reads a 2-byte signed 16-bit ComDia signal directly from EDC16C34 (D2 node 0x11) via Volvo D2 Service 0xA6
     * ([0xCD, 0x11, 0xA6, DID_HI, DID_LO, 0x01] -> [0xCE, 0x11, 0xE6, DID_HI, DID_LO, VAL_HI, VAL_LO]).
     * Automatically re-sends 0xD8 KeepAlive and retries once if the D2 session timed out.
     */
    private fun queryEcmD2WordSignalLocked(sigId: Int, timeoutMs: Long = 55): Int? {
        val hi = (sigId shr 8) and 0xFF
        val lo = sigId and 0xFF
        val req = intArrayOf(0xA6, hi, lo, 0x01)
        var resp = sendReceiveD2Locked(false, 0x11, req, timeoutMs)
        if (resp == null) {
            val keep = byteArrayOf(0xD8.toByte(), 0, 0, 0, 0, 0, 0, 0)
            if (txFrame(1, true, 0x000FFFFEL, keep)) {
                try { Thread.sleep(6) } catch (_: Exception) {}
                resp = sendReceiveD2Locked(false, 0x11, req, timeoutMs + 15)
            }
        }
        if (resp != null && resp.size >= 6 &&
            (resp[1].toInt() and 0xFF) == 0xE6 &&
            (resp[2].toInt() and 0xFF) == hi &&
            (resp[3].toInt() and 0xFF) == lo
        ) {
            return (resp[4].toInt() shl 8) or (resp[5].toInt() and 0xFF)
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
            if ((mask and (1 shl (31 - bit))) != 0) {
                out.add(basePid + bit + 1)
            }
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
            val rx20 = queryObdPidLocked(0x20, 140) ?: queryObdPidLocked(0x20, 160)
            rx20?.let { parsePidMask(0x20, it, found) }
        }
        if (0x40 in found) {
            val rx40 = queryObdPidLocked(0x40, 140) ?: queryObdPidLocked(0x40, 160)
            if (rx40 != null) {
                parsePidMask(0x40, rx40, found)
                pidMask40Checked = true
            }
        } else {
            pidMask40Checked = false
        }
        supportedPids = found
        onLog("OBD supported PIDs (${found.size}): " + found.sorted().joinToString(",") { String.format(Locale.US, "0x%02X", it) })
    }

    private fun isPidSupported(pid: Int): Boolean {
        val s = supportedPids ?: return true
        return pid in s
    }

    fun queryObdPid(pid: Int, timeoutMs: Long = 65): ByteArray? {
        synchronized(diagLock) {
            return queryObdPidLocked(pid, timeoutMs)
        }
    }

    private fun queryObdPidLocked(pid: Int, timeoutMs: Long = 65): ByteArray? {
        val payload = byteArrayOf(0x02, 0x01, (pid and 0xFF).toByte(), 0, 0, 0, 0, 0)
        val locked = lockedObdMode
        if (locked in 0..3) {
            return tryObdMode(locked, pid, payload, timeoutMs)
        }
        val cached = lastObdMode
        if (cached in 0..3) {
            tryObdMode(cached, pid, payload, timeoutMs)?.let { return it }
        }
        for (m in 0..3) {
            if (m == cached) continue
            tryObdMode(m, pid, payload, timeoutMs)?.let {
                lastObdMode = m
                return it
            }
        }
        return null
    }

    private fun tryObdMode(mode: Int, pid: Int, payload: ByteArray, timeoutMs: Long): ByteArray? {
        val ext = (mode == 0 || mode == 1)
        val txId = when (mode) {
            0 -> 0x18DA10F1L // Physical 29-bit ECM (TouCAN_A RX on EDC16C34)
            1 -> 0x18DB33F1L // Functional 29-bit OBD broadcast
            2 -> 0x7E0L      // Physical 11-bit ECM
            else -> 0x7DFL   // Functional 11-bit OBD broadcast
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

    /**
     * Queries an ISO 14229 / KWP2000 Service 0x22 DID on ECM (physical 29-bit 0x18DA10F1 -> 0x18DAF110,
     * with 11-bit 0x7E0 -> 0x7E8 fallback). Returns the DID data bytes (excluding 0x62, DID_HI, DID_LO).
     */
    private fun queryEcmDid22Locked(did: Int, timeoutMs: Long = 75): ByteArray? {
        val hi = (did shr 8) and 0xFF
        val lo = did and 0xFF
        val req = byteArrayOf(0x03, 0x22, hi.toByte(), lo.toByte(), 0, 0, 0, 0)
        val prefer29 = (lockedObdMode != 2 && lockedObdMode != 3)
        val targets = if (prefer29) {
            listOf(Triple(true, 0x18DA10F1L, 0x18DAF110L), Triple(false, 0x7E0L, 0x7E8L))
        } else {
            listOf(Triple(false, 0x7E0L, 0x7E8L), Triple(true, 0x18DA10F1L, 0x18DAF110L))
        }

        for ((ext, txId, rxId) in targets) {
            drainRx(1)
            if (!txFrame(1, ext, txId, req)) continue
            var receivingMulti = false
            var expectedLen = 0
            val assembled = ArrayList<Byte>()
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0) break
                val f = diagRxFrames.poll(rem, TimeUnit.MILLISECONDS) ?: break
                if (f.bus != 1 || f.extended != ext || f.id != rxId || f.data.size < 4) continue
                val pci = f.data[0].toInt() and 0xFF
                val ft = pci and 0xF0
                if (!receivingMulti && ft == 0x00) {
                    val sfLen = pci and 0x0F
                    val sid = f.data[1].toInt() and 0xFF
                    if (sid == 0x7F && (f.data[2].toInt() and 0xFF) == 0x22) {
                        // Negative response for this DID; do not waste time on fallback bus mode
                        return null
                    }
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
                        txFrame(1, ext, txId, byteArrayOf(0x30, 0x00, 0x00, 0, 0, 0, 0, 0))
                        if (assembled.size >= expectedLen) {
                            return assembled.take(expectedLen).toByteArray()
                        }
                    }
                } else if (receivingMulti && ft == 0x20) {
                    for (i in 1 until f.data.size) assembled.add(f.data[i])
                    if (assembled.size >= expectedLen) {
                        return assembled.take(expectedLen).toByteArray()
                    }
                }
            }
            // If locked to 29-bit ECM (EDC16C34), don't waste 75ms probing 11-bit on timeout
            if (lockedObdMode in 0..1 && ext) break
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
                // Retry 0x40 mask discovery if 0x20/0x40 dropped transiently during initial connect
                val cur = supportedPids!!.toMutableSet()
                if (0x40 !in cur) {
                    queryObdPidLocked(0x20, 100)?.let { parsePidMask(0x20, it, cur) }
                }
                if (0x40 in cur) {
                    queryObdPidLocked(0x40, 100)?.let {
                        parsePidMask(0x40, it, cur)
                        pidMask40Checked = true
                    }
                } else {
                    pidMask40Checked = true
                }
                supportedPids = cur
            }
            pollCounter++

            // 1. Engine Speed (RPM) - Mode 01 PID 0x0C
            val rpmRx = if (isPidSupported(0x0C)) queryObdPidLocked(0x0C) else null
            val rpm = if (rpmRx != null && rpmRx.size >= 5) {
                (((rpmRx[3].toInt() and 0xFF) * 256) + (rpmRx[4].toInt() and 0xFF)) / 4
            } else null
            out["rpm"] = rpm

            // 2. Vehicle Speed (km/h) - Mode 01 PID 0x0D
            val spdRx = if (isPidSupported(0x0D)) queryObdPidLocked(0x0D) else null
            out["speed_kmh"] = if (spdRx != null && spdRx.size >= 4) (spdRx[3].toInt() and 0xFF) else null

            // 3. Absolute Boost Pressure (MAP, mbar) - Mode 01 PID 0x0B
            val bstRx = if (isPidSupported(0x0B)) queryObdPidLocked(0x0B) else null
            val boostAbs = if (bstRx != null && bstRx.size >= 4) (bstRx[3].toInt() and 0xFF) * 10 else null
            out["boost_abs_mbar"] = boostAbs
            out["boost_actual"] = boostAbs

            if (!isPidSupported(0x33) && rpm == 0 && boostAbs != null && boostAbs in 850..1080) {
                cachedBaro = boostAbs
            }

            // 4. Common Rail Fuel Pressure (bar) - Mode 01 PID 0x23
            val railRx = if (isPidSupported(0x23)) queryObdPidLocked(0x23) else null
            val railBar = if (railRx != null && railRx.size >= 5) {
                round1((((railRx[3].toInt() and 0xFF) * 256) + (railRx[4].toInt() and 0xFF)) * 0.1)
            } else null
            out["rail_bar"] = railBar
            out["rail_pressure"] = railBar

            // 5. MAF Air Flow (g/s) - Mode 01 PID 0x10 or EDC16C34 Service 0x22 DID 0x0010 (100 LSB/(g/s))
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
                        if (raw != 0xFFFF) {
                            mafGps = round2(raw / 100.0)
                        }
                    }
                }
            }
            out["maf_gps"] = mafGps

            // 6. Accelerator Pedal Position (APP %)
            //    - Standard OBD Mode 01 PID 0x49 if advertised in supportedPids
            //    - EDC16C34 (31211076 caps Mode 01 at 0x23 @ 0x0410B0): Volvo D2 Service 0xA6 DID 0x0049 on ECM 0x11
            //      reads RAM 0x007F8958 (APP_r, s16 0..8192 = 0.0..100.0%) directly in 1 CAN frame!
            var pedal: Double? = null
            if (supportedPids != null && isPidSupported(0x49)) {
                val pedRx = queryObdPidLocked(0x49)
                if (pedRx != null && pedRx.size >= 4) {
                    pedal = round1((pedRx[3].toInt() and 0xFF) * 100.0 / 255.0)
                }
            }
            if (pedal == null) {
                queryEcmD2WordSignalLocked(0x0049, 55)?.let { raw ->
                    if (raw in -100..8600) {
                        pedal = round1(raw.coerceIn(0, 8192) * 100.0 / 8192.0)
                    }
                }
            }
            if (pedal == null && supportedPids != null && isPidSupported(0x11)) {
                val thrFallback = queryObdPidLocked(0x11)
                if (thrFallback != null && thrFallback.size >= 4) {
                    pedal = round1((thrFallback[3].toInt() and 0xFF) * 100.0 / 255.0)
                }
            }
            out["pedal_pos"] = pedal

            // 7. Intake Air Temperature (IAT °C) - Mode 01 PID 0x0F
            val iatRx = if (isPidSupported(0x0F)) queryObdPidLocked(0x0F) else null
            out["intake_temp"] = if (iatRx != null && iatRx.size >= 4) (iatRx[3].toInt() and 0xFF) - 40 else null

            // 8. Slow / Secondary Metrics (all queried on first sample & in full mode; round-robin every 5th cycle in fast mode)
            val firstCycle = (pollCounter <= 2)
            val slot = pollCounter % 25
            val refreshCoolant = firstCycle || !fastMode || (slot == 1)
            val refreshBaro = firstCycle || !fastMode || (slot == 6)
            val refreshBatt = firstCycle || !fastMode || (slot == 11)
            val refreshEgr = firstCycle || !fastMode || (slot == 16)
            val refreshLoad = firstCycle || !fastMode || (slot == 21)

            if (refreshCoolant && isPidSupported(0x05)) {
                val ectRx = queryObdPidLocked(0x05)
                if (ectRx != null && ectRx.size >= 4) cachedCoolant = (ectRx[3].toInt() and 0xFF) - 40
            }

            if (refreshBaro) {
                var baroUpdated = false
                if (isPidSupported(0x33)) {
                    val baroRx = queryObdPidLocked(0x33)
                    if (baroRx != null && baroRx.size >= 4) {
                        val b = (baroRx[3].toInt() and 0xFF) * 10
                        if (b in 700..1150) {
                            cachedBaro = b
                            baroUpdated = true
                        }
                    }
                }
                if (!baroUpdated) {
                    // EDC16C34 Service 0x22 DID 0x1442 (EnvP_p: 2B big-endian, 1 LSB = 10 mbar = 1 kPa; e.g. 101 -> 1010 mbar)
                    queryEcmDid22Locked(0x1442)?.let { d ->
                        if (d.size >= 2) {
                            val raw = ((d[0].toInt() and 0xFF) shl 8) or (d[1].toInt() and 0xFF)
                            val mbar = if (raw in 70..115) raw * 10 else raw
                            if (mbar in 700..1150) cachedBaro = mbar
                        }
                    }
                }
            }

            if (refreshBatt) {
                readBatteryVoltageLocked()
            }

            if (refreshEgr) {
                var egrUpdated = false
                if (isPidSupported(0x2C)) {
                    val egrRx = queryObdPidLocked(0x2C)
                    if (egrRx != null && egrRx.size >= 4) {
                        cachedEgr = round1((egrRx[3].toInt() and 0xFF) * 100.0 / 255.0)
                        egrUpdated = true
                    }
                }
                if (!egrUpdated) {
                    // EDC16C34 Service 0x22 DID 0x0939 (ComDia 0x00C8 -> RAM 0x007F89C8 active EGR valve command %, 1B 0..255)
                    queryEcmDid22Locked(0x0939)?.let { d ->
                        if (d.isNotEmpty()) {
                            cachedEgr = round1((d[0].toInt() and 0xFF) * 100.0 / 255.0)
                            egrUpdated = true
                        }
                    }
                }
                if (!egrUpdated) {
                    // Fallback: EDC16C34 Service 0x22 DID 0x002C (1B, raw * 100 / 255 %)
                    queryEcmDid22Locked(0x002C)?.let { d ->
                        if (d.isNotEmpty()) {
                            cachedEgr = round1((d[0].toInt() and 0xFF) * 100.0 / 255.0)
                        }
                    }
                }
            }

            if (refreshLoad && isPidSupported(0x04)) {
                val loadRx = queryObdPidLocked(0x04)
                if (loadRx != null && loadRx.size >= 4) {
                    cachedLoad = round1((loadRx[3].toInt() and 0xFF) * 100.0 / 255.0)
                }
            }

            out["coolant_temp"] = cachedCoolant
            out["baro_mbar"] = cachedBaro
            out["battery_voltage"] = cachedBatt
            out["egr_pct"] = cachedEgr
            out["engine_load"] = cachedLoad

            // Derived diesel tuning metrics
            out["boost_rel_bar"] = if (boostAbs != null) {
                round2((boostAbs - cachedBaro) / 1000.0)
            } else null

            // 4-cylinder 4-stroke (1.6D D4164T): mg/stroke = (g/s * 1000 * 60) / (rpm * 2) = (g/s * 30000) / rpm
            out["maf_mg_str"] = if (mafGps != null && rpm != null && rpm > 200) {
                round1((mafGps!! * 30000.0) / rpm)
            } else null

            return out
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
        // Physical 29-bit 0x18DA10F1 first (EDC16C34 TouCAN_A), then functional 29-bit, then 11-bit physical/functional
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
                } else {
                    f.id == 0x7E8L
                }
                if (!idOk) continue
                val pci = f.data[0].toInt() and 0xFF
                val ft = pci and 0xF0
                if (!receivingMulti && ft == 0x00) {
                    val sfLen = pci and 0x0F
                    val sid = f.data[1].toInt() and 0xFF
                    // IMPORTANT: EDC16C34 with 0 DTCs can reply with sfLen == 1 ([0x01, 0x43]) or 0x7F negative response!
                    if (sfLen >= 1 && sid == expectedResp) {
                        anyResp = true
                        gotThisTarget = true
                        payload.clear()
                        for (i in 1..sfLen.coerceAtMost(f.data.size - 1)) {
                            payload.add(f.data[i].toInt() and 0xFF)
                        }
                        break
                    } else if (sfLen >= 3 && sid == 0x7F && f.data.size >= 4 && (f.data[2].toInt() and 0xFF) == mode) {
                        anyResp = true
                        gotThisTarget = true
                        break
                    }
                } else if (!receivingMulti && ft == 0x10 && f.data.size >= 5) {
                    if ((f.data[2].toInt() and 0xFF) == expectedResp) {
                        anyResp = true
                        gotThisTarget = true
                        receivingMulti = true
                        lockedRxId = f.id
                        expectedLen = ((pci and 0x0F) shl 8) or (f.data[1].toInt() and 0xFF)
                        payload.clear()
                        for (i in 2 until f.data.size) payload.add(f.data[i].toInt() and 0xFF)
                        if (!txFcSent) {
                            val fcId = if (is29) 0x18DA10F1L else 0x7E0L
                            txFrame(1, ext, fcId, byteArrayOf(0x30, 0x00, 0x00, 0, 0, 0, 0, 0))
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
                // Support both ISO 15765-4 ([0x43, count, H1, L1, ...]) and KWP/padded ([0x43, H1, L1, 0, 0, 0, 0])
                val startIdx = if ((trimmed.size - 2) % 2 == 0 && trimmed[1] * 2 <= (trimmed.size - 2)) 2 else 1
                var idx = startIdx
                while (idx + 1 < trimmed.size) {
                    decodeObdDtcWord(trimmed[idx], trimmed[idx + 1])?.let { code ->
                        out.add(Pair(code, "ECM"))
                    }
                    idx += 2
                }
            }
            if (gotThisTarget) break
        }
        return anyResp
    }

    private fun sendReceiveD2Locked(msCan: Boolean, ecuAddr: Int, serviceBytes: IntArray, timeoutMs: Long): ByteArray? {
        val bus = if (msCan) 2 else 1
        val fullReq = ByteArray(1 + serviceBytes.size)
        fullReq[0] = (ecuAddr and 0xFF).toByte()
        for (i in serviceBytes.indices) fullReq[1 + i] = (serviceBytes[i] and 0xFF).toByte()
        val reqSrv = serviceBytes[0] and 0xFF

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
            if ((fr.id and 1L) == 0L) continue // D2 responses are always odd 29-bit IDs (e.g. 0x00400021 for ECM 0x11)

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

            // 1. OBD-II Mode 03 (Stored) & Mode 07 (Pending) engine DTCs on ECM
            if (queryObdDtcModeLocked(0x03, 0x43, dtcs)) responded.add("ECM")
            if (queryObdDtcModeLocked(0x07, 0x47, dtcs)) responded.add("ECM")

            // Guaranteed ECM presence check via Mode 01 PID 0x00 if Mode 03/07 returned empty on 0-DTC state
            if ("ECM" !in responded) {
                if (queryObdPidLocked(0x00, 120) != null) {
                    responded.add("ECM")
                }
            }

            // 2. Wake D2 diagnostic session on both HS-CAN & MS-CAN (EDC16C34 unlocks D2 session on 0xD8!)
            val keep = byteArrayOf(0xD8.toByte(), 0, 0, 0, 0, 0, 0, 0)
            txFrame(1, true, 0x000FFFFEL, keep)
            txFrame(2, true, 0x000FFFFEL, keep)
            try { Thread.sleep(15) } catch (_: Exception) {}

            // 3. Scan all 16 Volvo P1 D2 modules (HS-CAN + MS-CAN), including ECM 0x11 -> Volvo ECM-xxxx codes!
            val d2DoneNames = hashSetOf<String>()
            for (t in P1_D2_TARGETS) {
                // Avoid double-polling duplicate node addresses (e.g. ECM 0x7A after ECM 0x11 already answered 0xEE)
                if (t.name in d2DoneNames) continue

                val r11 = sendReceiveD2Locked(t.msCan, t.nodeId, intArrayOf(0xAE, 0x11), 220)
                if (r11 != null && r11.size >= 2) {
                    val srv = r11[1].toInt() and 0xFF
                    if (srv == 0xEE) {
                        responded.add(t.name)
                        d2DoneNames.add(t.name)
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
                        responded.add(t.name)
                        d2DoneNames.add(t.name)
                        parseWordDtcs(t.name, r01, 0x01, dtcs)
                    } else if (srv == 0x7F) {
                        responded.add(t.name)
                        val r02 = sendReceiveD2Locked(t.msCan, t.nodeId, intArrayOf(0xAE, 0x02), 130)
                        if (r02 != null && r02.size >= 2 && (r02[1].toInt() and 0xFF) == 0xEE) {
                            d2DoneNames.add(t.name)
                            parseWordDtcs(t.name, r02, 0x02, dtcs)
                        } else {
                            val r03 = sendReceiveD2Locked(t.msCan, t.nodeId, intArrayOf(0xAE, 0x03), 130)
                            if (r03 != null && r03.size >= 2 && (r03[1].toInt() and 0xFF) == 0xEE) {
                                d2DoneNames.add(t.name)
                                parseBitfieldDtcs(t.name, r03, dtcs)
                            }
                        }
                    }
                }
            }
            return DtcResult(responded.toList(), dtcs.toList())
        }
    }

    private fun clearObdMode04Locked(): Boolean {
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
            val cleared = linkedSetOf<String>()
            // 1. OBD-II Mode 04 clear on ECM with real 0x44 ACK verification
            if (clearObdMode04Locked()) {
                cleared.add("ECM")
            }

            // 2. Wake D2 session & clear all Volvo P1 modules via D2 Service 0xAF 0x11 / 0x01
            val keep = byteArrayOf(0xD8.toByte(), 0, 0, 0, 0, 0, 0, 0)
            txFrame(1, true, 0x000FFFFEL, keep)
            txFrame(2, true, 0x000FFFFEL, keep)
            try { Thread.sleep(20) } catch (_: Exception) {}

            for (t in P1_D2_TARGETS) {
                val r11 = sendReceiveD2Locked(t.msCan, t.nodeId, intArrayOf(0xAF, 0x11), 240)
                if (r11 != null && r11.size >= 2 && (r11[1].toInt() and 0xFF) == 0xEF) {
                    cleared.add(t.name)
                    continue
                }
                val r01 = sendReceiveD2Locked(t.msCan, t.nodeId, intArrayOf(0xAF, 0x01), 180)
                if (r01 != null && r01.size >= 2 && (r01[1].toInt() and 0xFF) == 0xEF) {
                    cleared.add(t.name)
                }
            }
            return cleared.toList()
        }
    }

    fun readVinObd(timeoutMs: Long = 350): String? {
        synchronized(diagLock) {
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
                            val fcId = if (is29) 0x18DA10F1L else 0x7E0L
                            txFrame(1, ext, fcId, byteArrayOf(0x30, 0x00, 0x00, 0, 0, 0, 0, 0))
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
    }
}

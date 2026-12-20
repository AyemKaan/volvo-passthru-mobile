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
    private val rxFrames = LinkedBlockingQueue<CanFrame>(512)
    private val cmdResponses = LinkedBlockingQueue<String>(64)

    @Volatile
    private var running = false
    private var readerThread: Thread? = null

    @Volatile
    private var lastObdMode: Int = -1 // 0=29-bit 0x18DB33F1, 1=0x7DF, 2=0x7E0
    @Volatile
    private var lockedObdMode: Int = -1
    @Volatile
    private var supportedPids: Set<Int>? = null

    // Slow PID background caches (refreshed round-robin every 10th cycle in fast mode)
    @Volatile private var cachedCoolant: Int? = null
    @Volatile private var cachedBaro: Int = 1010
    @Volatile private var cachedBatt: Double? = null
    @Volatile private var cachedEgr: Double? = null
    @Volatile private var cachedLoad: Double? = null
    private var pollCounter: Int = 0

    val isRunning: Boolean
        get() = running

    companion object {
        val P1_D2_TARGETS = listOf(
            // HS-CAN (500 kbps)
            D2Target("ECM", 0x7A, false), D2Target("ECM", 0x11, false),
            D2Target("BCM", 0x01, false),
            D2Target("TCM", 0x6E, false),
            D2Target("CEM", 0x40, false), D2Target("CEM", 0x50, false),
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
        val tmp = ByteArray(2048)
        val lineBuf = StringBuilder(256)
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
                        if (lineBuf.length < 256) lineBuf.append(ch) else lineBuf.setLength(0)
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

    private fun handleLine(line: String) {
        if (line.startsWith("RX ")) {
            parseRxLine(line)?.let { frame ->
                if (!frame.isEcho) {
                    if (!rxFrames.offer(frame)) {
                        rxFrames.poll()
                        rxFrames.offer(frame)
                    }
                }
            }
        } else {
            if (!cmdResponses.offer(line)) {
                cmdResponses.poll()
                cmdResponses.offer(line)
            }
        }
    }

    private fun parseRxLine(line: String): CanFrame? {
        val parts = line.split(' ')
        if (parts.size < 7) return null
        val bus = parts[1].toIntOrNull() ?: return null
        val ext = (parts[2].toIntOrNull() ?: 0) != 0
        val id = parts[3].toLongOrNull(16) ?: return null
        val dlc = parts[5].toIntOrNull() ?: return null
        val hexStr = parts[6]
        val isEcho = parts.getOrNull(7)?.toIntOrNull() == 1
        val data = if (dlc == 0 || hexStr == "-") {
            ByteArray(0)
        } else {
            ByteArray(dlc.coerceAtMost(8)) { i ->
                val idx = i * 2
                if (idx + 2 <= hexStr.length) {
                    hexStr.substring(idx, idx + 2).toInt(16).toByte()
                } else 0
            }
        }
        return CanFrame(bus, ext, id, data, isEcho)
    }

    fun sendCommand(cmd: String, timeoutMs: Long = 500): String? {
        synchronized(ioLock) {
            cmdResponses.clear()
            val bytes = (cmd + "\n").toByteArray(Charsets.US_ASCII)
            port.write(bytes, 300)
            return cmdResponses.poll(timeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    fun initDualCan(): Pair<Boolean, String> {
        val pong = sendCommand("PING", 500) ?: return Pair(false, "No PING response from Teensy")
        onLog("<< $pong")
        val hs = sendCommand("OPEN 1 500000", 500) ?: return Pair(false, "HS-CAN open failed")
        onLog("<< $hs")
        val ms = sendCommand("OPEN 2 125000", 500) ?: return Pair(false, "MS-CAN open failed")
        onLog("<< $ms")
        // Volvo D2 KeepDiagSession broadcast every 4000ms on both buses
        sendCommand("PTX_ADD 0 1 1 000FFFFE 4000 8 D800000000000000", 300)
        sendCommand("PTX_ADD 1 2 1 000FFFFE 4000 8 D800000000000000", 300)
        lastObdMode = -1
        lockedObdMode = -1
        supportedPids = null
        pollCounter = 0
        return Pair(hs.startsWith("OK") && ms.startsWith("OK"), pong)
    }

    fun readVbattVolts(): Double? {
        val resp = sendCommand("VBATT", 300) ?: return null
        if (!resp.startsWith("OK VBATT ")) return null
        val mv = resp.removePrefix("OK VBATT ").trim().toIntOrNull() ?: return null
        return if (mv > 0) (mv / 100.0).roundToInt() / 10.0 else null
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
        val resp = sendCommand(cmd, 250) ?: return false
        return resp.startsWith("OK TX")
    }

    private fun drainRx(bus: Int? = null) {
        if (bus == null) {
            rxFrames.clear()
        } else {
            val keep = mutableListOf<CanFrame>()
            rxFrames.drainTo(keep)
            for (f in keep) if (f.bus != bus) rxFrames.offer(f)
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

    private fun discoverSupportedPids() {
        val payload00 = byteArrayOf(0x02, 0x01, 0x00, 0, 0, 0, 0, 0)
        var rx00: ByteArray? = null
        for (m in 0..2) {
            tryObdMode(m, 0x00, payload00, 120)?.let {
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
            queryObdPid(0x20, 120)?.let { parsePidMask(0x20, it, found) }
        }
        if (0x40 in found) {
            queryObdPid(0x40, 120)?.let { parsePidMask(0x40, it, found) }
        }
        supportedPids = found
        onLog("OBD supported PIDs (${found.size}): " + found.sorted().joinToString(",") { String.format(Locale.US, "0x%02X", it) })
    }

    private fun isPidSupported(pid: Int): Boolean {
        val s = supportedPids ?: return true
        return pid in s
    }

    fun queryObdPid(pid: Int, timeoutMs: Long = 55): ByteArray? {
        val payload = byteArrayOf(0x02, 0x01, (pid and 0xFF).toByte(), 0, 0, 0, 0, 0)
        val locked = lockedObdMode
        if (locked in 0..2) {
            return tryObdMode(locked, pid, payload, timeoutMs)
        }
        val cached = lastObdMode
        if (cached in 0..2) {
            tryObdMode(cached, pid, payload, timeoutMs)?.let { return it }
        }
        for (m in 0..2) {
            if (m == cached) continue
            tryObdMode(m, pid, payload, timeoutMs)?.let {
                lastObdMode = m
                return it
            }
        }
        return null
    }

    private fun tryObdMode(mode: Int, pid: Int, payload: ByteArray, timeoutMs: Long): ByteArray? {
        val ext = (mode == 0)
        val txId = when (mode) {
            0 -> 0x18DB33F1L
            1 -> 0x7DFL
            else -> 0x7E0L
        }
        drainRx(1)
        if (!txFrame(1, ext, txId, payload)) return null
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            val rem = deadline - System.currentTimeMillis()
            if (rem <= 0) return null
            val f = rxFrames.poll(rem, TimeUnit.MILLISECONDS) ?: return null
            if (f.bus != 1 || f.data.size < 4) continue
            val idMatch = if (ext) {
                (f.id and 0xFFFF0000L) == 0x18DA0000L
            } else {
                f.id == 0x7E8L
            }
            if (!idMatch) continue
            if ((f.data[1].toInt() and 0xFF) == 0x41 && (f.data[2].toInt() and 0xFF) == (pid and 0xFF)) {
                return f.data
            }
        }
    }

    private fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0
    private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0

    fun readObdMetrics(fastMode: Boolean): Map<String, Any?> {
        val out = linkedMapOf<String, Any?>()
        if (supportedPids == null) {
            discoverSupportedPids()
        }
        pollCounter++

        // Core fast tuning PIDs (only queried if supported by ECM)
        val rpmRx = if (isPidSupported(0x0C)) queryObdPid(0x0C) else null
        val rpm = if (rpmRx != null && rpmRx.size >= 5) {
            (((rpmRx[3].toInt() and 0xFF) * 256) + (rpmRx[4].toInt() and 0xFF)) / 4
        } else null
        out["rpm"] = rpm

        val spdRx = if (isPidSupported(0x0D)) queryObdPid(0x0D) else null
        out["speed_kmh"] = if (spdRx != null && spdRx.size >= 4) (spdRx[3].toInt() and 0xFF) else null

        val bstRx = if (isPidSupported(0x0B)) queryObdPid(0x0B) else null
        val boostAbs = if (bstRx != null && bstRx.size >= 4) (bstRx[3].toInt() and 0xFF) * 10 else null
        out["boost_abs_mbar"] = boostAbs
        out["boost_actual"] = boostAbs

        // Auto-Baro capture when engine is off (rpm == 0) and PID 0x33 is unsupported
        if (!isPidSupported(0x33) && rpm == 0 && boostAbs != null && boostAbs in 850..1080) {
            cachedBaro = boostAbs
        }

        val railRx = if (isPidSupported(0x23)) queryObdPid(0x23) else null
        val railBar = if (railRx != null && railRx.size >= 5) {
            round1((((railRx[3].toInt() and 0xFF) * 256) + (railRx[4].toInt() and 0xFF)) * 0.1)
        } else null
        out["rail_bar"] = railBar
        out["rail_pressure"] = railBar

        val mafRx = if (isPidSupported(0x10)) queryObdPid(0x10) else null
        val mafGps = if (mafRx != null && mafRx.size >= 5) {
            round2((((mafRx[3].toInt() and 0xFF) * 256) + (mafRx[4].toInt() and 0xFF)) / 100.0)
        } else null
        out["maf_gps"] = mafGps

        // Pedal position: only query 0x49 / 0x11 if supported (avoid timeouts on EDC16C34)
        var pedal: Double? = null
        if (isPidSupported(0x49)) {
            val pedRx = queryObdPid(0x49)
            if (pedRx != null && pedRx.size >= 4) {
                pedal = round1((pedRx[3].toInt() and 0xFF) * 100.0 / 255.0)
            }
        }
        if (pedal == null && isPidSupported(0x11)) {
            val thrFallback = queryObdPid(0x11)
            if (thrFallback != null && thrFallback.size >= 4) {
                pedal = round1((thrFallback[3].toInt() and 0xFF) * 100.0 / 255.0)
            }
        }
        out["pedal_pos"] = pedal

        val iatRx = if (isPidSupported(0x0F)) queryObdPid(0x0F) else null
        out["intake_temp"] = if (iatRx != null && iatRx.size >= 4) (iatRx[3].toInt() and 0xFF) - 40 else null

        val noPedalPids = !isPidSupported(0x49) && !isPidSupported(0x11)

        // Slow PIDs: all in full mode, or 1 round-robin every 10th cycle in fast mode
        // When 0x49/0x11 are unsupported (1.6D EDC16C34), poll engine_load (0x04) every fast cycle!
        val refreshCoolant = isPidSupported(0x05) && (!fastMode || (pollCounter % 50 == 1))
        val refreshBaro = isPidSupported(0x33) && (!fastMode || (pollCounter % 50 == 11))
        val refreshBatt = !fastMode || (pollCounter % 50 == 21)
        val refreshEgr = isPidSupported(0x2C) && (!fastMode || (pollCounter % 50 == 31))
        val refreshLoad = isPidSupported(0x04) && (!fastMode || noPedalPids || (pollCounter % 50 == 41))

        if (refreshCoolant) {
            val ectRx = queryObdPid(0x05)
            if (ectRx != null && ectRx.size >= 4) cachedCoolant = (ectRx[3].toInt() and 0xFF) - 40
        }
        if (refreshBaro) {
            val baroRx = queryObdPid(0x33)
            if (baroRx != null && baroRx.size >= 4) {
                val b = (baroRx[3].toInt() and 0xFF) * 10
                if (b in 700..1150) cachedBaro = b
            }
        }
        if (refreshBatt) {
            cachedBatt = if (isPidSupported(0x42)) {
                val batRx = queryObdPid(0x42)
                if (batRx != null && batRx.size >= 5) {
                    round1((((batRx[3].toInt() and 0xFF) * 256) + (batRx[4].toInt() and 0xFF)) / 1000.0)
                } else {
                    readVbattVolts() ?: cachedBatt
                }
            } else {
                readVbattVolts() ?: cachedBatt
            }
        }
        if (refreshEgr) {
            val egrRx = queryObdPid(0x2C)
            if (egrRx != null && egrRx.size >= 4) {
                cachedEgr = round1((egrRx[3].toInt() and 0xFF) * 100.0 / 255.0)
            }
        }
        if (refreshLoad) {
            val loadRx = queryObdPid(0x04)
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

        // 4-cylinder 4-stroke: mg/stroke = (g/s * 1000 * 60) / (rpm * 2) = (g/s * 30000) / rpm
        out["maf_mg_str"] = if (mafGps != null && rpm != null && rpm > 200) {
            round1((mafGps * 30000.0) / rpm)
        } else null

        return out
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

    private fun queryObdDtcMode(mode: Int, expectedResp: Int, out: MutableSet<Pair<String, String>>): Boolean {
        val req = byteArrayOf(0x01, (mode and 0xFF).toByte(), 0, 0, 0, 0, 0, 0)
        val targets = listOf(Triple(true, 0x18DB33F1L, true), Triple(false, 0x7DFL, false))
        var anyResp = false
        for ((ext, txId, is29) in targets) {
            drainRx(1)
            if (!txFrame(1, ext, txId, req)) continue
            var receivingMulti = false
            var lockedRxId = -1L
            var expectedLen = 0
            val payload = ArrayList<Int>()
            var txFcSent = false
            val deadline = System.currentTimeMillis() + 260
            while (true) {
                val rem = deadline - System.currentTimeMillis()
                if (rem <= 0) break
                val f = rxFrames.poll(rem, TimeUnit.MILLISECONDS) ?: break
                if (f.bus != 1 || f.data.size < 3) continue
                val idOk = if (is29) (f.id and 0xFFFF0000L) == 0x18DA0000L else f.id == 0x7E8L
                if (!idOk) continue
                val pci = f.data[0].toInt() and 0xFF
                val ft = pci and 0xF0
                if (!receivingMulti && ft == 0x00) {
                    val sfLen = pci and 0x0F
                    if (sfLen >= 2 && (f.data[1].toInt() and 0xFF) == expectedResp) {
                        anyResp = true
                        payload.clear()
                        for (i in 1..sfLen.coerceAtMost(f.data.size - 1)) {
                            payload.add(f.data[i].toInt() and 0xFF)
                        }
                        break
                    }
                } else if (!receivingMulti && ft == 0x10 && f.data.size >= 5) {
                    if ((f.data[2].toInt() and 0xFF) == expectedResp) {
                        anyResp = true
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
            if (payload.size >= 2) {
                var idx = 2
                while (idx + 1 < payload.size) {
                    decodeObdDtcWord(payload[idx], payload[idx + 1])?.let { code ->
                        out.add(Pair(code, "ECM"))
                    }
                    idx += 2
                }
                break
            }
        }
        return anyResp
    }

    private fun sendReceiveD2(msCan: Boolean, ecuAddr: Int, serviceBytes: IntArray, timeoutMs: Long): ByteArray? {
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
            val fr = rxFrames.poll(rem, TimeUnit.MILLISECONDS) ?: return null
            if (fr.bus != bus || fr.data.size < 3) continue
            if ((fr.id and 1L) == 0L) continue // D2 responses are always odd 29-bit IDs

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
        val responded = linkedSetOf<String>()
        val dtcs = linkedSetOf<Pair<String, String>>()

        // 1. OBD-II Mode 03 (Stored) & 07 (Pending) engine DTCs (catches tuning faults like P0234/P0299/P0087)
        if (queryObdDtcMode(0x03, 0x43, dtcs)) responded.add("ECM")
        if (queryObdDtcMode(0x07, 0x47, dtcs)) responded.add("ECM")

        // 2. Wake D2 diagnostic session on both buses
        val keep = byteArrayOf(0xD8.toByte(), 0, 0, 0, 0, 0, 0, 0)
        txFrame(1, true, 0x000FFFFEL, keep)
        txFrame(2, true, 0x000FFFFEL, keep)

        // 3. Scan all 16 Volvo P1 D2 modules (HS-CAN + MS-CAN)
        for (t in P1_D2_TARGETS) {
            val r11 = sendReceiveD2(t.msCan, t.nodeId, intArrayOf(0xAE, 0x11), 210)
            if (r11 != null && r11.size >= 2) {
                val srv = r11[1].toInt() and 0xFF
                if (srv == 0xEE) {
                    responded.add(t.name)
                    parseWordDtcs(t.name, r11, 0x11, dtcs)
                    continue
                } else if (srv == 0x7F) {
                    responded.add(t.name)
                }
            }
            val r01 = sendReceiveD2(t.msCan, t.nodeId, intArrayOf(0xAE, 0x01), 150)
            if (r01 != null && r01.size >= 2) {
                val srv = r01[1].toInt() and 0xFF
                if (srv == 0xEE) {
                    responded.add(t.name)
                    parseWordDtcs(t.name, r01, 0x01, dtcs)
                } else if (srv == 0x7F) {
                    responded.add(t.name)
                    val r02 = sendReceiveD2(t.msCan, t.nodeId, intArrayOf(0xAE, 0x02), 130)
                    if (r02 != null && r02.size >= 2 && (r02[1].toInt() and 0xFF) == 0xEE) {
                        parseWordDtcs(t.name, r02, 0x02, dtcs)
                    } else {
                        val r03 = sendReceiveD2(t.msCan, t.nodeId, intArrayOf(0xAE, 0x03), 130)
                        if (r03 != null && r03.size >= 2 && (r03[1].toInt() and 0xFF) == 0xEE) {
                            parseBitfieldDtcs(t.name, r03, dtcs)
                        }
                    }
                }
            }
        }
        return DtcResult(responded.toList(), dtcs.toList())
    }

    fun clearAllDtcs(): List<String> {
        val cleared = linkedSetOf<String>()
        // OBD-II Mode 04 clear (ECM)
        val obd04 = byteArrayOf(0x01, 0x04, 0, 0, 0, 0, 0, 0)
        txFrame(1, true, 0x18DB33F1L, obd04)
        txFrame(1, false, 0x7DFL, obd04)
        cleared.add("ECM")
        Thread.sleep(100)

        for (t in P1_D2_TARGETS) {
            val r11 = sendReceiveD2(t.msCan, t.nodeId, intArrayOf(0xAF, 0x11), 220)
            if (r11 != null && r11.size >= 2 && (r11[1].toInt() and 0xFF) == 0xEF) {
                cleared.add(t.name)
                continue
            }
            val r01 = sendReceiveD2(t.msCan, t.nodeId, intArrayOf(0xAF, 0x01), 180)
            if (r01 != null && r01.size >= 2 && (r01[1].toInt() and 0xFF) == 0xEF) {
                cleared.add(t.name)
            }
        }
        return cleared.toList()
    }

    fun readVinObd(timeoutMs: Long = 350): String? {
        val req = byteArrayOf(0x02, 0x09, 0x02, 0, 0, 0, 0, 0)
        val modes = listOf(Triple(true, 0x18DB33F1L, true), Triple(false, 0x7DFL, false), Triple(false, 0x7E0L, false))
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
                val f = rxFrames.poll(rem, TimeUnit.MILLISECONDS) ?: break
                if (f.bus != 1 || f.data.size < 4) continue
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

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

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.Executors

class LocalDiagHttpServer(
    private val context: Context,
    private val port: Int = 8090,
    private val getClient: () -> TeensyCanClient?,
    private val ensureConnected: () -> Pair<Boolean, String>,
    private val disconnectClient: () -> Unit,
    private val getDeviceName: () -> String?
) {
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    @Volatile
    private var running = false
    private var cachedHtml: ByteArray? = null

    private val dtcCatalog = mapOf(
        // Diesel tuning / EDC16C34 OBD-II codes
        "P0234" to Pair("Turbo aşırı basınç (Overboost)", "Turbocharger overboost condition"),
        "P0299" to Pair("Turbo düşük basınç (Underboost)", "Turbocharger underboost condition"),
        "P0235" to Pair("Turbo basınç (MAP) sensörü devre arızası", "Boost pressure (MAP) sensor circuit"),
        "P0236" to Pair("Turbo basınç sensörü aralık/performans", "Boost pressure sensor range/performance"),
        "P0237" to Pair("Turbo basınç sensörü sinyal düşük", "Boost pressure sensor signal low"),
        "P0238" to Pair("Turbo basınç sensörü sinyal yüksek", "Boost pressure sensor signal high"),
        "P0087" to Pair("Yakıt rail basıncı çok düşük", "Fuel rail/system pressure too low"),
        "P0088" to Pair("Yakıt rail basıncı çok yüksek", "Fuel rail/system pressure too high"),
        "P0093" to Pair("Yakıt sistemi büyük sızıntı algılandı", "Fuel system leak detected (large)"),
        "P0101" to Pair("MAF hava akış sensörü aralık/performans", "MAF sensor range/performance"),
        "P0102" to Pair("MAF hava akış sensörü sinyal düşük", "MAF sensor signal low"),
        "P0103" to Pair("MAF hava akış sensörü sinyal yüksek", "MAF sensor signal high"),
        "P0113" to Pair("Emme havası sıcaklık (IAT) sensörü yüksek", "Intake air temp (IAT) sensor high"),
        "P0118" to Pair("Motor su sıcaklığı (ECT) sensörü yüksek", "Engine coolant temp (ECT) sensor high"),
        "P0191" to Pair("Rail basınç sensörü aralık/performans", "Fuel rail pressure sensor range/perf"),
        "P0192" to Pair("Rail basınç sensörü sinyal düşük", "Fuel rail pressure sensor signal low"),
        "P0193" to Pair("Rail basınç sensörü sinyal yüksek", "Fuel rail pressure sensor signal high"),
        "P0401" to Pair("EGR akışı yetersiz", "EGR insufficient flow detected"),
        "P0404" to Pair("EGR valfi aralık/performans", "EGR circuit range/performance"),
        "P0405" to Pair("EGR sensör A sinyali düşük", "EGR sensor A circuit low"),
        "P0406" to Pair("EGR sensör A sinyali yüksek", "EGR sensor A circuit high"),
        "P0489" to Pair("EGR kontrol devresi düşük", "EGR control circuit low"),
        "P0490" to Pair("EGR kontrol devresi yüksek", "EGR control circuit high"),
        "P2002" to Pair("DPF verimliliği eşiğin altında", "DPF efficiency below threshold"),
        "P242F" to Pair("DPF kül birikimi / tıkanma", "DPF restriction - ash accumulation"),
        "P2452" to Pair("DPF fark basınç sensörü devresi", "DPF differential pressure sensor circuit"),
        "P2453" to Pair("DPF fark basınç sensörü aralık/performans", "DPF differential pressure range/perf"),
        "P2563" to Pair("Turbo VNT/wastegate konum sensörü", "Turbo boost control position sensor"),
        "P2263" to Pair("Turbo basınç kontrol sistemi performansı", "Turbo boost system performance"),
        // Volvo D2 ECM (EDC16C34 1.6D D4164T) native DTCs
        "ECM-135F" to Pair("MAF hava akış sensörü - hatalı sinyal", "Mass air flow (MAF) sensor - faulty signal"),
        "ECM-1507" to Pair("Turbo kontrolü - basınç çok düşük (Underboost)", "Turbo control - pressure too low"),
        "ECM-1517" to Pair("Turbo kontrolü - basınç çok yüksek (Overboost)", "Turbo control - pressure too high"),
        "ECM-1600" to Pair("Boost basınç (MAP) sensörü - hatalı sinyal", "Boost pressure sensor - faulty signal"),
        "ECM-2520" to Pair("Yakıt basıncı - basınç çok düşük", "Fuel pressure - pressure too low"),
        "ECM-2530" to Pair("Yakıt basıncı - basınç çok yüksek", "Fuel pressure - pressure too high"),
        "ECM-2810" to Pair("Isıtmalı oksijen (Lambda) sensörü", "Heated oxygen sensor (HO2S) - signal"),
        "ECM-2A30" to Pair("DPF partikül filtresi - tıkalı/doluluk", "Particulate filter (DPF) - blocked"),
        "ECM-2A40" to Pair("DPF partikül filtresi - fark basınç yüksek", "Particulate filter (DPF) - diff pressure"),
        "ECM-4460" to Pair("EGR valfi kontrolü - hatalı akış/konum", "EGR control - faulty signal/flow"),
        "ECM-4477" to Pair("EGR konum sensörü - sinyal düşük/yüksek", "EGR position sensor - faulty signal"),
        "ECM-4490" to Pair("EGR valfi konum sensörü - sapma", "EGR valve position sensor - offset"),
        "ECM-6620" to Pair("Kızdırma bujisi kontrol rölesi/devresi", "Glow plug control - faulty signal"),
        "ECM-7700" to Pair("Motor kontrol ünitesi (ECM) yazılım/checksum", "Engine control module (ECM) - checksum/SW"),
        "ECM-C301" to Pair("ECM yazılım uyumsuzluğu (CEM kontrolü)", "Control module software mismatch"),
        // Common Volvo P1 codes
        "CEM-3A00" to Pair("ECM yazılımı - hatalı sinyal (modifiye ECU)", "ECM software - faulty signal (tuned ECU)"),
        "CEM-4F33" to Pair("Akü sıcaklığı - hatalı sinyal", "Battery temperature - faulty signal"),
        "CEM-8A09" to Pair("Sağ kısa far - hatalı sinyal", "Right low beam lamp - faulty signal"),
        "CEM-8A11" to Pair("Sol kısa far - hatalı sinyal", "Left low beam lamp - faulty signal"),
        "CEM-8C11" to Pair("Ön sis anahtarı - sinyal düşük", "Front fog lamp switch - signal too low"),
        "CEM-8C20" to Pair("Arka sis lambası - hatalı sinyal", "Rear fog lamp - faulty signal"),
        "CEM-8E01" to Pair("Geri vites lambası - sinyal düşük", "Reversing light - signal too low"),
        "CEM-8F33" to Pair("Sağ sinyal lambası - hatalı sinyal", "Right turn signal lamp - faulty signal"),
        "CEM-8F37" to Pair("Sol sinyal lambası - hatalı sinyal", "Left turn signal lamp - faulty signal"),
        "ADM-0004" to Pair("DPF katkı (Eolys) deposu çok düşük", "Additive tank level too low"),
        "ADM-0005" to Pair("DPF katkı (Eolys) deposu düşük", "Additive tank level low"),
        "ADM-000B" to Pair("Yakıt seviyesi - hatalı sinyal", "Fuel level - faulty signal"),
        "SWM-0033" to Pair("Silecek kolu - hatalı sinyal", "Windshield wiper lever - faulty signal"),
        "DDM-6D0D" to Pair("Sürücü kapısı modülü uyarısı", "Driver door module fault")
    )

    private fun describeDtc(code: String): Pair<String, String> {
        dtcCatalog[code]?.let { return it }
        if (code.length == 5 && code[0] in listOf('P', 'C', 'B', 'U')) {
            return when (code[0]) {
                'P' -> Pair("OBD-II Motor/Şanzıman kodu ($code)", "OBD-II powertrain fault ($code)")
                'C' -> Pair("OBD-II Şasi/ABS kodu ($code)", "OBD-II chassis fault ($code)")
                'B' -> Pair("OBD-II Gövde kodu ($code)", "OBD-II body fault ($code)")
                else -> Pair("OBD-II CAN/Ağ iletişim kodu ($code)", "OBD-II network/CAN fault ($code)")
            }
        }
        return Pair("Volvo arıza kodu ($code)", "Volvo diagnostic trouble code ($code)")
    }

    fun start() {
        if (running) return
        cachedHtml = context.assets.open("index.html").use { it.readBytes() }
        running = true
        val ss = ServerSocket(port, 24, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        pool.execute {
            while (running) {
                try {
                    val sock = ss.accept()
                    pool.execute { handleSocket(sock) }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        pool.shutdownNow()
    }

    private fun handleSocket(sock: Socket) {
        sock.use {
            try {
                it.soTimeout = 15000
                val inp = BufferedInputStream(it.getInputStream())
                val headerBuf = ByteArrayOutputStream()
                var matched = 0
                while (true) {
                    val b = inp.read()
                    if (b < 0) return
                    headerBuf.write(b)
                    when {
                        b == '\r'.code && (matched == 0 || matched == 2) -> matched++
                        b == '\n'.code && (matched == 1 || matched == 3) -> matched++
                        else -> matched = 0
                    }
                    if (matched == 4) break
                    if (headerBuf.size() > 16384) return
                }

                val headerText = headerBuf.toString("ISO-8859-1")
                val lines = headerText.split("\r\n")
                if (lines.isEmpty()) return
                val reqParts = lines[0].split(" ")
                if (reqParts.size < 2) return
                val method = reqParts[0].uppercase(Locale.US)
                val rawPath = reqParts[1].substringBefore('?')

                var contentLength = 0
                for (i in 1 until lines.size) {
                    val ln = lines[i]
                    val colon = ln.indexOf(':')
                    if (colon > 0) {
                        val k = ln.substring(0, colon).trim().lowercase(Locale.US)
                        if (k == "content-length") {
                            contentLength = ln.substring(colon + 1).trim().toIntOrNull() ?: 0
                        }
                    }
                }

                val bodyBytes = if (contentLength > 0 && contentLength <= 4 * 1024 * 1024) {
                    val buf = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = inp.read(buf, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    buf.copyOf(read)
                } else {
                    ByteArray(0)
                }
                val bodyText = String(bodyBytes, Charsets.UTF_8)

                val out = it.getOutputStream()
                when {
                    method == "OPTIONS" -> sendResponse(out, "204 No Content", "text/plain", ByteArray(0))
                    method == "GET" && (rawPath == "/" || rawPath == "/index.html") -> {
                        val html = cachedHtml ?: context.assets.open("index.html").use { s -> s.readBytes() }
                        sendResponse(out, "200 OK", "text/html; charset=utf-8", html)
                    }
                    method == "GET" && rawPath == "/logo.png" -> {
                        val logoBytes = context.assets.open("logo.png").use { s -> s.readBytes() }
                        sendResponse(out, "200 OK", "image/png", logoBytes)
                    }
                    (method == "GET" || method == "POST") && rawPath.startsWith("/api/") -> {
                        val endpoint = rawPath.removePrefix("/api/")
                        val json = dispatchApi(endpoint, bodyText)
                        sendResponse(out, "200 OK", "application/json; charset=utf-8", json.toByteArray(Charsets.UTF_8))
                    }
                    rawPath == "/favicon.ico" -> sendResponse(out, "204 No Content", "image/x-icon", ByteArray(0))
                    else -> sendResponse(
                        out,
                        "404 Not Found",
                        "application/json; charset=utf-8",
                        """{"success":false,"error":"Not found"}""".toByteArray(Charsets.UTF_8)
                    )
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun sendResponse(out: OutputStream, status: String, contentType: String, body: ByteArray) {
        val header = buildString {
            append("HTTP/1.1 ").append(status).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Content-Type\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.ISO_8859_1)
        out.write(header)
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun parseJson(text: String): JSONObject {
        return try {
            if (text.isBlank()) JSONObject() else JSONObject(text)
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun dispatchApi(endpoint: String, body: String): String {
        val req = parseJson(body)

        return when (endpoint) {
            "status" -> {
                val c = getClient()
                val connected = (c != null && c.isRunning)
                val vb = if (connected) try { c?.readVbattVolts() } catch (_: Exception) { null } else null
                JSONObject()
                    .put("success", true)
                    .put("connected", connected)
                    .put("deviceName", getDeviceName() ?: JSONObject.NULL)
                    .put("fwVersion", if (connected) (c?.fwVersion ?: "") else "")
                    .put("voltage", vb ?: 0.0)
                    .put("hasMsCan", connected)
                    .toString()
            }

            "disconnect" -> {
                disconnectClient()
                JSONObject().put("success", true).put("connected", false).toString()
            }

            "connect" -> {
                val (ok, msg) = ensureConnected()
                if (!ok) {
                    JSONObject().put("success", false).put("connected", false).put("error", msg).toString()
                } else {
                    val c = getClient()
                    val vb = try { c?.readVbattVolts() } catch (_: Exception) { null }
                    JSONObject()
                        .put("success", true)
                        .put("connected", true)
                        .put("voltage", vb ?: 0.0)
                        .put("deviceName", getDeviceName() ?: "Teensy 4.0 Dual-CAN")
                        .put("fwVersion", c?.fwVersion ?: "")
                        .put("hasMsCan", true)
                        .put("message", msg)
                        .toString()
                }
            }

            "live_data" -> {
                val c = getClient()
                if (c == null || !c.isRunning) {
                    return JSONObject()
                        .put("success", false)
                        .put("connected", false)
                        .put("error", "Teensy 4.0 USB OTG bağlı değil.")
                        .toString()
                }
                val modeStr = req.optString("mode", "tuning")
                val fastMode = (modeStr == "tuning" || modeStr == "fast")
                val t0 = System.currentTimeMillis()
                val metricsMap = c.readObdMetrics(fastMode)
                val pollMs = System.currentTimeMillis() - t0
                val m = JSONObject()
                for ((k, v) in metricsMap) {
                    m.put(k, v ?: JSONObject.NULL)
                }
                JSONObject()
                    .put("success", true)
                    .put("mode", if (fastMode) "tuning" else "full")
                    .put("poll_ms", pollMs)
                    .put("metrics", m)
                    .toString()
            }

            "scan" -> {
                val c = getClient()
                if (c == null || !c.isRunning) {
                    return JSONObject()
                        .put("success", false)
                        .put("error", "Teensy 4.0 USB OTG bağlı değil.")
                        .toString()
                }
                val res = c.scanAllDtcs()
                val mods = JSONArray()
                for (mod in res.respondedModules) mods.put(mod)
                val dtcsArr = JSONArray()
                for ((code, mod) in res.dtcs) {
                    val (descTr, descEn) = describeDtc(code)
                    dtcsArr.put(
                        JSONObject()
                            .put("code", code)
                            .put("module", mod)
                            .put("descTr", descTr)
                            .put("descEn", descEn)
                    )
                }
                JSONObject()
                    .put("success", true)
                    .put("respondedModules", mods)
                    .put("dtcs", dtcsArr)
                    .toString()
            }

            "clear_dtc" -> {
                val c = getClient()
                if (c == null || !c.isRunning) {
                    return JSONObject()
                        .put("success", false)
                        .put("error", "Teensy 4.0 USB OTG bağlı değil.")
                        .toString()
                }
                val cleared = c.clearAllDtcs()
                val arr = JSONArray()
                for (mod in cleared) arr.put(mod)
                JSONObject()
                    .put("success", true)
                    .put("clearedModules", arr)
                    .put("ackCount", cleared.size)
                    .toString()
            }

            else -> JSONObject()
                .put("success", false)
                .put("error", "Unsupported mobile endpoint: $endpoint")
                .toString()
        }
    }
}

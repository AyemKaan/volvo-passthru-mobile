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
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Executors

class LocalDiagHttpServer(
    private val context: Context,
    private val port: Int = 8090,
    private val getClient: () -> TeensyCanClient?,
    private val ensureConnected: (Boolean, Boolean) -> Pair<Boolean, String>,
    private val disconnectClient: () -> Unit,
    private val getDeviceName: () -> String?
) {
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var running = false
    private var cachedHtmlTemplate: String = ""
    private val csrfToken: String = generateCsrfToken()

    private data class DtcEntry(val module: String, val code: String, val tr: String, val en: String)
    private val dtcByModCode = HashMap<String, DtcEntry>(12000)
    private val dtcByCode = HashMap<String, DtcEntry>(11000)
    private val dtcAll = ArrayList<DtcEntry>(11500)

    private fun generateCsrfToken(): String {
        val rnd = ByteArray(32)
        SecureRandom().nextBytes(rnd)
        val sb = StringBuilder(64)
        for (b in rnd) sb.append(String.format(Locale.US, "%02X", b.toInt() and 0xFF))
        return sb.toString()
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }

    private fun loadDtcCatalog() {
        try {
            context.assets.open("dtc_catalog.tsv").use { raw ->
                BufferedReader(InputStreamReader(BufferedInputStream(raw), Charsets.UTF_8)).use { br ->
                    var line: String?
                    while (br.readLine().also { line = it } != null) {
                        val parts = line!!.split('\t')
                        if (parts.size < 4) continue
                        val entry = DtcEntry(parts[0], parts[1], parts[2], parts[3])
                        val key = "${entry.module}|${entry.code}"
                        if (!dtcByModCode.containsKey(key)) {
                            dtcByModCode[key] = entry
                            dtcAll.add(entry)
                        }
                        if (!dtcByCode.containsKey(entry.code)) {
                            dtcByCode[entry.code] = entry
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun describeDtc(module: String, code: String): Pair<String, String> {
        val mod = module.uppercase(Locale.US)
        val cd = code.uppercase(Locale.US)
        dtcByModCode["$mod|$cd"]?.let { return Pair(it.tr, it.en) }
        dtcByCode[cd]?.let { return Pair(it.tr, it.en) }
        if (cd.length == 5 && cd[0] in listOf('P', 'C', 'B', 'U')) {
            return when (cd[0]) {
                'P' -> Pair("OBD-II Motor/Şanzıman kodu ($cd)", "OBD-II powertrain fault ($cd)")
                'C' -> Pair("OBD-II Şasi/ABS kodu ($cd)", "OBD-II chassis fault ($cd)")
                'B' -> Pair("OBD-II Gövde kodu ($cd)", "OBD-II body fault ($cd)")
                else -> Pair("OBD-II CAN/Ağ iletişim kodu ($cd)", "OBD-II network/CAN fault ($cd)")
            }
        }
        return Pair("Volvo arıza kodu ($cd)", "Volvo diagnostic trouble code ($cd)")
    }

    fun start() {
        if (running) return
        cachedHtmlTemplate = context.assets.open("index.html").use { it.readBytes().toString(Charsets.UTF_8) }
        loadDtcCatalog()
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

                val headers = HashMap<String, String>()
                var contentLength = 0
                for (i in 1 until lines.size) {
                    val ln = lines[i]
                    val colon = ln.indexOf(':')
                    if (colon > 0) {
                        val k = ln.substring(0, colon).trim().lowercase(Locale.US)
                        val v = ln.substring(colon + 1).trim()
                        headers[k] = v
                        if (k == "content-length") contentLength = v.toIntOrNull() ?: 0
                    }
                }

                val out = it.getOutputStream()
                val hostVal = (headers["host"] ?: "").lowercase(Locale.US)
                if (hostVal != "127.0.0.1:$port" && hostVal != "localhost:$port") {
                    sendResponse(out, "403 Forbidden", "text/plain; charset=utf-8", "Forbidden Host".toByteArray())
                    return
                }
                val origin = (headers["origin"] ?: "").lowercase(Locale.US)
                if (origin.isNotEmpty() && origin != "http://127.0.0.1:$port" && origin != "http://localhost:$port") {
                    sendResponse(out, "403 Forbidden", "text/plain; charset=utf-8", "Forbidden Origin".toByteArray())
                    return
                }

                val bodyBytes = if (contentLength > 0 && contentLength <= 2 * 1024 * 1024) {
                    val buf = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = inp.read(buf, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    buf.copyOf(read)
                } else ByteArray(0)
                val bodyText = String(bodyBytes, Charsets.UTF_8)

                when {
                    method == "OPTIONS" -> sendResponse(out, "403 Forbidden", "text/plain", ByteArray(0))
                    method == "GET" && (rawPath == "/" || rawPath == "/index.html") -> {
                        val injected = if (cachedHtmlTemplate.contains("__VOLVO_CSRF_TOKEN__")) {
                            cachedHtmlTemplate.replace("__VOLVO_CSRF_TOKEN__", csrfToken)
                        } else {
                            cachedHtmlTemplate.replace(
                                "<head>",
                                "<head>\n<meta name=\"volvo-csrf-token\" content=\"$csrfToken\">"
                            )
                        }
                        sendResponse(out, "200 OK", "text/html; charset=utf-8", injected.toByteArray(Charsets.UTF_8))
                    }
                    method == "GET" && rawPath == "/logo.png" -> {
                        val logoBytes = context.assets.open("logo.png").use { s -> s.readBytes() }
                        sendResponse(out, "200 OK", "image/png", logoBytes)
                    }
                    rawPath.startsWith("/api/") -> {
                        if (method != "POST") {
                            sendResponse(
                                out, "405 Method Not Allowed", "application/json; charset=utf-8",
                                """{"success":false,"error":"POST only"}""".toByteArray(Charsets.UTF_8)
                            )
                            return
                        }
                        val reqTok = headers["x-volvo-token"] ?: ""
                        if (!constantTimeEquals(reqTok, csrfToken)) {
                            sendResponse(
                                out, "403 Forbidden", "application/json; charset=utf-8",
                                """{"success":false,"error":"Invalid CSRF token"}""".toByteArray(Charsets.UTF_8)
                            )
                            return
                        }
                        val endpoint = rawPath.removePrefix("/api/")
                        val json = dispatchApi(endpoint, bodyText)
                        sendResponse(out, "200 OK", "application/json; charset=utf-8", json.toByteArray(Charsets.UTF_8))
                    }
                    rawPath == "/favicon.ico" -> sendResponse(out, "204 No Content", "image/x-icon", ByteArray(0))
                    else -> sendResponse(
                        out, "404 Not Found", "application/json; charset=utf-8",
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
            append("X-Content-Type-Options: nosniff\r\n")
            append("X-Frame-Options: DENY\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.ISO_8859_1)
        out.write(header)
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun parseJson(text: String): JSONObject = try {
        if (text.isBlank()) JSONObject() else JSONObject(text)
    } catch (_: Exception) {
        JSONObject()
    }

    private fun statusExtras(obj: JSONObject, c: TeensyCanClient?): JSONObject {
        obj.put("readOnlySession", c?.readOnlySession ?: false)
        obj.put("hardwareReadOnlyLatched", c?.hardwareReadOnlyLatched ?: false)
        obj.put("readOnlyReason", c?.readOnlyReason ?: "")
        obj.put("dtcCatalogCount", dtcAll.size)
        return obj
    }

    private fun dispatchApi(endpoint: String, body: String): String {
        val req = parseJson(body)
        val isTr = req.optString("lang", "en").lowercase(Locale.US).startsWith("tr")
        val notConnMsg = if (isTr) "Teensy 4.0 USB OTG bağlı değil." else "Teensy 4.0 USB OTG is not connected."

        return when (endpoint) {
            "status" -> {
                val c = getClient()
                val connected = (c != null && c.isRunning)
                val vb = if (connected) try { c?.readVbattVolts() } catch (_: Exception) { null } else null
                statusExtras(
                    JSONObject()
                        .put("success", true)
                        .put("connected", connected)
                        .put("deviceName", getDeviceName() ?: JSONObject.NULL)
                        .put("fwVersion", if (connected) (c?.fwVersion ?: "") else "")
                        .put("voltage", vb ?: 0.0)
                        .put("hasMsCan", connected),
                    c
                ).toString()
            }

            "disconnect" -> {
                disconnectClient()
                JSONObject().put("success", true).put("connected", false).put("readOnlySession", false).toString()
            }

            "connect" -> {
                val wantRo = req.optBoolean("readOnly", false)
                val (ok, msg) = ensureConnected(wantRo, isTr)
                val c = getClient()
                if (!ok) {
                    JSONObject().put("success", false).put("connected", false).put("error", msg).toString()
                } else {
                    val vb = try { c?.readVbattVolts() } catch (_: Exception) { null }
                    statusExtras(
                        JSONObject()
                            .put("success", true)
                            .put("connected", true)
                            .put("voltage", vb ?: 0.0)
                            .put("deviceName", getDeviceName() ?: "Teensy 4.0 Dual-CAN")
                            .put("fwVersion", c?.fwVersion ?: "")
                            .put("hasMsCan", true)
                            .put("message", msg),
                        c
                    ).toString()
                }
            }

            "set_readonly" -> {
                val c = getClient()
                val enable = req.optBoolean("readOnly", true)
                if (c == null || !c.isRunning) {
                    return JSONObject()
                        .put("success", true)
                        .put("readOnlySession", enable)
                        .put("hardwareReadOnlyLatched", false)
                        .put("readOnlyReason", if (enable) "USER_REQUESTED_READ_ONLY" else "")
                        .toString()
                }
                val ok = c.setReadOnlyMode(enable)
                val pjbErr = if (isTr) "PJB 0x4F donanım kilidi kapatılamaz." else "PJB 0x4F hardware read-only lock cannot be disabled."
                statusExtras(
                    JSONObject()
                        .put("success", ok)
                        .put("error", if (ok) "" else pjbErr),
                    c
                ).toString()
            }

            "live_data" -> {
                val c = getClient()
                if (c == null || !c.isRunning) {
                    return JSONObject()
                        .put("success", false)
                        .put("connected", false)
                        .put("error", notConnMsg)
                        .toString()
                }
                val modeStr = req.optString("mode", "tuning")
                val fastMode = (modeStr == "tuning" || modeStr == "fast")
                val t0 = System.currentTimeMillis()
                val metricsMap = c.readObdMetrics(fastMode)
                val pollMs = System.currentTimeMillis() - t0
                val m = JSONObject()
                for ((k, v) in metricsMap) m.put(k, v ?: JSONObject.NULL)
                statusExtras(
                    JSONObject()
                        .put("success", true)
                        .put("mode", if (fastMode) "tuning" else "full")
                        .put("poll_ms", pollMs)
                        .put("metrics", m),
                    c
                ).toString()
            }

            "scan" -> {
                val c = getClient()
                if (c == null || !c.isRunning) {
                    return JSONObject().put("success", false).put("error", notConnMsg).toString()
                }
                val res = c.scanAllDtcs()
                val mods = JSONArray()
                for (mod in res.respondedModules) mods.put(mod)
                val dtcsArr = JSONArray()
                for ((code, mod) in res.dtcs) {
                    val (descTr, descEn) = describeDtc(mod, code)
                    dtcsArr.put(
                        JSONObject()
                            .put("code", code)
                            .put("module", mod)
                            .put("descTr", descTr)
                            .put("descEn", descEn)
                    )
                }
                statusExtras(
                    JSONObject()
                        .put("success", true)
                        .put("respondedModules", mods)
                        .put("dtcs", dtcsArr),
                    c
                ).toString()
            }

            "clear_dtc" -> {
                val c = getClient()
                if (c == null || !c.isRunning) {
                    return JSONObject().put("success", false).put("error", notConnMsg).toString()
                }
                if (c.readOnlySession) {
                    return statusExtras(
                        JSONObject()
                            .put("success", false)
                            .put("errorCode", "READ_ONLY_SESSION_LOCK")
                            .put(
                                "error",
                                if (isTr) "Salt-okunur kilit aktif; arıza silme engellendi."
                                else "Read-Only lock is active; DTC clearing is blocked."
                            ),
                        c
                    ).toString()
                }
                val cleared = c.clearAllDtcs()
                val arr = JSONArray()
                for (mod in cleared) arr.put(mod)
                statusExtras(
                    JSONObject()
                        .put("success", true)
                        .put("clearedModules", arr)
                        .put("ackCount", cleared.size),
                    c
                ).toString()
            }

            "lookup_dtc" -> {
                val q = req.optString("query", "").trim().uppercase(Locale.US)
                val modFilter = req.optString("module", "").trim().uppercase(Locale.US)
                val limit = req.optInt("limit", 40).coerceIn(1, 60)
                val results = JSONArray()
                if (q.isNotEmpty() || modFilter.isNotEmpty()) {
                    var count = 0
                    for (entry in dtcAll) {
                        if (modFilter.isNotEmpty() && modFilter != "ALL" && entry.module != modFilter) continue
                        if (q.isNotEmpty() &&
                            !entry.code.contains(q) &&
                            !entry.tr.uppercase(Locale.US).contains(q) &&
                            !entry.en.uppercase(Locale.US).contains(q)
                        ) continue
                        results.put(
                            JSONObject()
                                .put("module", entry.module)
                                .put("code", entry.code)
                                .put("descTr", entry.tr)
                                .put("descEn", entry.en)
                        )
                        count++
                        if (count >= limit) break
                    }
                }
                JSONObject()
                    .put("success", true)
                    .put("totalCatalog", dtcAll.size)
                    .put("results", results)
                    .toString()
            }

            "freeze_frame" -> {
                val c = getClient()
                if (c == null || !c.isRunning) {
                    return JSONObject().put("success", false).put("error", notConnMsg).toString()
                }
                val ff = c.readFreezeFrame()
                if (ff == null) {
                    return JSONObject()
                        .put("success", false)
                        .put(
                            "error",
                            if (isTr) "Kayıtlı Freeze-Frame verisi bulunamadı."
                            else "No stored Freeze-Frame snapshot found."
                        )
                        .toString()
                }
                val code = ff["code"]?.toString() ?: ""
                val (dTr, dEn) = describeDtc("ECM", code)
                val snap = JSONObject()
                for ((k, v) in ff) snap.put(k, v ?: JSONObject.NULL)
                snap.put("descTr", dTr).put("descEn", dEn)
                JSONObject().put("success", true).put("snapshot", snap).toString()
            }

            "vehicle_info" -> {
                val c = getClient()
                if (c == null || !c.isRunning) {
                    return JSONObject().put("success", false).put("error", notConnMsg).toString()
                }
                val vin = c.readVehicleVin()
                if (vin == null) {
                    return statusExtras(
                        JSONObject().put(
                            "success", false
                        ).put(
                            "error",
                            if (isTr) "Araçtan VIN okunamadı (Kontak II açık olmalı)."
                            else "Could not read VIN from vehicle (Ignition II required)."
                        ),
                        c
                    ).toString()
                }
                val info = TeensyCanClient.decodeVolvoVinInfo(vin)
                val obj = JSONObject().put("success", true)
                for ((k, v) in info) obj.put(k, v)
                statusExtras(obj, c).toString()
            }

            "read_ident" -> {
                val c = getClient()
                if (c == null || !c.isRunning) {
                    return JSONObject().put("success", false).put("error", notConnMsg).toString()
                }
                val items = c.readAllEcuIdentities()
                val arr = JSONArray()
                for (it in items) {
                    arr.put(
                        JSONObject()
                            .put("module", it.module)
                            .put("bus", it.bus)
                            .put("partNumber", it.partNumber)
                            .put("hwInfo", it.hwInfo)
                            .put("swInfo", it.swInfo)
                            .put("protocol", it.protocol)
                    )
                }
                statusExtras(JSONObject().put("success", true).put("modules", arr), c).toString()
            }

            "read_carconfig" -> {
                val c = getClient()
                if (c == null || !c.isRunning) {
                    return JSONObject().put("success", false).put("error", notConnMsg).toString()
                }
                val res = c.readP1CarConfig(isTr)
                if (!res.success) {
                    return statusExtras(
                        JSONObject()
                            .put("success", false)
                            .put("errorCode", res.errorCode)
                            .put("error", res.error),
                        c
                    ).toString()
                }
                val rowsArr = JSONArray()
                for (r in res.rows) {
                    rowsArr.put(
                        JSONObject()
                            .put("byte", r.byteIndex)
                            .put("cpuAddr", r.cpuAddr)
                            .put("value", r.value)
                            .put("hex", r.hex)
                            .put("nameTr", r.nameTr)
                            .put("nameEn", r.nameEn)
                            .put("valueTr", r.valueTr)
                            .put("valueEn", r.valueEn)
                            .put("criticalHw", r.criticalHw)
                    )
                }
                statusExtras(
                    JSONObject()
                        .put("success", true)
                        .put("source", res.source)
                        .put("checksumHex", res.checksumHex)
                        .put("checksumValid", res.checksumValid)
                        .put("rawHex", res.rawHex)
                        .put("rows", rowsArr),
                    c
                ).toString()
            }

            else -> JSONObject()
                .put("success", false)
                .put("error", "Unsupported mobile endpoint: $endpoint")
                .toString()
        }
    }
}

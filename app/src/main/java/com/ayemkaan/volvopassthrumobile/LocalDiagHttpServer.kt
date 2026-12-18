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
    private val getDeviceName: () -> String?
) {
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    @Volatile
    private var running = false
    private var cachedHtml: ByteArray? = null

    private val writeBlockedEndpoints = setOf(
        "sbl_write",
        "sbl_fix_checksums",
        "sbl_import_file",
        "write_p1_carconfig",
        "write_coding",
        "write_vin",
        "write_ima",
        "immo_operation",
        "cem_p1_patch_external",
        "cem_cracker_start",
        "actuator",
        "service_routine"
    )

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
                    method == "POST" && rawPath.startsWith("/api/") -> {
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

        if (endpoint in writeBlockedEndpoints) {
            return JSONObject()
                .put("success", false)
                .put("error", "Flash/write operations are disabled on mobile for safety. Please use the Windows desktop version.")
                .toString()
        }

        return when (endpoint) {
            "list_devices" -> {
                val devs = JSONArray()
                val name = getDeviceName()
                if (name != null) {
                    devs.put(
                        JSONObject()
                            .put("id", "teensy4_usb_otg")
                            .put("name", name)
                            .put("vendor", "USB OTG Dual-CAN")
                    )
                }
                JSONObject().put("success", true).put("devices", devs).toString()
            }

            "connect" -> {
                val (ok, msg) = ensureConnected()
                if (!ok) {
                    JSONObject().put("success", false).put("error", msg).toString()
                } else {
                    val vb = try { getClient()?.readVbattVolts() } catch (_: Exception) { null }
                    JSONObject()
                        .put("success", true)
                        .put("voltage", vb ?: 0.0)
                        .put("hasMsCan", true)
                        .put("hsBaud", 500000)
                        .put("msBaud", 125000)
                        .put("baudRate", 500000)
                        .put("message", "Teensy 4.0 Dual-CAN USB OTG Connected (HS 500k + MS 125k) · $msg")
                        .toString()
                }
            }

            "live_data" -> {
                val c = getClient()
                if (c == null || !c.isRunning) {
                    return JSONObject()
                        .put("success", false)
                        .put("error", "Teensy 4.0 USB OTG is not connected. Tap Connect first.")
                        .toString()
                }
                val modeStr = req.optString("mode", "full")
                val fastMode = (modeStr == "tuning" || modeStr == "fast")
                val t0 = System.currentTimeMillis()
                val metricsMap = c.readObdMetrics(fastMode)
                val pollMs = System.currentTimeMillis() - t0
                val m = JSONObject()
                for ((k, v) in metricsMap) {
                    m.put(k, v ?: JSONObject.NULL)
                }
                m.put("boost_target", JSONObject.NULL)
                m.put("fuel_temp", JSONObject.NULL)
                m.put("dpf_soot", JSONObject.NULL)
                m.put("dpf_diff_press", JSONObject.NULL)
                m.put("dpf_temp", JSONObject.NULL)
                m.put("trans_temp", JSONObject.NULL)
                m.put("gear_engaged", JSONObject.NULL)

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
                        .put("error", "Teensy 4.0 USB OTG is not connected.")
                        .toString()
                }
                val res = c.scanAllDtcs()
                val mods = JSONArray()
                for (mod in res.respondedModules) mods.put(mod)
                val dtcsArr = JSONArray()
                for ((code, mod) in res.dtcs) {
                    val desc = "Diagnostic trouble code ($code)"
                    dtcsArr.put(
                        JSONObject()
                            .put("code", code)
                            .put("module", mod)
                            .put("desc", desc)
                            .put("descTr", desc)
                            .put("descEn", desc)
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
                        .put("error", "Teensy 4.0 USB OTG is not connected.")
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

            "auto_detect", "read_vin" -> {
                val c = getClient()
                if (c == null || !c.isRunning) {
                    return JSONObject()
                        .put("success", false)
                        .put("error", "Teensy 4.0 USB OTG is not connected.")
                        .toString()
                }
                val vin = c.readVinObd()
                val vb = try { c.readVbattVolts() } catch (_: Exception) { null }
                val out = JSONObject()
                    .put("success", true)
                    .put("platform", "P1")
                    .put("voltage", vb ?: 0.0)
                if (vin != null) {
                    out.put("vin", vin)
                } else {
                    out.put("vin", "")
                    if (endpoint == "read_vin") {
                        out.put("error", "VIN could not be read via OBD-II Mode 09 PID 02.")
                    }
                }
                out.toString()
            }

            "terminal_send" -> {
                val c = getClient()
                if (c == null || !c.isRunning) {
                    return JSONObject()
                        .put("success", false)
                        .put("error", "Teensy 4.0 USB OTG is not connected.")
                        .toString()
                }
                val cmd = req.optString("cmd", req.optString("command", "")).trim()
                if (cmd.isEmpty()) {
                    return JSONObject().put("success", false).put("error", "Empty command").toString()
                }
                val resp = c.sendCommand(cmd, 600) ?: "(timeout)"
                JSONObject().put("success", true).put("response", resp).toString()
            }

            "sbl_list_backups" -> JSONObject().put("success", true).put("backups", JSONArray()).toString()

            "service_reference" -> JSONObject()
                .put("success", true)
                .put("services", JSONArray())
                .put("models", JSONArray())
                .put("modules", JSONArray())
                .put("qualifiers", JSONArray())
                .put("total", 0)
                .put("returned", 0)
                .toString()

            "cem_cracker_ports" -> JSONObject().put("success", true).put("ports", JSONArray()).toString()
            "cem_cracker_status" -> JSONObject().put("success", true).put("running", false).toString()
            "cem_cracker_stop" -> JSONObject().put("success", true).put("running", false).toString()

            else -> JSONObject()
                .put("success", false)
                .put("error", "Endpoint '$endpoint' is not supported in mobile USB OTG mode.")
                .toString()
        }
    }
}

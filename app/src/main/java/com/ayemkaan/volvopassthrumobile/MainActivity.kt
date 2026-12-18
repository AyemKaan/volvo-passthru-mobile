package com.ayemkaan.volvopassthrumobile

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

data class MetricDef(val key: String, val labelEn: String, val labelTr: String, val unit: String)

class MainActivity : AppCompatActivity() {

    private val actionUsbPerm = "com.ayemkaan.volvopassthrumobile.USB_PERMISSION"
    private val worker = Executors.newSingleThreadExecutor()

    private lateinit var usbManager: UsbManager
    private var client: TeensyCanClient? = null
    private var pendingDevice: UsbDevice? = null

    private var langTr = true
    @Volatile private var liveOn = false
    @Volatile private var csvRecording = false
    private var csvStartMs = 0L
    private val csvRows = mutableListOf<String>()
    private var lastPollMs = 0L

    private val metricDefs = listOf(
        MetricDef("rpm", "Engine RPM", "Motor Devri", "rpm"),
        MetricDef("speed_kmh", "Vehicle Speed", "Araç Hızı", "km/h"),
        MetricDef("boost_actual", "Boost / MAP", "Turbo / MAP Basıncı", "hPa"),
        MetricDef("rail_pressure", "Rail Pressure", "Rail Yakıt Basıncı", "bar"),
        MetricDef("maf_gps", "MAF Air Flow", "MAF Hava Akışı", "g/s"),
        MetricDef("pedal_pos", "Accel Pedal", "Gaz Pedalı (APP)", "%"),
        MetricDef("intake_temp", "Intake Temp (IAT)", "Emme Havası (IAT)", "°C"),
        MetricDef("coolant_temp", "Coolant Temp", "Su Sıcaklığı", "°C"),
        MetricDef("engine_load", "Engine Load", "Motor Yükü", "%"),
        MetricDef("throttle_pos", "Throttle Pos", "Kelebek Konumu", "%"),
        MetricDef("ambient_temp", "Ambient Temp", "Dış Sıcaklık", "°C"),
        MetricDef("battery_voltage", "Battery Voltage", "Akü Voltajı", "V")
    )

    private val metricValueViews = mutableMapOf<String, TextView>()
    private val metricLabelViews = mutableMapOf<String, TextView>()

    private lateinit var tvConnStatus: TextView
    private lateinit var btnLang: Button
    private lateinit var btnConnect: Button
    private lateinit var tabLive: Button
    private lateinit var tabDtc: Button
    private lateinit var tabConsole: Button
    private lateinit var viewLive: LinearLayout
    private lateinit var viewDtc: LinearLayout
    private lateinit var viewConsole: LinearLayout
    private lateinit var cbFastTuning: CheckBox
    private lateinit var tvPollInfo: TextView
    private lateinit var btnLiveToggle: Button
    private lateinit var btnCsvRecord: Button
    private lateinit var btnCsvShare: Button
    private lateinit var metricsContainer: LinearLayout
    private lateinit var btnScanDtc: Button
    private lateinit var btnClearDtc: Button
    private lateinit var tvDtcSummary: TextView
    private lateinit var tvDtcList: TextView
    private lateinit var btnPing: Button
    private lateinit var btnVer: Button
    private lateinit var btnVbatt: Button
    private lateinit var tvConsole: TextView
    private lateinit var consoleScroll: ScrollView

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == actionUsbPerm) {
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                val dev = pendingDevice
                pendingDevice = null
                if (granted && dev != null) {
                    openTeensyDevice(dev)
                } else {
                    logLine("USB permission denied")
                    updateStatus(if (langTr) "USB izni reddedildi" else "USB permission denied", false)
                }
            } else if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                disconnect()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

        bindViews()
        buildMetricGrid()
        applyLanguage()

        val filter = IntentFilter().apply {
            addAction(actionUsbPerm)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }

        btnLang.setOnClickListener {
            langTr = !langTr
            applyLanguage()
        }

        btnConnect.setOnClickListener {
            if (client?.isRunning == true) disconnect() else connectTeensy()
        }

        tabLive.setOnClickListener { showTab(0) }
        tabDtc.setOnClickListener { showTab(1) }
        tabConsole.setOnClickListener { showTab(2) }

        btnLiveToggle.setOnClickListener { toggleLive() }
        btnCsvRecord.setOnClickListener { toggleCsvRecording() }
        btnCsvShare.setOnClickListener { shareCsvFile() }

        btnScanDtc.setOnClickListener { runDtcScan() }
        btnClearDtc.setOnClickListener { confirmClearDtcs() }

        btnPing.setOnClickListener { runConsoleCmd("PING") }
        btnVer.setOnClickListener { runConsoleCmd("VER") }
        btnVbatt.setOnClickListener { runConsoleCmd("VBATT") }
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        disconnect()
        worker.shutdownNow()
    }

    private fun bindViews() {
        tvConnStatus = findViewById(R.id.tvConnStatus)
        btnLang = findViewById(R.id.btnLang)
        btnConnect = findViewById(R.id.btnConnect)
        tabLive = findViewById(R.id.tabLive)
        tabDtc = findViewById(R.id.tabDtc)
        tabConsole = findViewById(R.id.tabConsole)
        viewLive = findViewById(R.id.viewLive)
        viewDtc = findViewById(R.id.viewDtc)
        viewConsole = findViewById(R.id.viewConsole)
        cbFastTuning = findViewById(R.id.cbFastTuning)
        tvPollInfo = findViewById(R.id.tvPollInfo)
        btnLiveToggle = findViewById(R.id.btnLiveToggle)
        btnCsvRecord = findViewById(R.id.btnCsvRecord)
        btnCsvShare = findViewById(R.id.btnCsvShare)
        metricsContainer = findViewById(R.id.metricsContainer)
        btnScanDtc = findViewById(R.id.btnScanDtc)
        btnClearDtc = findViewById(R.id.btnClearDtc)
        tvDtcSummary = findViewById(R.id.tvDtcSummary)
        tvDtcList = findViewById(R.id.tvDtcList)
        btnPing = findViewById(R.id.btnPing)
        btnVer = findViewById(R.id.btnVer)
        btnVbatt = findViewById(R.id.btnVbatt)
        tvConsole = findViewById(R.id.tvConsole)
        consoleScroll = findViewById(R.id.consoleScroll)
    }

    private fun buildMetricGrid() {
        metricsContainer.removeAllViews()
        val dp = resources.displayMetrics.density
        var i = 0
        while (i < metricDefs.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (8 * dp).toInt() }
            }
            for (c in 0..1) {
                val def = metricDefs.getOrNull(i + c)
                if (def != null) {
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setBackgroundColor(Color.parseColor("#1E293B"))
                        setPadding((12 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (c == 0) marginEnd = (4 * dp).toInt() else marginStart = (4 * dp).toInt()
                        }
                    }
                    val lbl = TextView(this).apply {
                        text = if (langTr) def.labelTr else def.labelEn
                        setTextColor(Color.parseColor("#94A3B8"))
                        textSize = 11f
                    }
                    val valRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.BOTTOM
                    }
                    val valView = TextView(this).apply {
                        text = "--"
                        setTextColor(Color.parseColor("#F8FAFC"))
                        textSize = 24f
                        typeface = Typeface.MONOSPACE
                        setTypeface(typeface, Typeface.BOLD)
                    }
                    val unitView = TextView(this).apply {
                        text = " ${def.unit}"
                        setTextColor(Color.parseColor("#38BDF8"))
                        textSize = 12f
                        setPadding((4 * dp).toInt(), 0, 0, (3 * dp).toInt())
                    }
                    valRow.addView(valView)
                    valRow.addView(unitView)
                    card.addView(lbl)
                    card.addView(valRow)
                    row.addView(card)
                    metricLabelViews[def.key] = lbl
                    metricValueViews[def.key] = valView
                }
            }
            metricsContainer.addView(row)
            i += 2
        }
    }

    private fun applyLanguage() {
        btnLang.text = if (langTr) "EN" else "TR"
        val connected = client?.isRunning == true
        btnConnect.text = if (connected) {
            if (langTr) "Kes" else "Disconnect"
        } else {
            if (langTr) "Bağlan" else "Connect"
        }
        tabLive.text = if (langTr) "Canlı & Log" else "Live & Log"
        tabDtc.text = if (langTr) "DTC Tara" else "DTC Scan"
        tabConsole.text = if (langTr) "Konsol" else "Console"
        cbFastTuning.text = if (langTr) "Hızlı Tuning Log (~50 ms)" else "Fast Tuning Log (~50 ms)"
        btnLiveToggle.text = if (liveOn) {
            if (langTr) "Durdur" else "Stop Live"
        } else {
            if (langTr) "Başlat" else "Start Live"
        }
        btnCsvRecord.text = if (csvRecording) {
            if (langTr) "Kaydı Bitir" else "Stop CSV"
        } else {
            if (langTr) "CSV Kaydet" else "Record CSV"
        }
        btnCsvShare.text = if (langTr) "CSV Paylaş" else "Share CSV"
        btnScanDtc.text = if (langTr) "16 Modül Tara" else "Scan 16 Modules"
        btnClearDtc.text = if (langTr) "Tüm DTC Sil" else "Clear All DTCs"
        for (def in metricDefs) {
            metricLabelViews[def.key]?.text = if (langTr) def.labelTr else def.labelEn
        }
        if (!connected) {
            updateStatus(if (langTr) "USB Bağlı Değil" else "USB Disconnected", false)
        }
    }

    private fun showTab(idx: Int) {
        viewLive.visibility = if (idx == 0) View.VISIBLE else View.GONE
        viewDtc.visibility = if (idx == 1) View.VISIBLE else View.GONE
        viewConsole.visibility = if (idx == 2) View.VISIBLE else View.GONE
        val activeColor = Color.parseColor("#38BDF8")
        val tabs = listOf(tabLive, tabDtc, tabConsole)
        tabs.forEachIndexed { i, b ->
            if (i == idx) {
                b.setBackgroundColor(activeColor)
                b.setTextColor(Color.parseColor("#0F172A"))
            } else {
                b.setBackgroundColor(Color.TRANSPARENT)
                b.setTextColor(Color.parseColor("#F8FAFC"))
            }
        }
    }

    private fun updateStatus(msg: String, ok: Boolean) {
        runOnUiThread {
            tvConnStatus.text = msg
            tvConnStatus.setTextColor(
                if (ok) Color.parseColor("#22C55E") else Color.parseColor("#94A3B8")
            )
        }
    }

    private fun logLine(msg: String) {
        runOnUiThread {
            val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
            val prev = tvConsole.text.toString()
            val lines = if (prev.length > 14000) prev.takeLast(10000) else prev
            tvConsole.text = "$lines[$ts] $msg\n"
            consoleScroll.post { consoleScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun connectTeensy() {
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        if (drivers.isEmpty()) {
            val msg = if (langTr) "USB OTG Teensy bulunamadı!" else "No USB OTG Teensy found!"
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            logLine(msg)
            return
        }
        val driver = drivers.firstOrNull { it.device.vendorId == 0x16C0 } ?: drivers[0]
        val dev = driver.device
        if (usbManager.hasPermission(dev)) {
            openTeensyDevice(dev)
        } else {
            pendingDevice = dev
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(this, 0, Intent(actionUsbPerm), flags)
            usbManager.requestPermission(dev, pi)
        }
    }

    private fun openTeensyDevice(dev: UsbDevice) {
        updateStatus(if (langTr) "Bağlanıyor..." else "Connecting...", false)
        worker.execute {
            try {
                val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
                val driver = drivers.firstOrNull { it.device.deviceId == dev.deviceId }
                    ?: throw IllegalStateException("Driver unavailable")
                val conn = usbManager.openDevice(driver.device)
                    ?: throw IllegalStateException("USB openDevice failed")
                val port = driver.ports[0]
                port.open(conn)
                val c = TeensyCanClient(port) { logLine(it) }
                c.start()
                val (ok, info) = c.initDualCan()
                if (!ok) {
                    c.close()
                    updateStatus(info, false)
                    logLine("Init failed: $info")
                    return@execute
                }
                val vbatt = c.readVbattVolts()
                client = c
                val vbTxt = if (vbatt != null) String.format(Locale.US, " · %.2fV", vbatt) else ""
                updateStatus((if (langTr) "Teensy Bağlı (HS+MS)" else "Teensy Connected (HS+MS)") + vbTxt, true)
                logLine("Connected: $info$vbTxt")
                runOnUiThread {
                    btnConnect.text = if (langTr) "Kes" else "Disconnect"
                    btnConnect.setBackgroundColor(Color.parseColor("#EF4444"))
                }
            } catch (e: Exception) {
                logLine("Connect error: ${e.message}")
                updateStatus("Error: ${e.message}", false)
            }
        }
    }

    private fun disconnect() {
        liveOn = false
        csvRecording = false
        val c = client
        client = null
        worker.execute {
            c?.close()
            runOnUiThread {
                btnConnect.text = if (langTr) "Bağlan" else "Connect"
                btnConnect.setBackgroundColor(Color.parseColor("#38BDF8"))
                btnLiveToggle.text = if (langTr) "Başlat" else "Start Live"
                btnLiveToggle.setBackgroundColor(Color.parseColor("#22C55E"))
                btnCsvRecord.text = if (langTr) "CSV Kaydet" else "Record CSV"
                updateStatus(if (langTr) "USB Bağlı Değil" else "USB Disconnected", false)
            }
        }
    }

    private fun toggleLive() {
        val c = client
        if (c == null || !c.isRunning) {
            Toast.makeText(this, if (langTr) "Önce Teensy bağlayın" else "Connect Teensy first", Toast.LENGTH_SHORT).show()
            return
        }
        liveOn = !liveOn
        if (liveOn) {
            btnLiveToggle.text = if (langTr) "Durdur" else "Stop Live"
            btnLiveToggle.setBackgroundColor(Color.parseColor("#EF4444"))
            scheduleLivePoll()
        } else {
            btnLiveToggle.text = if (langTr) "Başlat" else "Start Live"
            btnLiveToggle.setBackgroundColor(Color.parseColor("#22C55E"))
        }
    }

    private fun scheduleLivePoll() {
        worker.execute {
            while (liveOn) {
                val c = client ?: break
                val fastMode = cbFastTuning.isChecked
                val t0 = System.currentTimeMillis()
                val m = c.readObdMetrics(fastMode)
                lastPollMs = System.currentTimeMillis() - t0
                val now = System.currentTimeMillis()

                if (csvRecording) {
                    if (csvStartMs == 0L) csvStartMs = now
                    val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).format(Date(now))
                    val modeStr = if (fastMode) "tuning" else "full"
                    val vals = listOf(
                        iso,
                        (now - csvStartMs).toString(),
                        lastPollMs.toString(),
                        modeStr,
                        m["rpm"]?.toString() ?: "",
                        m["speed_kmh"]?.toString() ?: "",
                        m["boost_actual"]?.toString() ?: "",
                        m["rail_pressure"]?.toString() ?: "",
                        m["maf_gps"]?.toString() ?: "",
                        m["pedal_pos"]?.toString() ?: "",
                        m["intake_temp"]?.toString() ?: "",
                        m["coolant_temp"]?.toString() ?: "",
                        m["ambient_temp"]?.toString() ?: "",
                        m["battery_voltage"]?.toString() ?: "",
                        m["engine_load"]?.toString() ?: "",
                        m["throttle_pos"]?.toString() ?: ""
                    )
                    synchronized(csvRows) { csvRows.add(vals.joinToString(",")) }
                }

                val rowCount = synchronized(csvRows) { csvRows.size }
                runOnUiThread {
                    for (def in metricDefs) {
                        val v = m[def.key]
                        metricValueViews[def.key]?.text = v?.toString() ?: "--"
                    }
                    tvPollInfo.text = "$lastPollMs ms | $rowCount rows"
                    btnCsvShare.isEnabled = rowCount > 0
                }
                val sleepMs = if (fastMode) 50L else 250L
                try { Thread.sleep(sleepMs) } catch (_: InterruptedException) { break }
            }
        }
    }

    private fun toggleCsvRecording() {
        csvRecording = !csvRecording
        if (csvRecording) {
            synchronized(csvRows) { csvRows.clear() }
            csvStartMs = System.currentTimeMillis()
            btnCsvRecord.text = if (langTr) "Kaydı Bitir" else "Stop CSV"
            btnCsvShare.isEnabled = false
            logLine("CSV recording started")
            if (!liveOn && client?.isRunning == true) toggleLive()
        } else {
            btnCsvRecord.text = if (langTr) "CSV Kaydet" else "Record CSV"
            val count = synchronized(csvRows) { csvRows.size }
            btnCsvShare.isEnabled = count > 0
            logLine("CSV recording stopped ($count rows)")
        }
    }

    private fun shareCsvFile() {
        val snapshot = synchronized(csvRows) { csvRows.toList() }
        if (snapshot.isEmpty()) return
        try {
            val dir = File(cacheDir, "csv").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outFile = File(dir, "Volvo_Log_$stamp.csv")
            val header = "time,elapsed_ms,poll_ms,mode,rpm,speed_kmh,boost_actual,rail_pressure,maf_gps,pedal_pos,intake_temp,coolant_temp,ambient_temp,battery_voltage,engine_load,throttle_pos\n"
            outFile.writeText(header + snapshot.joinToString("\n") + "\n", Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", outFile)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/csv"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, if (langTr) "CSV Paylaş" else "Share CSV"))
        } catch (e: Exception) {
            Toast.makeText(this, "CSV error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun runDtcScan() {
        val c = client
        if (c == null || !c.isRunning) {
            Toast.makeText(this, if (langTr) "Önce Teensy bağlayın" else "Connect Teensy first", Toast.LENGTH_SHORT).show()
            return
        }
        val wasLive = liveOn
        liveOn = false
        btnScanDtc.isEnabled = false
        tvDtcSummary.text = if (langTr) "HS+MS 16 modül taranıyor..." else "Scanning 16 modules (HS+MS)..."
        worker.execute {
            val res = c.scanAllDtcs()
            runOnUiThread {
                btnScanDtc.isEnabled = true
                tvDtcSummary.text = if (langTr) {
                    "Yanıt veren: ${res.respondedModules.size} modül (${res.respondedModules.joinToString(", ")})\nDTC sayısı: ${res.dtcs.size}"
                } else {
                    "Responded: ${res.respondedModules.size} modules (${res.respondedModules.joinToString(", ")})\nDTCs found: ${res.dtcs.size}"
                }
                tvDtcList.text = if (res.dtcs.isEmpty()) {
                    if (langTr) "Arıza kodu yok." else "No DTCs found."
                } else {
                    res.dtcs.joinToString("\n") { "• ${it.first}  (${it.second})" }
                }
                logLine("DTC scan done: ${res.respondedModules.size} modules, ${res.dtcs.size} DTCs")
                if (wasLive) {
                    liveOn = true
                    scheduleLivePoll()
                }
            }
        }
    }

    private fun confirmClearDtcs() {
        if (client?.isRunning != true) return
        AlertDialog.Builder(this)
            .setTitle(if (langTr) "Tüm DTC'leri Sil" else "Clear All DTCs")
            .setMessage(
                if (langTr) "Tüm modüllerdeki arıza kodları silinecek. Devam edilsin mi?"
                else "Clear trouble codes across all responding modules?"
            )
            .setPositiveButton(if (langTr) "Sil" else "Clear") { _, _ ->
                val c = client ?: return@setPositiveButton
                liveOn = false
                btnClearDtc.isEnabled = false
                tvDtcSummary.text = if (langTr) "DTC siliniyor..." else "Clearing DTCs..."
                worker.execute {
                    val cleared = c.clearAllDtcs()
                    runOnUiThread {
                        btnClearDtc.isEnabled = true
                        tvDtcSummary.text = if (langTr) {
                            "Silinen modüller (${cleared.size}): ${cleared.joinToString(", ")}"
                        } else {
                            "Cleared modules (${cleared.size}): ${cleared.joinToString(", ")}"
                        }
                        logLine("DTC clear ack: ${cleared.joinToString(", ")}")
                    }
                }
            }
            .setNegativeButton(if (langTr) "İptal" else "Cancel", null)
            .show()
    }

    private fun runConsoleCmd(cmd: String) {
        val c = client
        if (c == null || !c.isRunning) {
            logLine("Not connected")
            return
        }
        worker.execute {
            logLine(">> $cmd")
            val r = c.sendCommand(cmd, 500) ?: "(timeout)"
            logLine("<< $r")
        }
    }
}

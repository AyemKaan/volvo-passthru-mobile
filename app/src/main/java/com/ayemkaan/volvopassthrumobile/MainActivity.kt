package com.ayemkaan.volvopassthrumobile

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private val actionUsbPerm = "com.ayemkaan.volvopassthrumobile.USB_PERMISSION"
    private val connLock = Any()
    private val bgPool = Executors.newSingleThreadExecutor()

    private lateinit var usbManager: UsbManager
    private lateinit var webView: WebView
    private lateinit var httpServer: LocalDiagHttpServer

    @Volatile
    private var client: TeensyCanClient? = null
    @Volatile
    private var permLatch: CountDownLatch? = null
    @Volatile
    private var permGranted: Boolean = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                actionUsbPerm -> {
                    permGranted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    permLatch?.countDown()
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    autoConnectAsync()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    closeClient()
                    notifyWebUsbState()
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Teensy USB bağlantısı kesildi", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        webView = findViewById(R.id.webView)

        val filter = IntentFilter().apply {
            addAction(actionUsbPerm)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }

        httpServer = LocalDiagHttpServer(
            context = this,
            port = 8090,
            getClient = { client },
            ensureConnected = { ensureTeensyConnected() },
            disconnectClient = { closeClient() },
            getDeviceName = { findTeensyDeviceName() }
        )
        httpServer.start()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = false
            builtInZoomControls = false
            displayZoomControls = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                autoConnectAsync()
            }
        }
        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        webView.loadUrl("http://127.0.0.1:8090/")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            autoConnectAsync()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        try { httpServer.stop() } catch (_: Exception) {}
        closeClient()
        bgPool.shutdownNow()
    }

    private fun autoConnectAsync() {
        bgPool.execute {
            val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
            if (drivers.isEmpty()) {
                notifyWebUsbState()
                return@execute
            }
            val (ok, msg) = ensureTeensyConnected()
            notifyWebUsbState()
            if (ok) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Teensy otomatik bağlandı", Toast.LENGTH_SHORT).show()
                }
            } else if (!msg.contains("not found", ignoreCase = true)) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun notifyWebUsbState() {
        runOnUiThread {
            try {
                webView.evaluateJavascript("window.onUsbStateChanged && window.onUsbStateChanged();", null)
            } catch (_: Exception) {
            }
        }
    }

    private fun findTeensyDeviceName(): String? {
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        if (drivers.isEmpty()) return null
        val driver = drivers.firstOrNull { it.device.vendorId == 0x16C0 } ?: drivers[0]
        val prod = driver.device.productName ?: "Teensy 4.0 Dual-CAN"
        return "$prod (VID:${String.format("%04X", driver.device.vendorId)})"
    }

    private fun ensureTeensyConnected(): Pair<Boolean, String> {
        synchronized(connLock) {
            client?.let {
                if (it.isRunning) return Pair(true, "Already connected")
            }
            val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
            if (drivers.isEmpty()) {
                return Pair(false, "Teensy 4.0 USB OTG bulunamadı. Kabloyu kontrol edin.")
            }
            val driver = drivers.firstOrNull { it.device.vendorId == 0x16C0 } ?: drivers[0]
            val dev: UsbDevice = driver.device

            if (!usbManager.hasPermission(dev)) {
                permGranted = false
                val latch = CountDownLatch(1)
                permLatch = latch
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val pi = PendingIntent.getBroadcast(this, 0, Intent(actionUsbPerm), flags)
                usbManager.requestPermission(dev, pi)
                val got = latch.await(12, TimeUnit.SECONDS)
                permLatch = null
                if (!got) return Pair(false, "USB izin isteği zaman aşımına uğradı.")
                if (!permGranted) return Pair(false, "USB izni reddedildi.")
            }

            return try {
                val conn = usbManager.openDevice(dev)
                    ?: return Pair(false, "USB openDevice başarısız.")
                val port = driver.ports[0]
                port.open(conn)
                val c = TeensyCanClient(port) { }
                c.start()
                val (ok, info) = c.initDualCan()
                if (!ok) {
                    c.close()
                    Pair(false, "Teensy başlatma hatası: $info")
                } else {
                    client = c
                    Pair(true, info)
                }
            } catch (e: Exception) {
                Pair(false, "USB hatası: ${e.message}")
            }
        }
    }

    private fun closeClient() {
        val c = client
        client = null
        try { c?.close() } catch (_: Exception) {}
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun saveCsv(fileName: String, csvContent: String) {
            runOnUiThread {
                try {
                    val safeName = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    val dir = File(cacheDir, "csv").apply { mkdirs() }
                    val outFile = File(dir, safeName)
                    outFile.writeText(csvContent, Charsets.UTF_8)
                    val uri = FileProvider.getUriForFile(
                        this@MainActivity,
                        "${packageName}.fileprovider",
                        outFile
                    )
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/csv"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent, "CSV Log Paylaş"))
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "CSV kaydetme hatası: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}

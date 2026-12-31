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

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.ProbeTable
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private fun isTrLocale(): Boolean =
        Locale.getDefault().language.lowercase(Locale.US).startsWith("tr")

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
                        val msg = if (isTrLocale()) "Teensy USB bağlantısı kesildi" else "Teensy USB disconnected"
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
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
            ensureConnected = { ro, isTr -> ensureTeensyConnected(ro, isTr) },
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
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return openExternalIfNeeded(request?.url)
            }

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                return openExternalIfNeeded(url?.let { Uri.parse(it) })
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                autoConnectAsync()
            }
        }
        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        webView.loadUrl("http://127.0.0.1:8090/")
    }

    private fun openExternalIfNeeded(uri: Uri?): Boolean {
        if (uri == null) return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.lowercase() ?: return false
        if (host == "127.0.0.1" || host == "localhost") return false
        return try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
            true
        } catch (_: Exception) {
            true
        }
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

    private fun findTeensyDriver(): UsbSerialDriver? {
        val defaultDrivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        defaultDrivers.firstOrNull { it.device.vendorId == 0x16C0 }?.let { return it }

        val customTable = ProbeTable().apply {
            val pids = intArrayOf(0x0483, 0x0486, 0x0487, 0x0489, 0x048A)
            for (pid in pids) {
                addProduct(0x16C0, pid, CdcAcmSerialDriver::class.java)
            }
        }
        val customDrivers = UsbSerialProber(customTable).findAllDrivers(usbManager)
        customDrivers.firstOrNull { it.device.vendorId == 0x16C0 }?.let { return it }
        return defaultDrivers.firstOrNull() ?: customDrivers.firstOrNull()
    }

    private fun autoConnectAsync() {
        bgPool.execute {
            if (findTeensyDriver() == null) {
                notifyWebUsbState()
                return@execute
            }
            val isTr = isTrLocale()
            val (ok, msg) = ensureTeensyConnected(false, isTr)
            notifyWebUsbState()
            if (ok) {
                runOnUiThread {
                    val tMsg = if (isTr) "Teensy otomatik bağlandı" else "Teensy auto-connected"
                    Toast.makeText(this@MainActivity, tMsg, Toast.LENGTH_SHORT).show()
                }
            } else if (!msg.contains("not found", ignoreCase = true) && !msg.contains("bulunamadı", ignoreCase = true)) {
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
        val driver = findTeensyDriver() ?: return null
        val prod = driver.device.productName ?: "Teensy 4.0 Dual-CAN"
        return "$prod (VID:${String.format("%04X", driver.device.vendorId)})"
    }

    private fun ensureTeensyConnected(startReadOnly: Boolean = false, isTr: Boolean = isTrLocale()): Pair<Boolean, String> {
        synchronized(connLock) {
            client?.let {
                if (it.isRunning) {
                    if (startReadOnly && !it.readOnlySession) it.setReadOnlyMode(true)
                    return Pair(true, "Already connected")
                }
            }
            val driver = findTeensyDriver()
                ?: return Pair(
                    false,
                    if (isTr) "Teensy 4.0 USB OTG bulunamadı. Kabloyu kontrol edin."
                    else "Teensy 4.0 USB OTG not found. Check your OTG cable."
                )
            val dev: UsbDevice = driver.device

            if (!usbManager.hasPermission(dev)) {
                permGranted = false
                val latch = CountDownLatch(1)
                permLatch = latch
                val permIntent = Intent(actionUsbPerm).apply {
                    setPackage(packageName)
                }
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                try {
                    val pi = PendingIntent.getBroadcast(this, 0, permIntent, flags)
                    usbManager.requestPermission(dev, pi)
                } catch (e: Exception) {
                    permLatch = null
                    return Pair(
                        false,
                        if (isTr) "USB izin isteği başlatılamadı: ${e.message}"
                        else "Could not start USB permission prompt: ${e.message}"
                    )
                }
                val got = latch.await(12, TimeUnit.SECONDS)
                permLatch = null
                if (!got) return Pair(false, if (isTr) "USB izin isteği zaman aşımına uğradı." else "USB permission request timed out.")
                if (!permGranted) return Pair(false, if (isTr) "USB izni reddedildi." else "USB permission denied.")
            }

            return try {
                val conn = usbManager.openDevice(dev)
                    ?: return Pair(false, if (isTr) "USB openDevice başarısız." else "USB openDevice failed.")
                val port = driver.ports[0]
                port.open(conn)
                val c = TeensyCanClient(port) { }
                c.start()
                val (ok, info) = c.initDualCan(startReadOnly)
                if (!ok) {
                    c.close()
                    Pair(false, if (isTr) "Teensy başlatma hatası: $info" else "Teensy initialization error: $info")
                } else {
                    client = c
                    val fgText = if (isTr) {
                        if (startReadOnly) "Bağlı (Salt-Okunur) · HS 500k + MS 125k" else "Bağlı · HS 500k + MS 125k"
                    } else {
                        if (startReadOnly) "Connected (Read-Only) · HS 500k + MS 125k" else "Connected · HS 500k + MS 125k"
                    }
                    DiagForegroundService.start(this@MainActivity, fgText)
                    Pair(true, info)
                }
            } catch (e: Exception) {
                Pair(false, if (isTr) "USB hatası: ${e.message}" else "USB error: ${e.message}")
            }
        }
    }

    private fun closeClient() {
        val c = client
        client = null
        try { c?.close() } catch (_: Exception) {}
        DiagForegroundService.stop(this)
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun setKeepScreenOn(enabled: Boolean) {
            runOnUiThread {
                try {
                    if (enabled) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                } catch (_: Exception) {
                }
            }
        }

        @JavascriptInterface
        fun saveFile(fileName: String, mimeType: String, content: String) {
            runOnUiThread {
                try {
                    val safeName = fileName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    val dir = File(cacheDir, "exports").apply { mkdirs() }
                    val outFile = File(dir, safeName)
                    outFile.writeText(content, Charsets.UTF_8)
                    val uri = FileProvider.getUriForFile(
                        this@MainActivity,
                        "${packageName}.fileprovider",
                        outFile
                    )
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = mimeType.ifBlank { "text/plain" }
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val shareTitle = if (isTrLocale()) "Paylaş" else "Share"
                    startActivity(Intent.createChooser(intent, shareTitle))
                } catch (e: Exception) {
                    val errTxt = if (isTrLocale()) "Dosya paylaşma hatası: ${e.message}" else "File share error: ${e.message}"
                    Toast.makeText(this@MainActivity, errTxt, Toast.LENGTH_LONG).show()
                }
            }
        }

        @JavascriptInterface
        fun saveCsv(fileName: String, csvContent: String) {
            saveFile(fileName, "text/csv", csvContent)
        }
    }
}

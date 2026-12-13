package com.arie.vwcockpit

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

class MainActivity : Activity() {

    private lateinit var webView: WebView
    private var btAdapter: BluetoothAdapter? = null
    private var btSocket: BluetoothSocket? = null
    private var outStream: OutputStream? = null
    private var inStream: InputStream? = null
    private var isReading = false

    // Standard ELM327 Serial Port Profile (SPP) UUID
    private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Keep screen on & enable fullscreen immersive mode for Imagebon M70 Plus (1920x720)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemUI()

        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        btAdapter = btManager.adapter

        webView = WebView(this)
        setContentView(webView)

        val settings: WebSettings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true

        webView.webViewClient = WebViewClient()
        webView.webChromeClient = WebChromeClient()
        webView.addJavascriptInterface(OBDBridge(), "AndroidOBD")

        requestBluetoothPermissions()
        webView.loadUrl("file:///android_asset/index.html")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUI()
    }

    private fun hideSystemUI() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            or View.SYSTEM_UI_FLAG_FULLSCREEN
        )
    }

    private fun requestBluetoothPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val perms = arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(perms, 101)
            }
        } else {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 102)
            }
        }
    }

    inner class OBDBridge {
        @SuppressLint("MissingPermission")
        @JavascriptInterface
        fun openDevicePicker() {
            runOnUiThread {
                val adapter = btAdapter
                if (adapter == null || !adapter.isEnabled) {
                    Toast.makeText(this@MainActivity, "אנא הפעל Bluetooth בהגדרות המסך", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }

                val pairedDevices: Set<BluetoothDevice> = adapter.bondedDevices
                if (pairedDevices.isEmpty()) {
                    Toast.makeText(this@MainActivity, "לא נמצאו מתאמי OBD מותאמים (Paired). בצע צימוד בהגדרות Android תחילה.", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }

                val deviceList = pairedDevices.toList()
                val names = deviceList.map { "${it.name ?: "Unknown"} (${it.address})" }.toTypedArray()

                AlertDialog.Builder(this@MainActivity)
                    .setTitle("בחר מתאם ELM327 מותאם")
                    .setItems(names) { _, which ->
                        connectToDevice(deviceList[which])
                    }
                    .setNegativeButton("ביטול", null)
                    .show()
            }
        }

        @JavascriptInterface
        fun sendCommand(cmd: String) {
            Thread {
                try {
                    outStream?.write(cmd.toByteArray(Charsets.UTF_8))
                    outStream?.flush()
                } catch (e: Exception) {
                    notifyStatus(false, "שגיאת שידור: ${e.message}")
                }
            }.start()
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectToDevice(device: BluetoothDevice) {
        Toast.makeText(this, "מתחבר ל-${device.name}...", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                isReading = false
                btSocket?.close()
                btAdapter?.cancelDiscovery()

                val socket = device.createRfcommSocketToServiceRecord(SPP_UUID)
                socket.connect()

                btSocket = socket
                outStream = socket.outputStream
                inStream = socket.inputStream
                isReading = true

                notifyStatus(true, "ELM327 מחובר (${device.name})")
                startReadLoop()
            } catch (e: Exception) {
                notifyStatus(false, "החיבור נכשל")
                runOnUiThread {
                    Toast.makeText(this, "שגיאת חיבור: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun startReadLoop() {
        val buffer = ByteArray(1024)
        val sb = StringBuilder()
        while (isReading) {
            try {
                val bytesRead = inStream?.read(buffer) ?: -1
                if (bytesRead > 0) {
                    val chunk = String(buffer, 0, bytesRead, Charsets.UTF_8)
                    sb.append(chunk)
                    if (sb.contains(">")) {
                        val fullResp = sb.toString()
                        sb.clear()
                        sendDataToWeb(fullResp)
                    }
                }
            } catch (e: Exception) {
                isReading = false
                notifyStatus(false, "החיבור נותק")
                break
            }
        }
    }

    private fun sendDataToWeb(raw: String) {
        val escaped = raw.replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\r", "\\r")
            .replace("\n", "\\n")
        runOnUiThread {
            webView.evaluateJavascript("if(window.onNativeOBDData) window.onNativeOBDData('$escaped');", null)
        }
    }

    private fun notifyStatus(connected: Boolean, msg: String) {
        val escapedMsg = msg.replace("'", "\\'")
        runOnUiThread {
            webView.evaluateJavascript("if(window.onNativeOBDStatus) window.onNativeOBDStatus($connected, '$escapedMsg');", null)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isReading = false
        try { btSocket?.close() } catch (_: Exception) {}
    }
}


package com.intercom.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this)
        setContentView(webView)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.webViewClient = WebViewClient()
        webView.addJavascriptInterface(Bridge(), "AndroidInterface")

        /* события нативного сервиса -> в HTML-интерфейс */
        IntercomService.onEvent = { type, data ->
            runOnUiThread {
                val safe = data.replace("\\", "\\\\").replace("'", "\\'")
                webView.evaluateJavascript(
                    "window.intercomEvent && window.intercomEvent('$type','$safe');", null
                )
            }
        }

        /* имя устройства: загружаем сохранённое */
        AirConfig.deviceName = getSharedPreferences("intercom", MODE_PRIVATE)
            .getString("deviceName", "") ?: ""

        webView.loadUrl("file:///android_asset/intercom.html")
        askPermissions()
    }

    private fun askPermissions() {
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_PHONE_STATE
        )
        if (Build.VERSION.SDK_INT >= 31) perms.add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        val need = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
    }

    inner class Bridge {
        @JavascriptInterface fun startAir() {
            AirConfig.airOn = true
            ContextCompat.startForegroundService(
                this@MainActivity, Intent(this@MainActivity, IntercomService::class.java)
            )
        }
        @JavascriptInterface fun stopAir() {
            AirConfig.airOn = false
            stopService(Intent(this@MainActivity, IntercomService::class.java))
        }
        @JavascriptInterface fun exitApp() {
            AirConfig.airOn = false
            stopService(Intent(this@MainActivity, IntercomService::class.java))
            runOnUiThread { finishAffinity() }
        }
        @JavascriptInterface fun setDelay(sec: Int) { AirConfig.delaySec = sec }
        @JavascriptInterface fun setSensitivity(v: Int) { AirConfig.sensitivity = v }
        @JavascriptInterface fun setSpeechVolume(v: Int) { AirConfig.speechVolume = v }
        @JavascriptInterface fun setBridge(v: Boolean) { AirConfig.bridge = v }
        @JavascriptInterface fun setSleepOnCall(v: Boolean) {
            AirConfig.sleepOnCall = v
            if (!v) IntercomService.instance?.wakeUp()   // сон выключили — эфир просыпается сразу
        }
        @JavascriptInterface fun startDiscovery() { AirConfig.wantDiscovery = true }
        @JavascriptInterface fun connectTo(ip: String) { IntercomService.instance?.connectTo(ip) }
        @JavascriptInterface fun disconnect(ip: String) { IntercomService.instance?.disconnectPeer(ip) }
        @JavascriptInterface fun getDevices(): String = IntercomService.instance?.devicesJson() ?: "[]"
        @JavascriptInterface fun setDeviceName(n: String) {
            AirConfig.deviceName = n
            getSharedPreferences("intercom", MODE_PRIVATE)
                .edit().putString("deviceName", n).apply()
        }
        @JavascriptInterface fun getDeviceName(): String = AirConfig.deviceName
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }
}

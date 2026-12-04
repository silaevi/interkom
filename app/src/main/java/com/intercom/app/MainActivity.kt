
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
        webView.webChromeClient = object : android.webkit.WebChromeClient() {}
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

        /* загружаем все сохранённые настройки */
        getSharedPreferences("intercom", MODE_PRIVATE).apply {
            AirConfig.deviceName = getString("deviceName", "") ?: ""
            AirConfig.delaySec = getInt("delaySec", 3)
            AirConfig.speechVolume = getInt("speechVolume", 80)
            AirConfig.sensitivity = getInt("sensitivity", 4)
            AirConfig.bridge = getBoolean("bridge", true)
            AirConfig.sleepOnCall = getBoolean("sleepOnCall", true)
        }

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
            val stop = Intent(this@MainActivity, IntercomService::class.java)
            stop.action = "com.intercom.app.STOP_SERVICE"
            startService(stop)
            runOnUiThread { finishAffinity() }
        }
        @JavascriptInterface fun setDelay(sec: Int) {
            AirConfig.delaySec = sec
            save("delaySec", sec)
        }
        @JavascriptInterface fun setSensitivity(v: Int) {
            AirConfig.sensitivity = v
            save("sensitivity", v)
        }
        @JavascriptInterface fun setSpeechVolume(v: Int) {
            AirConfig.speechVolume = v
            save("speechVolume", v)
        }
        @JavascriptInterface fun setBridge(v: Boolean) {
            AirConfig.bridge = v
            save("bridge", v)
        }
        @JavascriptInterface fun setSleepOnCall(v: Boolean) {
            AirConfig.sleepOnCall = v
            save("sleepOnCall", v)
            if (!v) IntercomService.instance?.wakeUp()   // сон выключили — эфир просыпается сразу
        }
        @JavascriptInterface fun startDiscovery() { AirConfig.wantDiscovery = true }
        @JavascriptInterface fun connectTo(ip: String) { IntercomService.instance?.connectTo(ip) }
        @JavascriptInterface fun disconnect(ip: String) { IntercomService.instance?.disconnectPeer(ip) }
        @JavascriptInterface fun getDevices(): String = IntercomService.instance?.devicesJson() ?: "[]"
        @JavascriptInterface fun setDeviceName(n: String) {
            AirConfig.deviceName = n
            save("deviceName", n)
        }
        @JavascriptInterface fun getDeviceName(): String = AirConfig.deviceName

        /* все настройки одним пакетом — интерфейс выставляет ползунки при старте */
        @JavascriptInterface fun getSettings(): String =
            "{\"delaySec\":" + AirConfig.delaySec +
            ",\"speechVolume\":" + AirConfig.speechVolume +
            ",\"sensitivity\":" + AirConfig.sensitivity +
            ",\"bridge\":" + AirConfig.bridge +
            ",\"sleepOnCall\":" + AirConfig.sleepOnCall + "}"
    }

    private fun save(key: String, value: Any) {
        val e = getSharedPreferences("intercom", MODE_PRIVATE).edit()
        when (value) {
            is Int -> e.putInt(key, value)
            is Boolean -> e.putBoolean(key, value)
            is String -> e.putString(key, value)
        }
        e.apply()
    }

    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }
}

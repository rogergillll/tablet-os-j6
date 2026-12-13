package com.tabletos.launcher

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Bundle
import android.provider.Settings
import android.util.Base64
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        setContentView(webView)
        enableImmersiveMode()

        val ws: WebSettings = webView.settings
        ws.javaScriptEnabled = true
        ws.domStorageEnabled = true
        ws.allowFileAccess = true
        ws.allowContentAccess = true
        ws.cacheMode = WebSettings.LOAD_DEFAULT
        ws.useWideViewPort = true
        ws.loadWithOverviewMode = true

        webView.setBackgroundColor(0xFF0C0E12.toInt())
        webView.webViewClient = WebViewClient()
        webView.addJavascriptInterface(AndroidBridge(this), "AndroidBridge")
        webView.loadUrl("file:///android_asset/index.html")
    }

    override fun onResume() {
        super.onResume()
        enableImmersiveMode()
        if (::webView.isInitialized) {
            webView.evaluateJavascript("window.refreshNativeStatus && window.refreshNativeStatus();", null)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enableImmersiveMode()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Nao sai do Launcher ao apertar Voltar na tela inicial
        webView.evaluateJavascript("window.handleNativeBack && window.handleNativeBack();", null)
    }

    private fun enableImmersiveMode() {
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

    inner class AndroidBridge(private val ctx: Context) {

        @JavascriptInterface
        fun getInstalledAppsJson(): String {
            val pm = ctx.packageManager
            val intent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val apps = pm.queryIntentActivities(intent, 0)
                .filter { it.activityInfo.packageName != ctx.packageName }
                .sortedBy { it.loadLabel(pm).toString().lowercase() }

            val arr = JSONArray()
            val seen = HashSet<String>()

            for (ri in apps) {
                val pkg = ri.activityInfo.packageName
                if (!seen.add(pkg)) continue

                val label = ri.loadLabel(pm).toString()
                val iconB64 = try {
                    drawableToBase64(ri.loadIcon(pm))
                } catch (e: Exception) {
                    ""
                }

                val obj = JSONObject()
                obj.put("name", label)
                obj.put("pkg", pkg)
                obj.put("icon", iconB64)
                arr.put(obj)
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun launchApp(packageName: String): Boolean {
            return try {
                val launchIntent = ctx.packageManager.getLaunchIntentForPackage(packageName)
                if (launchIntent != null) {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(launchIntent)
                    true
                } else {
                    false
                }
            } catch (e: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun openUrl(url: String) {
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(intent)
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun openSearch(query: String, target: String) {
            val encoded = Uri.encode(query.trim())
            val url = if (target == "youtube") {
                if (encoded.isEmpty()) "https://www.youtube.com"
                else "https://www.youtube.com/results?search_query=$encoded"
            } else {
                if (encoded.isEmpty()) "https://www.google.com"
                else "https://www.google.com/search?q=$encoded"
            }
            openUrl(url)
        }

        @JavascriptInterface
        fun openWifiSettings() {
            try {
                val i = Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(i)
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun openAndroidSettings() {
            try {
                val i = Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(i)
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun openHomeSettings() {
            try {
                val i = Intent(Settings.ACTION_HOME_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(i)
            } catch (_: Exception) {
                openAndroidSettings()
            }
        }

        @JavascriptInterface
        fun getDeviceStatsJson(): String {
            val obj = JSONObject()
            try {
                val batIntent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val level = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = batIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
                val status = batIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
                val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
                obj.put("battery", pct)
                obj.put("charging", charging)
            } catch (_: Exception) {
                obj.put("battery", -1)
                obj.put("charging", false)
            }

            try {
                val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                val info = wm.connectionInfo
                val speed = info?.linkSpeed ?: -1
                obj.put("wifiSpeed", speed)
                obj.put("wifiEnabled", wm.isWifiEnabled)
            } catch (_: Exception) {
                obj.put("wifiSpeed", -1)
                obj.put("wifiEnabled", true)
            }

            return obj.toString()
        }

        private fun drawableToBase64(drawable: Drawable): String {
            val size = 96
            val bmp = if (drawable is BitmapDrawable && drawable.bitmap != null) {
                Bitmap.createScaledBitmap(drawable.bitmap, size, size, true)
            } else {
                val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                drawable.setBounds(0, 0, canvas.width, canvas.height)
                drawable.draw(canvas)
                bitmap
            }
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 90, baos)
            return "data:image/png;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        }
    }
}

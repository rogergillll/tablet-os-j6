package com.tabletos.launcher

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.util.Base64
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var currentBrightness: Float = 0.75f
    private val iconMemCache = ConcurrentHashMap<String, String>()
    @Volatile private var cachedAppsJson: String? = null
    @Volatile private var packagesDirty: Boolean = true

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            packagesDirty = true
            cachedAppsJson = null
            if (::webView.isInitialized) {
                runOnUiThread {
                    webView.evaluateJavascript("window.onPackagesChanged && window.onPackagesChanged();", null)
                }
            }
        }
    }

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

        webView.setBackgroundColor(0xFF0B0D12.toInt())
        webView.webViewClient = WebViewClient()
        webView.addJavascriptInterface(AndroidBridge(this), "AndroidBridge")

        val pkgFilter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        registerReceiver(packageReceiver, pkgFilter)

        webView.loadUrl("file:///android_asset/index.html")
    }

    override fun onResume() {
        super.onResume()
        enableImmersiveMode()
        if (::webView.isInitialized) {
            val dirty = packagesDirty
            webView.evaluateJavascript("window.onNativeResume && window.onNativeResume($dirty);", null)
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(packageReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enableImmersiveMode()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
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

        private fun getIconCacheDir(): File {
            val dir = File(ctx.cacheDir, "icons_v3")
            if (!dir.exists()) dir.mkdirs()
            return dir
        }

        @JavascriptInterface
        fun getInstalledAppsJson(forceRefresh: Boolean): String {
            if (!forceRefresh && !packagesDirty && cachedAppsJson != null) {
                return cachedAppsJson!!
            }

            val pm = ctx.packageManager
            val combined = ArrayList<ResolveInfo>()

            val normalIntent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            combined.addAll(pm.queryIntentActivities(normalIntent, 0))

            val tvIntent = Intent(Intent.ACTION_MAIN, null).apply {
                addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
            }
            combined.addAll(pm.queryIntentActivities(tvIntent, 0))

            val seen = HashSet<String>()
            val unique = ArrayList<ResolveInfo>()
            for (ri in combined) {
                val pkg = ri.activityInfo.packageName
                if (pkg != ctx.packageName && seen.add(pkg)) {
                    unique.add(ri)
                }
            }

            unique.sortBy { it.loadLabel(pm).toString().lowercase() }

            val cacheDir = getIconCacheDir()
            val arr = JSONArray()
            for (ri in unique) {
                val pkg = ri.activityInfo.packageName
                val label = ri.loadLabel(pm).toString()
                val updateStamp = try { pm.getPackageInfo(pkg, 0).lastUpdateTime } catch (_: Exception) { 0L }
                val cacheKey = "${pkg}_${updateStamp}"
                val iconB64 = getCachedOrRenderIcon(cacheDir, cacheKey, ri, forceRefresh)

                val obj = JSONObject()
                obj.put("name", label)
                obj.put("pkg", pkg)
                obj.put("icon", iconB64)
                arr.put(obj)
            }

            val result = arr.toString()
            cachedAppsJson = result
            packagesDirty = false
            return result
        }

        private fun getCachedOrRenderIcon(cacheDir: File, cacheKey: String, ri: ResolveInfo, forceRefresh: Boolean): String {
            if (!forceRefresh) {
                iconMemCache[cacheKey]?.let { return it }
                val diskFile = File(cacheDir, "$cacheKey.b64")
                if (diskFile.exists()) {
                    try {
                        val b64 = diskFile.readText()
                        if (b64.startsWith("data:image/")) {
                            iconMemCache[cacheKey] = b64
                            return b64
                        }
                    } catch (_: Exception) {}
                }
            }
            val b64 = try { drawableToBase64(ri.loadIcon(ctx.packageManager)) } catch (_: Exception) { "" }
            if (b64.isNotEmpty()) {
                iconMemCache[cacheKey] = b64
                try { File(cacheDir, "$cacheKey.b64").writeText(b64) } catch (_: Exception) {}
            }
            return b64
        }

        @JavascriptInterface
        fun launchApp(packageName: String): Boolean {
            return try {
                val pm = ctx.packageManager
                var launchIntent = pm.getLaunchIntentForPackage(packageName)
                if (launchIntent == null) launchIntent = pm.getLeanbackLaunchIntentForPackage(packageName)
                if (launchIntent != null) {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ctx.startActivity(launchIntent)
                    true
                } else false
            } catch (_: Exception) { false }
        }

        @JavascriptInterface
        fun openAppInfo(packageName: String) {
            try {
                ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.parse("package:$packageName")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun uninstallApp(packageName: String) {
            try {
                ctx.startActivity(Intent(Intent.ACTION_DELETE).apply {
                    data = Uri.parse("package:$packageName")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun openUrl(url: String) {
            try {
                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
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
        fun sendMediaKey(action: String) {
            try {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val keyCode = when (action) {
                    "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
                    "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                }
                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun adjustVolume(delta: Int) {
            try {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val dir = if (delta >= 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, AudioManager.FLAG_SHOW_UI)
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun canWriteSystemSettings(): Boolean {
            return try { Settings.System.canWrite(ctx) } catch (_: Exception) { false }
        }

        @JavascriptInterface
        fun requestWriteSettings() {
            try {
                ctx.startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                    data = Uri.parse("package:${ctx.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun setBrightness(level: Float): Boolean {
            val clamped = level.coerceIn(0.08f, 1.0f)
            currentBrightness = clamped
            if (canWriteSystemSettings()) {
                try {
                    Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                    Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, (clamped * 255).toInt().coerceIn(15, 255))
                    runOnUiThread {
                        val lp = window.attributes
                        lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                        window.attributes = lp
                    }
                    return true
                } catch (_: Exception) {}
            }
            runOnUiThread {
                try {
                    val lp = window.attributes
                    lp.screenBrightness = clamped
                    window.attributes = lp
                } catch (_: Exception) {}
            }
            return false
        }

        @JavascriptInterface
        fun getBatteryDetailsJson(): String {
            val obj = JSONObject()
            try {
                val bi = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val level = bi?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = bi?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
                val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
                val status = bi?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
                val voltageMv = bi?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
                val tempTenths = bi?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
                val health = bi?.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN) ?: 1
                val plugged = bi?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0

                val healthLabel = when (health) {
                    BatteryManager.BATTERY_HEALTH_GOOD -> "Saudável"
                    BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Superaquecida"
                    BatteryManager.BATTERY_HEALTH_DEAD -> "Desgastada"
                    BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Sobretensão"
                    BatteryManager.BATTERY_HEALTH_COLD -> "Fria"
                    else -> "Normal"
                }
                val plugLabel = when (plugged) {
                    BatteryManager.BATTERY_PLUGGED_AC -> "Tomada (AC)"
                    BatteryManager.BATTERY_PLUGGED_USB -> "USB (PC)"
                    BatteryManager.BATTERY_PLUGGED_WIRELESS -> "Sem fio"
                    else -> "Na bateria"
                }

                var currentMa = 0
                try {
                    val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                    val raw = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
                    currentMa = if (abs(raw) > 10000) raw / 1000 else raw
                } catch (_: Exception) {}

                if (currentMa == 0) {
                    try {
                        val txt = File("/sys/class/power_supply/battery/current_now").readText().trim().toInt()
                        currentMa = if (abs(txt) > 10000) txt / 1000 else txt
                    } catch (_: Exception) {}
                }

                obj.put("level", pct)
                obj.put("charging", charging)
                obj.put("voltageMv", voltageMv)
                obj.put("tempC", tempTenths / 10.0)
                obj.put("healthLabel", healthLabel)
                obj.put("plugLabel", plugLabel)
                obj.put("currentMa", currentMa)
            } catch (_: Exception) {}
            return obj.toString()
        }

        @JavascriptInterface
        fun playAlertBeep() {
            try {
                val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 75)
                tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 260)
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun testVibrate() {
            try {
                @Suppress("DEPRECATION")
                val v = ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(VibrationEffect.createOneShot(300, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    v.vibrate(300)
                }
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun openDialCode(code: String) {
            try {
                val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(code))).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(intent)
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun clearMemory(): Int {
            return try {
                val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val pm = ctx.packageManager
                val normalIntent = Intent(Intent.ACTION_MAIN, null).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                }
                for (ri in pm.queryIntentActivities(normalIntent, 0)) {
                    val pkg = ri.activityInfo.packageName
                    if (pkg != ctx.packageName) {
                        try { am.killBackgroundProcesses(pkg) } catch (_: Exception) {}
                    }
                }
                System.gc()
                val mi = ActivityManager.MemoryInfo()
                am.getMemoryInfo(mi)
                (mi.availMem / (1024L * 1024L)).toInt()
            } catch (_: Exception) { -1 }
        }

        @JavascriptInterface
        fun saveBackupJson(json: String) {
            try {
                ctx.getSharedPreferences("tablet_os_v3_prefs", Context.MODE_PRIVATE)
                    .edit().putString("backup_json", json).apply()
                ctx.getExternalFilesDir(null)?.let { dir ->
                    File(dir, "TabletOS_Backup.json").writeText(json)
                }
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun loadBackupJson(): String {
            try {
                val prefVal = ctx.getSharedPreferences("tablet_os_v3_prefs", Context.MODE_PRIVATE)
                    .getString("backup_json", null)
                if (!prefVal.isNullOrEmpty()) return prefVal
                ctx.getExternalFilesDir(null)?.let { dir ->
                    val f = File(dir, "TabletOS_Backup.json")
                    if (f.exists()) return f.readText()
                }
            } catch (_: Exception) {}
            return ""
        }

        @JavascriptInterface
        fun openBluetoothSettings() {
            try { ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun openWifiSettings() {
            try { ctx.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun openAndroidSettings() {
            try { ctx.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun openHomeSettings() {
            try { ctx.startActivity(Intent(Settings.ACTION_HOME_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { openAndroidSettings() }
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
            } catch (_: Exception) { obj.put("battery", -1); obj.put("charging", false) }

            try {
                val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                @Suppress("DEPRECATION")
                val info = wm.connectionInfo
                obj.put("wifiSpeed", info?.linkSpeed ?: -1)
            } catch (_: Exception) { obj.put("wifiSpeed", -1) }

            try {
                val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val mi = ActivityManager.MemoryInfo()
                am.getMemoryInfo(mi)
                obj.put("ramFreeMb", (mi.availMem / (1024L * 1024L)).toInt())
            } catch (_: Exception) { obj.put("ramFreeMb", -1) }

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
            bmp.compress(Bitmap.CompressFormat.PNG, 85, baos)
            return "data:image/png;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        }
    }
}

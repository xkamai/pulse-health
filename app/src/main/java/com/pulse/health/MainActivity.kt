package com.pulse.health

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var webView: WebView
    private lateinit var sensorManager: SensorManager
    private var stepSensor: Sensor? = null

    private val locationReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != TrackingService.ACTION_LOCATION_UPDATE) return
            val lat = intent.getDoubleExtra("lat", 0.0)
            val lon = intent.getDoubleExtra("lon", 0.0)
            val speed = intent.getDoubleExtra("speed", 0.0)
            val acc = intent.getDoubleExtra("accuracy", 99.0)
            webView.post {
                webView.evaluateJavascript("window.onNativeLocationUpdate($lat, $lon, $speed, $acc);", null)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestRuntimePermissions()

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        webView.webViewClient = WebViewClient()
        webView.loadUrl("file:///android_asset/index.html")

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        stepSensor = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
    }

    private fun requestRuntimePermissions() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            perms.add(Manifest.permission.ACTIVITY_RECOGNITION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        ActivityCompat.requestPermissions(this, perms.toTypedArray(), 101)
    }

    override fun onResume() {
        super.onResume()
        stepSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
        val filter = IntentFilter(TrackingService.ACTION_LOCATION_UPDATE)
        ContextCompat.registerReceiver(this, locationReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onPause() {
        super.onPause()
        sensorManager.unregisterListener(this)
        try { unregisterReceiver(locationReceiver) } catch (_: Exception) {}
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type != Sensor.TYPE_STEP_COUNTER) return
        val totalSinceBoot = event.values[0].toInt()
        val prefs = getSharedPreferences("pulse_steps", MODE_PRIVATE)
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val savedDay = prefs.getString("day", "")
        var baseline = prefs.getInt("baseline", -1)

        if (savedDay != today || baseline < 0 || totalSinceBoot < baseline) {
            baseline = totalSinceBoot
            prefs.edit().putString("day", today).putInt("baseline", baseline).apply()
        }
        val todaySteps = (totalSinceBoot - baseline).coerceAtLeast(0)
        webView.post {
            webView.evaluateJavascript("window.onNativeStepUpdate($todaySteps);", null)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    inner class AndroidBridge {
        @JavascriptInterface
        fun vibrate(patternCsv: String) {
            val parts = patternCsv.split(",").mapNotNull { it.trim().toLongOrNull() }
            val timings = longArrayOf(0L) + if (parts.isNotEmpty()) parts.toLongArray() else longArrayOf(30L)
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createWaveform(timings, -1))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(timings, -1)
            }
        }

        @JavascriptInterface
        fun scheduleWaterReminder(enabled: Boolean, intervalMinutes: Int, userName: String) {
            val wm = WorkManager.getInstance(applicationContext)
            if (!enabled) {
                wm.cancelUniqueWork("pulse_water_reminder")
                return
            }
            val safeMin = intervalMinutes.coerceAtLeast(15).toLong()
            val data = Data.Builder().putString("userName", userName).build()
            val req = PeriodicWorkRequestBuilder<ReminderWorker>(safeMin, TimeUnit.MINUTES)
                .setInputData(data)
                .build()
            wm.enqueueUniquePeriodicWork(
                "pulse_water_reminder",
                ExistingPeriodicWorkPolicy.UPDATE,
                req
            )
        }

        @JavascriptInterface
        fun sendTestNotification(userName: String) {
            ReminderWorker.showHydrationNotification(applicationContext, userName)
        }

        @JavascriptInterface
        fun startGpsTracking(mode: String) {
            val intent = Intent(this@MainActivity, TrackingService::class.java).apply {
                putExtra("mode", mode)
            }
            ContextCompat.startForegroundService(this@MainActivity, intent)
        }

        @JavascriptInterface
        fun stopGpsTracking() {
            stopService(Intent(this@MainActivity, TrackingService::class.java))
        }
    }
}

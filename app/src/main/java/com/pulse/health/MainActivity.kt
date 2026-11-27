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
import android.speech.tts.TextToSpeech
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
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var webView: WebView
    private lateinit var sensorManager: SensorManager
    private var stepCounter: Sensor? = null
    private var tts: TextToSpeech? = null

    private val telemetryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != TrackingService.ACTION_TELEMETRY) return
            val json = intent.getStringExtra("json") ?: return
            val quoted = JSONObject.quote(json)
            webView.post {
                webView.evaluateJavascript("window.onNativeWorkoutTelemetry($quoted);", null)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestRuntimePermissions()

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) tts?.language = Locale.US
        }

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
        stepCounter = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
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
        ActivityCompat.requestPermissions(this, perms.toTypedArray(), 202)
    }

    override fun onResume() {
        super.onResume()
        stepCounter?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        val filter = IntentFilter(TrackingService.ACTION_TELEMETRY)
        ContextCompat.registerReceiver(this, telemetryReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onPause() {
        super.onPause()
        sensorManager.unregisterListener(this)
        try { unregisterReceiver(telemetryReceiver) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        tts?.shutdown()
        super.onDestroy()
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
        fun speak(text: String) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "ui_cue")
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
            wm.enqueueUniquePeriodicWork("pulse_water_reminder", ExistingPeriodicWorkPolicy.UPDATE, req)
        }

        @JavascriptInterface
        fun sendTestNotification(userName: String) {
            ReminderWorker.showHydrationNotification(applicationContext, userName)
        }

        @JavascriptInterface
        fun startWorkout(mode: String, voiceEnabled: Boolean) {
            val intent = Intent(this@MainActivity, TrackingService::class.java).apply {
                putExtra("mode", mode)
                putExtra("voice", voiceEnabled)
            }
            ContextCompat.startForegroundService(this@MainActivity, intent)
        }

        @JavascriptInterface
        fun togglePauseWorkout(paused: Boolean) {
            val intent = Intent(this@MainActivity, TrackingService::class.java).apply {
                action = TrackingService.ACTION_PAUSE
                putExtra("paused", paused)
            }
            startService(intent)
        }

        @JavascriptInterface
        fun stopWorkout() {
            val intent = Intent(this@MainActivity, TrackingService::class.java).apply {
                action = TrackingService.ACTION_STOP
            }
            startService(intent)
        }
    }
}

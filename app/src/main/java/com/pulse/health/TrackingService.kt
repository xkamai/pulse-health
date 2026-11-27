package com.pulse.health

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class TrackingService : Service(), SensorEventListener, TextToSpeech.OnInitListener {

    private lateinit var fusedClient: FusedLocationProviderClient
    private lateinit var sensorManager: SensorManager
    private lateinit var notificationManager: NotificationManager

    private var stepDetector: Sensor? = null
    private var pressureSensor: Sensor? = null
    private var linearAccelSensor: Sensor? = null
    private var locationCallback: LocationCallback? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private val handler = Handler(Looper.getMainLooper())
    private val kalman = KalmanFilter2D(qMetersPerSecond = 2.6f)

    private var mode = "walk"
    private var voiceEnabled = true
    private var manualPaused = false
    private var autoPaused = false
    private var activeSeconds = 0
    private var distKm = 0.0
    private var smoothedSpeedKmh = 0.0
    private var lastAccuracyM = 5.0

    private var lastLat: Double? = null
    private var lastLon: Double? = null
    private var lastFixTimeMs: Long = 0L

    private val coords = mutableListOf<Pair<Double, Double>>()
    private val recentDistWindow = ArrayDeque<Pair<Long, Double>>()
    private val stepTimestamps = ArrayDeque<Long>()
    private var sessionSteps = 0
    private var lastStepTimeMs: Long = 0L
    private var lastMotionTimeMs: Long = 0L

    private var lastAltitudeM: Double? = null
    private var elevGainM: Double = 0.0

    private var nextKmSplit = 1
    private var lastSplitSec = 0
    private val splits = mutableListOf<Pair<Int, String>>()

    private val tickRunnable = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val noRecentSteps = stepDetector != null && lastStepTimeMs > 0L && (now - lastStepTimeMs > 4500L)
            val noRecentAccel = linearAccelSensor != null && lastMotionTimeMs > 0L && (now - lastMotionTimeMs > 4500L)
            autoPaused = !manualPaused && activeSeconds > 5 && (noRecentSteps || noRecentAccel) && smoothedSpeedKmh < 2.2

            if (!manualPaused && !autoPaused) {
                activeSeconds += 1
            }
            updateLockscreenNotification()
            broadcastTelemetry()
            handler.postDelayed(this, 1000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        fusedClient = LocationServices.getFusedLocationProviderClient(this)
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        stepDetector = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
        pressureSensor = sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE)
        linearAccelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        tts = TextToSpeech(this, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.US
            ttsReady = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> {
                manualPaused = intent.getBooleanExtra("paused", !manualPaused)
                updateLockscreenNotification()
                broadcastTelemetry()
                return START_STICKY
            }
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }

        mode = intent?.getStringExtra("mode") ?: "walk"
        voiceEnabled = intent?.getBooleanExtra("voice", true) ?: true
        resetSession()
        ensureChannel()
        startForeground(NOTIF_ID, buildLiveNotification())
        registerSensors()
        startLocationUpdates()
        handler.removeCallbacks(tickRunnable)
        handler.postDelayed(tickRunnable, 1000L)
        return START_STICKY
    }

    private fun resetSession() {
        val now = System.currentTimeMillis()
        kalman.reset()
        manualPaused = false
        autoPaused = false
        activeSeconds = 0
        distKm = 0.0
        smoothedSpeedKmh = 0.0
        lastLat = null
        lastLon = null
        lastFixTimeMs = 0L
        coords.clear()
        recentDistWindow.clear()
        stepTimestamps.clear()
        sessionSteps = 0
        lastStepTimeMs = now
        lastMotionTimeMs = now
        lastAltitudeM = null
        elevGainM = 0.0
        nextKmSplit = 1
        lastSplitSec = 0
        splits.clear()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Active Workout Lockscreen Bar",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            notificationManager.createNotificationChannel(ch)
        }
    }

    private fun buildLiveNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPi = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val togglePauseIntent = Intent(this, TrackingService::class.java).apply {
            action = ACTION_PAUSE
            putExtra("paused", !manualPaused)
        }
        val pausePi = PendingIntent.getService(
            this, 1, togglePauseIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, TrackingService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this, 2, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val modeTitle = if (mode == "run") "RUN" else "WALK"
        val stateTag = when {
            manualPaused -> "PAUSED"
            autoPaused -> "AUTO-PAUSED"
            else -> String.format(Locale.US, "%.2f km", distKm)
        }
        val timeStr = String.format(Locale.US, "%02d:%02d", activeSeconds / 60, activeSeconds % 60)
        val paceStr = formatPace(distKm, activeSeconds)
        val spdStr = String.format(Locale.US, "%.1f km/h", if (manualPaused || autoPaused) 0.0 else smoothedSpeedKmh)
        val cad = computeCadenceSpm()
        val summaryLine = "$timeStr  •  $paceStr /km  •  $spdStr  •  $cad spm"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("$modeTitle  •  $stateTag")
            .setContentText(summaryLine)
            .setStyle(NotificationCompat.BigTextStyle().bigText("$summaryLine
Elev +${elevGainM.roundToInt()}m  •  GPS ±${lastAccuracyM.roundToInt()}m"))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_WORKOUT)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(0, if (manualPaused) "Resume" else "Pause", pausePi)
            .addAction(0, "Stop", stopPi)
            .build()
    }

    private fun updateLockscreenNotification() {
        notificationManager.notify(NOTIF_ID, buildLiveNotification())
    }

    private fun registerSensors() {
        stepDetector?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST) }
        pressureSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        linearAccelSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    private fun startLocationUpdates() {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) return

        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1000L)
            .setMinUpdateIntervalMillis(800L)
            .setMinUpdateDistanceMeters(1.5f)
            .build()

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val loc = result.lastLocation ?: return
                lastAccuracyM = loc.accuracy.toDouble()
                if (loc.accuracy > 18f || manualPaused) return

                val now = System.currentTimeMillis()
                val (sLat, sLon) = kalman.process(loc.latitude, loc.longitude, loc.accuracy, now)

                if (lastLat != null && lastLon != null && lastFixTimeMs > 0L) {
                    val dtSec = ((now - lastFixTimeMs).coerceAtLeast(100L)) / 1000.0
                    val deltaKm = haversineKm(lastLat!!, lastLon!!, sLat, sLon)
                    val impliedSpeedMs = (deltaKm * 1000.0) / dtSec
                    val maxSpeedMs = if (mode == "run") 12.0 else 4.8

                    if (!autoPaused && impliedSpeedMs <= maxSpeedMs && deltaKm >= 0.002) {
                        distKm += deltaKm
                        coords.add(Pair(sLat, sLon))
                        recentDistWindow.addLast(Pair(now, distKm))
                        while (recentDistWindow.isNotEmpty() && now - recentDistWindow.first().first > 10000L) {
                            recentDistWindow.removeFirst()
                        }
                        val rawKmh = if (loc.hasSpeed() && loc.speed > 0.3f) loc.speed * 3.6 else impliedSpeedMs * 3.6
                        // Exponential Moving Average speed smoothing
                        smoothedSpeedKmh = if (smoothedSpeedKmh < 0.2) rawKmh else (0.35 * rawKmh + 0.65 * smoothedSpeedKmh)
                        checkKmSplit()
                    }
                } else {
                    coords.add(Pair(sLat, sLon))
                }

                if (pressureSensor == null && loc.hasAltitude()) {
                    updateElevation(loc.altitude)
                }

                lastLat = sLat
                lastLon = sLon
                lastFixTimeMs = now
            }
        }
        fusedClient.requestLocationUpdates(req, locationCallback!!, Looper.getMainLooper())
    }

    private fun checkKmSplit() {
        if (distKm >= nextKmSplit.toDouble()) {
            val splitSec = (activeSeconds - lastSplitSec).coerceAtLeast(1)
            val paceStr = formatPace(1.0, splitSec)
            splits.add(Pair(nextKmSplit, paceStr))
            lastSplitSec = activeSeconds
            if (voiceEnabled && ttsReady) {
                tts?.speak("Kilometer $nextKmSplit complete. Pace $paceStr per kilometer.", TextToSpeech.QUEUE_FLUSH, null, "km_$nextKmSplit")
            }
            nextKmSplit += 1
        }
    }

    private fun updateElevation(altMeters: Double) {
        val prev = lastAltitudeM
        if (prev == null) { lastAltitudeM = altMeters; return }
        val diff = altMeters - prev
        if (diff >= 1.5) {
            elevGainM += diff
            lastAltitudeM = altMeters
        } else if (diff <= -1.5) {
            lastAltitudeM = altMeters
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null || manualPaused) return
        val now = System.currentTimeMillis()
        when (event.sensor.type) {
            Sensor.TYPE_STEP_DETECTOR -> {
                sessionSteps += 1
                lastStepTimeMs = now
                lastMotionTimeMs = now
                stepTimestamps.addLast(now)
                while (stepTimestamps.isNotEmpty() && now - stepTimestamps.first() > 15000L) {
                    stepTimestamps.removeFirst()
                }
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                val mag = sqrt(event.values[0] * event.values[0] + event.values[1] * event.values[1] + event.values[2] * event.values[2])
                if (mag > 0.75f) lastMotionTimeMs = now
            }
            Sensor.TYPE_PRESSURE -> {
                val alt = SensorManager.getAltitude(SensorManager.PRESSURE_STANDARD_ATMOSPHERE, event.values[0]).toDouble()
                updateElevation(alt)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun computeCadenceSpm(): Int {
        val now = System.currentTimeMillis()
        while (stepTimestamps.isNotEmpty() && now - stepTimestamps.first() > 15000L) {
            stepTimestamps.removeFirst()
        }
        if (stepTimestamps.size < 2) return 0
        val spanSec = ((now - stepTimestamps.first()).coerceAtLeast(3000L)) / 1000.0
        return ((stepTimestamps.size / spanSec) * 60.0).roundToInt()
    }

    private fun computeRollingPace(): String {
        if (recentDistWindow.size < 2) return formatPace(distKm, activeSeconds)
        val first = recentDistWindow.first()
        val last = recentDistWindow.last()
        val dKm = last.second - first.second
        val dSec = ((last.first - first.first) / 1000L).toInt()
        return formatPace(dKm, dSec)
    }

    private fun formatPace(km: Double, sec: Int): String {
        if (km < 0.015 || sec < 2) return "--:--"
        val minPerKm = (sec / 60.0) / km
        if (minPerKm > 30.0) return "--:--"
        val pm = floor(minPerKm).toInt()
        val ps = ((minPerKm - pm) * 60.0).roundToInt().coerceAtMost(59)
        return String.format(Locale.US, "%d:%02d", pm, ps)
    }

    private fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2) * sin(dLon / 2)
        return r * 2.0 * atan2(sqrt(a), sqrt(1.0 - a))
    }

    private fun broadcastTelemetry() {
        val coordsArr = JSONArray()
        for ((lt, ln) in coords) coordsArr.put(JSONArray().put(lt).put(ln))
        val splitsArr = JSONArray()
        for ((km, p) in splits) splitsArr.put(JSONObject().put("km", km).put("pace", p))

        val calibratedStride = if (sessionSteps > 200 && distKm > 0.15) {
            ((distKm * 100000.0) / sessionSteps).roundToInt().coerceIn(45, 110)
        } else null

        val payload = JSONObject()
            .put("mode", mode)
            .put("seconds", activeSeconds)
            .put("distKm", distKm)
            .put("speedKmh", if (autoPaused || manualPaused) 0.0 else smoothedSpeedKmh)
            .put("currPace", computeRollingPace())
            .put("cadence", computeCadenceSpm())
            .put("elevGain", elevGainM)
            .put("accuracy", lastAccuracyM)
            .put("autoPaused", autoPaused)
            .put("manualPaused", manualPaused)
            .put("coords", coordsArr)
            .put("splits", splitsArr)
        if (calibratedStride != null) payload.put("calibratedStrideCm", calibratedStride)

        val b = Intent(ACTION_TELEMETRY).apply {
            setPackage(packageName)
            putExtra("json", payload.toString())
        }
        sendBroadcast(b)
    }

    override fun onDestroy() {
        handler.removeCallbacks(tickRunnable)
        locationCallback?.let { fusedClient.removeLocationUpdates(it) }
        sensorManager.unregisterListener(this)
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "pulse_lockscreen_live"
        const val NOTIF_ID = 2002
        const val ACTION_TELEMETRY = "com.pulse.health.TELEMETRY_V2"
        const val ACTION_PAUSE = "com.pulse.health.PAUSE_V2"
        const val ACTION_STOP = "com.pulse.health.STOP_V2"
    }
}

package com.pulse.health

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority

class TrackingService : Service() {

    private lateinit var fusedClient: FusedLocationProviderClient
    private var locationCallback: LocationCallback? = null

    override fun onCreate() {
        super.onCreate()
        fusedClient = LocationServices.getFusedLocationProviderClient(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val mode = intent?.getStringExtra("mode") ?: "walk"
        startForegroundNotification(mode)
        startLocationUpdates()
        return START_STICKY
    }

    private fun startForegroundNotification(mode: String) {
        val channelId = "pulse_gps_tracking"
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(channelId, "GPS Workout Tracking", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val label = if (mode == "run") "Recording Run (GPS active)" else "Recording Walk (GPS active)"
        val notif = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("Pulse Health")
            .setContentText(label)
            .setOngoing(true)
            .build()
        startForeground(2001, notif)
    }

    private fun startLocationUpdates() {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) return

        val req = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 2000L)
            .setMinUpdateDistanceMeters(3f)
            .build()

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val loc = result.lastLocation ?: return
                val b = Intent(ACTION_LOCATION_UPDATE).apply {
                    setPackage(packageName)
                    putExtra("lat", loc.latitude)
                    putExtra("lon", loc.longitude)
                    putExtra("speed", loc.speed.toDouble())
                    putExtra("accuracy", loc.accuracy.toDouble())
                }
                sendBroadcast(b)
            }
        }
        fusedClient.requestLocationUpdates(req, locationCallback!!, Looper.getMainLooper())
    }

    override fun onDestroy() {
        locationCallback?.let { fusedClient.removeLocationUpdates(it) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_LOCATION_UPDATE = "com.pulse.health.LOCATION_UPDATE"
    }
}

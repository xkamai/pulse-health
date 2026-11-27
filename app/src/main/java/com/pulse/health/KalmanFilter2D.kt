package com.pulse.health

class KalmanFilter2D(private val qMetersPerSecond: Float = 2.6f) {
    private var timestampMs: Long = 0L
    var lat: Double = 0.0
        private set
    var lon: Double = 0.0
        private set
    private var variance: Float = -1f

    fun reset() {
        variance = -1f
        timestampMs = 0L
    }

    fun process(newLat: Double, newLon: Double, accuracyMeters: Float, nowMs: Long): Pair<Double, Double> {
        val acc = accuracyMeters.coerceAtLeast(1f)
        if (variance < 0f) {
            timestampMs = nowMs
            lat = newLat
            lon = newLon
            variance = acc * acc
        } else {
            val dtSec = ((nowMs - timestampMs).coerceAtLeast(0L)) / 1000f
            if (dtSec > 0f) {
                variance += dtSec * qMetersPerSecond * qMetersPerSecond
                timestampMs = nowMs
            }
            val k = variance / (variance + acc * acc)
            lat += k * (newLat - lat)
            lon += k * (newLon - lon)
            variance *= (1f - k)
        }
        return Pair(lat, lon)
    }
}

package red.elevated.ossfocus.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import red.elevated.ossfocus.log.FLog

/** Keeps the freshest fix while the camera is open, for geotagging. Plain LocationManager, no Play services. */
class LocationHelper(private val ctx: Context) {
    private val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
    private var best: Location? = null
    private var running = false
    private val listener = object : LocationListener {
        override fun onLocationChanged(loc: Location) = consider(loc)

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    fun granted() = ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun consider(loc: Location?) {
        loc ?: return
        val b = best
        if (b == null || loc.time > b.time + 60_000 || loc.accuracy <= b.accuracy) best = loc
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (running || !granted()) return
        running = true
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
            runCatching {
                if (lm.allProviders.contains(p)) {
                    consider(lm.getLastKnownLocation(p))
                    lm.requestLocationUpdates(p, 5000L, 5f, listener, Looper.getMainLooper())
                }
            }.onFailure { FLog.v("location", "provider $p: $it") }
        }
    }

    fun stop() {
        if (!running) return
        running = false
        runCatching { lm.removeUpdates(listener) }
    }

    /** Null when there is no fix younger than ten minutes. */
    fun current(): Location? = best?.takeIf { System.currentTimeMillis() - it.time < 600_000 }
}

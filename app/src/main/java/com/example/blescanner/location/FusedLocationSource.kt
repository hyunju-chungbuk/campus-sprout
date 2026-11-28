package com.example.blescanner.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority

class FusedLocationSource(private val context: Context) : LocationSource {
    private val client by lazy { LocationServices.getFusedLocationProviderClient(context) }
    private var callback: LocationCallback? = null

    @SuppressLint("MissingPermission")
    override fun start(
        onFixes: (List<LocationFix>) -> Unit,
        onFailure: (LocationFailure) -> Unit
    ) {
        stop()
        if (!hasPermission()) {
            onFailure(LocationFailure.PERMISSION)
            return
        }
        val manager = context.getSystemService(LocationManager::class.java)
        if (manager == null || !LocationManagerCompat.isLocationEnabled(manager)) {
            onFailure(LocationFailure.DISABLED)
            return
        }
        if (GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) !=
            ConnectionResult.SUCCESS
        ) {
            onFailure(LocationFailure.UNAVAILABLE)
            return
        }

        val updates = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                if (callback !== this) return
                if (!hasPermission()) {
                    stop()
                    onFailure(LocationFailure.PERMISSION)
                    return
                }
                val fixes = result.locations.mapNotNull { location ->
                    if (location.latitude !in -90.0..90.0 ||
                        location.longitude !in -180.0..180.0
                    ) return@mapNotNull null
                    LocationFix(
                        Coordinates(location.latitude, location.longitude),
                        location.accuracy.takeIf { location.hasAccuracy() },
                        location.elapsedRealtimeNanos
                    )
                }
                onFixes(fixes)
            }
        }
        callback = updates
        val priority = if (hasFinePermission()) Priority.PRIORITY_HIGH_ACCURACY
        else Priority.PRIORITY_BALANCED_POWER_ACCURACY
        val request = LocationRequest.Builder(priority, 2_000L)
            .setMaxUpdateAgeMillis(0)
            .build()
        try {
            client.requestLocationUpdates(request, updates, Looper.getMainLooper())
                .addOnSuccessListener {
                    if (callback !== updates) client.removeLocationUpdates(updates)
                }
                .addOnFailureListener { error ->
                    if (callback === updates) {
                        callback = null
                        onFailure(
                            if (error is SecurityException) LocationFailure.PERMISSION
                            else LocationFailure.UNAVAILABLE
                        )
                    }
                }
        } catch (_: SecurityException) {
            callback = null
            onFailure(LocationFailure.PERMISSION)
        }
    }

    override fun stop() {
        val updates = callback ?: return
        callback = null
        client.removeLocationUpdates(updates)
    }

    private fun hasPermission(): Boolean = hasFinePermission() ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED

    private fun hasFinePermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
}

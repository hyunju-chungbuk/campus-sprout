package com.example.blescanner.location

import android.Manifest
import android.annotation.SuppressLint
import android.os.Build

internal object CollectionPermissions {
    val location = listOf(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION
    )

    // Lint cannot infer the SDK guard from the injected API level used by JVM tests.
    @SuppressLint("InlinedApi")
    fun scan(apiLevel: Int): List<String> = buildList {
        if (apiLevel >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        // This app uses scan results to infer a visit and does not declare neverForLocation.
        add(Manifest.permission.ACCESS_FINE_LOCATION)
    }
}

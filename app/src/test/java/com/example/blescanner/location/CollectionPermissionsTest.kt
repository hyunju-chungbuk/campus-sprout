package com.example.blescanner.location

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Test

class CollectionPermissionsTest {
    @Test fun legacyDevicesRequireFineLocationForBle() {
        val expected = listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        for (api in 24..30) assertEquals(expected, CollectionPermissions.scan(api))
    }

    @Test fun modernDevicesRequireNearbyAndPreciseLocationPermissionsForPositionAwareBle() {
        val expected = listOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.ACCESS_FINE_LOCATION
        )
        for (api in 31..36) assertEquals(expected, CollectionPermissions.scan(api))
    }

    @Test fun locationPermissionRequestIncludesBothGranularities() {
        assertEquals(
            listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
            CollectionPermissions.location
        )
    }
}

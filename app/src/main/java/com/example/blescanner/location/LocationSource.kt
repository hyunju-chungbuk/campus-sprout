package com.example.blescanner.location

data class Coordinates(val latitude: Double, val longitude: Double) {
    init {
        require(latitude in -90.0..90.0 && longitude in -180.0..180.0)
    }
}

data class LocationFix(
    val coordinates: Coordinates,
    val accuracyMeters: Float?,
    val elapsedNanos: Long
)

enum class LocationFailure { PERMISSION, DISABLED, UNAVAILABLE }

interface LocationSource {
    fun start(onFixes: (List<LocationFix>) -> Unit, onFailure: (LocationFailure) -> Unit)
    fun stop()
}

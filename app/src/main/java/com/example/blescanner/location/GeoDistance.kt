package com.example.blescanner.location

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

object GeoDistance {
    private const val EARTH_RADIUS_METERS = 6_371_008.8

    fun meters(first: Coordinates, second: Coordinates): Double {
        val firstLatitude = Math.toRadians(first.latitude)
        val secondLatitude = Math.toRadians(second.latitude)
        val latitudeDelta = secondLatitude - firstLatitude
        val longitudeDelta = Math.toRadians(second.longitude - first.longitude)
        val latitudeTerm = sin(latitudeDelta / 2)
        val longitudeTerm = sin(longitudeDelta / 2)
        val square = latitudeTerm * latitudeTerm +
            cos(firstLatitude) * cos(secondLatitude) * longitudeTerm * longitudeTerm
        return 2 * EARTH_RADIUS_METERS * asin(sqrt(square.coerceIn(0.0, 1.0)))
    }
}

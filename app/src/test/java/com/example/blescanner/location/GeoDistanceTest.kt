package com.example.blescanner.location

import org.junit.Assert.*
import org.junit.Test

class GeoDistanceTest {
    @Test fun knownEquatorialDistanceAndSymmetry() {
        val origin = Coordinates(0.0, 0.0)
        val east = Coordinates(0.0, 1.0)
        assertEquals(0.0, GeoDistance.meters(origin, origin), 0.0)
        assertEquals(111_195.08, GeoDistance.meters(origin, east), 0.01)
        assertEquals(GeoDistance.meters(origin, east), GeoDistance.meters(east, origin), 1e-8)
    }

    @Test fun handlesAntimeridianAndAntipodes() {
        assertEquals(222_390.16,
            GeoDistance.meters(Coordinates(0.0, 179.0), Coordinates(0.0, -179.0)), 0.02)
        assertEquals(20_015_114.44,
            GeoDistance.meters(Coordinates(0.0, 0.0), Coordinates(0.0, 180.0)), 0.02)
    }

    @Test fun invalidCoordinatesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { Coordinates(Double.NaN, 0.0) }
        assertThrows(IllegalArgumentException::class.java) { Coordinates(0.0, 181.0) }
        assertThrows(IllegalArgumentException::class.java) { Coordinates(-91.0, 0.0) }
    }
}

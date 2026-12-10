package com.example.blescanner.location

import org.junit.Assert.assertEquals
import org.junit.Test

class AverageDistanceTest {
    @Test fun haversineMatchesKnownDistance() {
        // 평균 지구 반지름 6,371,008.8 m 에서 위도 0.001도 ≈ 111.195 m.
        val d = GeoDistance.meters(Coordinates(36.0, 127.0), Coordinates(36.001, 127.0))
        assertEquals(111.195, d, 0.01)
    }

    @Test fun averageIsSumOfTenPairsDividedByTen() {
        val points = mapOf(
            "sensor 01" to Coordinates(36.6280, 127.4560),
            "sensor 02" to Coordinates(36.6290, 127.4560),
            "sensor 03" to Coordinates(36.6280, 127.4575),
            "sensor 04" to Coordinates(36.6275, 127.4550),
            "sensor 05" to Coordinates(36.6295, 127.4580)
        )
        val list = points.values.toList()
        var sum = 0.0
        var pairs = 0
        for (i in list.indices) for (j in i + 1 until list.size) {
            sum += GeoDistance.meters(list[i], list[j]); pairs++
        }
        assertEquals(10, pairs)
        val selection = FiveSensorSelector.select(points) as FiveSensorResult.Selection
        assertEquals(sum, selection.distanceMeters, 1e-9)
        assertEquals(sum / 10, selection.averageDistanceMeters, 1e-9)
        assertEquals(selection.averageDistanceMeters, selection.assess().averageDistanceMeters, 1e-9)
    }

    @Test fun gradeBoundariesUseAverage() {
        // 합계 500 m / 1000 m 는 평균 정확히 50 m / 100 m (FR-16 경계).
        assertEquals(NutrientGrade.STANDARD, SensorDistanceAssessment.fromTotalDistance(499.99).grade)
        assertEquals(NutrientGrade.ADVANCED, SensorDistanceAssessment.fromTotalDistance(500.0).grade)
        assertEquals(NutrientGrade.ADVANCED, SensorDistanceAssessment.fromTotalDistance(999.99).grade)
        assertEquals(NutrientGrade.PREMIUM, SensorDistanceAssessment.fromTotalDistance(1000.0).grade)
    }
}

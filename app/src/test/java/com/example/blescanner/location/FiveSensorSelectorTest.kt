package com.example.blescanner.location

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class FiveSensorSelectorTest {
    @Test fun countsDistinctSensorsAndReturnsInsufficientResult() {
        val visits = List(4) { visit(it, 0.0, 0.0) } + visit(0, 1.0, 0.0, 2)
        assertEquals(FiveSensorResult.InsufficientSensors(4), FiveSensorSelector.select(visits))
        assertEquals(FiveSensorResult.InsufficientSensors(0), FiveSensorSelector.select(emptyList()))
    }

    @Test fun tiesAreDeterministicAcrossInputOrdering() {
        val visits = List(7) { visit(it, 0.0, 0.0) }
        val expected = FiveSensorResult.Selection(List(5) { "fixture-$it" }, 0.0)
        assertEquals(expected, FiveSensorSelector.select(visits.reversed()))
        assertEquals(expected, FiveSensorSelector.select(visits.take(5)))
    }

    @Test fun latestObservationIsUsedForRepeatedSensors() {
        val visits = List(5) { visit(it, 0.0, 0.0) }
        val latest = visit(0, 0.0, 1.0, 2)
        val result = FiveSensorSelector.select(listOf(latest) + visits) as FiveSensorResult.Selection
        assertEquals(4 * 111_195.08, result.distanceMeters, 0.04)
    }

    @Test fun matchesIndependentBitmaskEnumerationAcrossRandomInputs() {
        val random = Random(701)
        repeat(40) {
            val visits = List(random.nextInt(5, 11)) {
                visit(it, random.nextDouble(-0.01, 0.01), random.nextDouble(-0.01, 0.01))
            }
            val expected = bruteForce(visits)
            val actual = FiveSensorSelector.select(visits.shuffled(random)) as FiveSensorResult.Selection
            assertEquals(expected.sensorIds, actual.sensorIds)
            assertEquals(expected.distanceMeters, actual.distanceMeters, 1e-8)
        }
    }

    @Test fun blankIdDoesNotCountAsAnotherSensor() {
        val visits = List(4) { visit(it, 0.0, 0.0) }
        val unnamed = visits.first().copy(observation = SensorObservation(" ", 1))
        assertEquals(FiveSensorResult.InsufficientSensors(4), FiveSensorSelector.select(visits + unnamed))
    }

    @Test fun selectsFivePeripheralSensorsAmongFiftyCandidates() {
        val perimeter = List(5) {
            val angle = 2 * PI * it / 5
            visit(it, 0.001 * cos(angle), 0.001 * sin(angle))
        }
        val center = (5 until 50).map { visit(it, 0.0, 0.0) }
        val expected = bruteForce(perimeter)
        val actual = FiveSensorSelector.select((perimeter + center).reversed())
            as FiveSensorResult.Selection
        assertEquals(expected.sensorIds, actual.sensorIds)
        assertEquals(expected.distanceMeters, actual.distanceMeters, 1e-8)
    }

    private fun bruteForce(visits: List<SensorVisit>): FiveSensorResult.Selection {
        var best = FiveSensorResult.Selection(emptyList(), Double.NEGATIVE_INFINITY)
        for (mask in 0 until (1 shl visits.size)) {
            if (Integer.bitCount(mask) != 5) continue
            val chosen = visits.filterIndexed { index, _ -> mask and (1 shl index) != 0 }
            var score = 0.0
            for (i in chosen.indices) {
                for (j in i + 1 until chosen.size) {
                    score += GeoDistance.meters(chosen[i].location.coordinates, chosen[j].location.coordinates)
                }
            }
            if (score > best.distanceMeters) {
                best = FiveSensorResult.Selection(chosen.map { it.observation.sensorId }, score)
            }
        }
        return best
    }

    private fun visit(id: Int, lat: Double, lon: Double, time: Long = 1) =
        SensorVisit(
            SensorObservation("fixture-$id", time),
            LocationFix(Coordinates(lat, lon), 1f, time)
        )
}

package com.example.blescanner.location

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class FiveSensorSelectorTest {
    @Test fun returnsInsufficientResultForFewerThanFiveInstallations() {
        val coordinates = List(4) { installation(it, 0.0, 0.0) }.toMap()
        assertEquals(FiveSensorResult.InsufficientSensors(4), FiveSensorSelector.select(coordinates))
        assertEquals(FiveSensorResult.InsufficientSensors(0), FiveSensorSelector.select(emptyMap()))
    }

    @Test fun tiesAreDeterministicAcrossInputOrdering() {
        val installations = List(7) { installation(it, 0.0, 0.0) }
        val expected = FiveSensorResult.Selection(List(5) { "fixture-$it" }, 0.0)
        assertEquals(expected, FiveSensorSelector.select(installations.reversed().toMap()))
        assertEquals(expected, FiveSensorSelector.select(installations.take(5).toMap()))
    }

    @Test fun scoresMaximumPreviewAndExplicitSelectionConsistently() {
        val coordinates = List(6) { installation(it, 0.0, it * 0.001) }.toMap()
        val preview = FiveSensorSelector.select(coordinates) as FiveSensorResult.Selection
        val explicit = SensorDistanceAssessment.evaluateSelection(preview.sensorNames, coordinates)
            as SelectedDistanceResult.Scored
        assertEquals(explicit.assessment.totalDistanceMeters, preview.distanceMeters, 1e-8)
        assertEquals(explicit.assessment.grade, preview.assess().grade)
    }

    @Test fun matchesIndependentBitmaskEnumerationAcrossRandomInputs() {
        val random = Random(701)
        repeat(40) {
            val installations = List(random.nextInt(5, 11)) {
                installation(it, random.nextDouble(-0.01, 0.01), random.nextDouble(-0.01, 0.01))
            }
            val expected = bruteForce(installations)
            val actual = FiveSensorSelector.select(installations.shuffled(random).toMap())
                as FiveSensorResult.Selection
            assertEquals(expected.sensorNames, actual.sensorNames)
            assertEquals(expected.distanceMeters, actual.distanceMeters, 1e-8)
        }
    }

    @Test fun blankNameDoesNotCountAsAnotherSensor() {
        val installations = List(4) { installation(it, 0.0, 0.0) } +
            (" " to Coordinates(0.0, 0.0))
        assertEquals(FiveSensorResult.InsufficientSensors(4), FiveSensorSelector.select(installations.toMap()))
    }

    @Test fun selectsFivePeripheralSensorsAmongFiftyCandidates() {
        val perimeter = List(5) {
            val angle = 2 * PI * it / 5
            installation(it, 0.001 * cos(angle), 0.001 * sin(angle))
        }
        val center = (5 until 50).map { installation(it, 0.0, 0.0) }
        val expected = bruteForce(perimeter)
        val actual = FiveSensorSelector.select((perimeter + center).reversed().toMap())
            as FiveSensorResult.Selection
        assertEquals(expected.sensorNames, actual.sensorNames)
        assertEquals(expected.distanceMeters, actual.distanceMeters, 1e-8)
    }

    private fun bruteForce(installations: List<Pair<String, Coordinates>>): FiveSensorResult.Selection {
        var best = FiveSensorResult.Selection(emptyList(), Double.NEGATIVE_INFINITY)
        for (mask in 0 until (1 shl installations.size)) {
            if (Integer.bitCount(mask) != 5) continue
            val chosen = installations.filterIndexed { index, _ -> mask and (1 shl index) != 0 }
            var score = 0.0
            for (i in chosen.indices) {
                for (j in i + 1 until chosen.size) {
                    score += GeoDistance.meters(chosen[i].second, chosen[j].second)
                }
            }
            if (score > best.distanceMeters) {
                best = FiveSensorResult.Selection(chosen.map { it.first }, score)
            }
        }
        return best
    }

    private fun installation(id: Int, lat: Double, lon: Double) =
        "fixture-$id" to Coordinates(lat, lon)
}

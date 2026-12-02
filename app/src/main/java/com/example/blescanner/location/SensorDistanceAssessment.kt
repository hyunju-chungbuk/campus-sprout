package com.example.blescanner.location

enum class NutrientGrade(val growthPoints: Int) {
    STANDARD(10),
    ADVANCED(20),
    PREMIUM(30)
}

class SensorDistanceAssessment private constructor(
    val totalDistanceMeters: Double,
    val averageDistanceMeters: Double,
    val grade: NutrientGrade
) {
    companion object {
        internal const val SENSOR_COUNT = 5
        internal const val PAIR_COUNT = SENSOR_COUNT * (SENSOR_COUNT - 1) / 2

        internal fun fromTotalDistance(totalDistanceMeters: Double): SensorDistanceAssessment {
            require(totalDistanceMeters.isFinite() && totalDistanceMeters >= 0)
            val average = totalDistanceMeters / PAIR_COUNT
            val grade = when {
                average >= 100 -> NutrientGrade.PREMIUM
                average >= 50 -> NutrientGrade.ADVANCED
                else -> NutrientGrade.STANDARD
            }
            return SensorDistanceAssessment(totalDistanceMeters, average, grade)
        }

        fun evaluateSelection(
            officialNames: Collection<String>,
            coordinatesByName: Map<String, Coordinates>
        ): SelectedDistanceResult {
            val names = officialNames.filter { it.isNotBlank() }.distinct().sorted()
            if (names.size != SENSOR_COUNT) return SelectedDistanceResult.WrongSensorCount(names.size)
            val missing = names.filterNot { it in coordinatesByName }
            if (missing.isNotEmpty()) return SelectedDistanceResult.MissingCoordinates(missing)

            val coordinates = names.map(coordinatesByName::getValue)
            var total = 0.0
            for (i in coordinates.indices) {
                for (j in 0 until i) {
                    total += GeoDistance.meters(coordinates[i], coordinates[j])
                }
            }
            return SelectedDistanceResult.Scored(fromTotalDistance(total))
        }
    }
}

sealed interface SelectedDistanceResult {
    data class WrongSensorCount(val count: Int) : SelectedDistanceResult
    data class MissingCoordinates(val sensorNames: List<String>) : SelectedDistanceResult
    data class Scored(val assessment: SensorDistanceAssessment) : SelectedDistanceResult
}

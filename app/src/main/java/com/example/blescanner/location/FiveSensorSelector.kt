package com.example.blescanner.location

sealed interface FiveSensorResult {
    data class InsufficientSensors(val count: Int) : FiveSensorResult
    /** [distanceMeters] 는 설치 좌표 기준 10쌍 거리의 합. */
    data class Selection(val sensorNames: List<String>, val distanceMeters: Double) : FiveSensorResult {
        /** 평균 D (FR-15): 10쌍 Haversine 거리 합 / 10. */
        val averageDistanceMeters: Double
            get() = distanceMeters / SensorDistanceAssessment.PAIR_COUNT

        fun assess(): SensorDistanceAssessment =
            SensorDistanceAssessment.fromTotalDistance(distanceMeters)
    }
}

object FiveSensorSelector {
    private const val SELECTION_SIZE = SensorDistanceAssessment.SENSOR_COUNT

    fun select(coordinatesByName: Map<String, Coordinates>): FiveSensorResult {
        val candidates = coordinatesByName.toSortedMap().entries.filter { it.key.isNotBlank() }
        val count = candidates.size
        if (count < SELECTION_SIZE) return FiveSensorResult.InsufficientSensors(count)

        val distances = Array(count) { index ->
            DoubleArray(index) { previous ->
                GeoDistance.meters(
                    candidates[index].value,
                    candidates[previous].value
                )
            }
        }
        val selected = IntArray(SELECTION_SIZE)
        val best = IntArray(SELECTION_SIZE)
        var bestScore = Double.NEGATIVE_INFINITY

        fun search(depth: Int, start: Int, score: Double) {
            if (depth == SELECTION_SIZE) {
                // Sorted traversal makes the first equal-score combination deterministic.
                if (score > bestScore) {
                    bestScore = score
                    selected.copyInto(best)
                }
                return
            }
            for (index in start..count - (SELECTION_SIZE - depth)) {
                var nextScore = score
                for (previous in 0 until depth) nextScore += distances[index][selected[previous]]
                selected[depth] = index
                search(depth + 1, index + 1, nextScore)
            }
        }

        search(0, 0, 0.0)
        return FiveSensorResult.Selection(
            best.map { candidates[it].key },
            bestScore
        )
    }
}

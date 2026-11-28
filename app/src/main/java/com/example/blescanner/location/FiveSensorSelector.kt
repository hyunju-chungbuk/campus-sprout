package com.example.blescanner.location

sealed interface FiveSensorResult {
    data class InsufficientSensors(val count: Int) : FiveSensorResult
    data class Selection(val sensorIds: List<String>, val distanceMeters: Double) : FiveSensorResult
}

object FiveSensorSelector {
    private const val SELECTION_SIZE = 5

    fun select(visits: List<SensorVisit>): FiveSensorResult {
        // Use the latest matched observation for each sensor. Break duplicate-time ties
        // consistently even when a caller supplies records from another repository.
        val order = compareBy<SensorVisit> { it.observation.elapsedNanos }
            .thenBy { it.location.coordinates.latitude }
            .thenBy { it.location.coordinates.longitude }
        val latestBySensor = mutableMapOf<String, SensorVisit>()
        for (visit in visits) {
            val sensorId = visit.observation.sensorId
            if (sensorId.isBlank()) continue
            val previous = latestBySensor[sensorId]
            if (previous == null || order.compare(visit, previous) > 0) {
                latestBySensor[sensorId] = visit
            }
        }
        val candidates = latestBySensor.toSortedMap().values.toList()
        val count = candidates.size
        if (count < SELECTION_SIZE) return FiveSensorResult.InsufficientSensors(count)

        val distances = Array(count) { index ->
            DoubleArray(index) { previous ->
                GeoDistance.meters(
                    candidates[index].location.coordinates,
                    candidates[previous].location.coordinates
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
            best.map { candidates[it].observation.sensorId },
            bestScore
        )
    }
}

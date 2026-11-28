package com.example.blescanner.location

data class SensorObservation(val sensorId: String, val elapsedNanos: Long)

data class SensorVisit(val observation: SensorObservation, val location: LocationFix)

interface VisitRepository {
    fun record(visit: SensorVisit): Boolean
    fun snapshot(): List<SensorVisit>
}

class InMemoryVisitRepository : VisitRepository {
    private val visits = mutableMapOf<String, SensorVisit>()

    @Synchronized
    override fun record(visit: SensorVisit): Boolean {
        val observation = visit.observation
        val existing = visits[observation.sensorId]
        // Keep the latest matched observation per sensor for the distance preview.
        if (existing != null && observation.elapsedNanos <= existing.observation.elapsedNanos) {
            return false
        }
        visits[observation.sensorId] = visit
        return true
    }

    @Synchronized
    override fun snapshot(): List<SensorVisit> = visits.values.toList()
}

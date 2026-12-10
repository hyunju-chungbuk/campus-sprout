package com.example.blescanner.location

data class BleSensorIdentity(val name: String, val macAddress: String? = null)

data class SensorObservation(val sensor: BleSensorIdentity, val elapsedNanos: Long)

data class SensorVisit(val observation: SensorObservation, val location: LocationFix)

interface VisitRepository {
    fun record(visit: SensorVisit): Boolean
    fun snapshot(): List<SensorVisit>
}

class InMemoryVisitRepository : VisitRepository {
    private val visits = mutableMapOf<BleSensorIdentity, SensorVisit>()

    @Synchronized
    override fun record(visit: SensorVisit): Boolean {
        val observation = visit.observation
        val existing = visits[observation.sensor]
        // Keep the latest match per BLE identity until the official name can be resolved.
        if (existing != null && observation.elapsedNanos <= existing.observation.elapsedNanos) {
            return false
        }
        visits[observation.sensor] = visit
        return true
    }

    @Synchronized
    override fun snapshot(): List<SensorVisit> = visits.values.toList()
}

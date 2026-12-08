package com.example.blescanner.location

import org.junit.Assert.*
import org.junit.Test

class VisitRepositoryTest {
    @Test fun duplicateAndOlderEventsAreIgnoredButNewerVisitsCanReplace() {
        val repository = InMemoryVisitRepository()
        val first = visit(2)
        assertTrue(repository.record(first))
        assertFalse(repository.record(first))
        assertFalse(repository.record(visit(1)))
        val latest = visit(3)
        assertTrue(repository.record(latest))
        assertEquals(listOf(latest), repository.snapshot())
    }

    private fun visit(time: Long) =
        SensorVisit(SensorObservation(BleSensorIdentity("fixture"), time), LocationFix(Coordinates(0.0, 0.0), 1f, time))
}

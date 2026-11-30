package com.example.blescanner.location

import org.junit.Assert.*
import org.junit.Test

class VisitCoordinatorTest {
    private val source = FakeLocationSource()
    private val repository = InMemoryVisitRepository()
    private val statuses = mutableListOf<VisitStatus>()
    private var now = 100L
    private val coordinator = VisitCoordinator(
        source, repository, { now }, { statuses.add(it) }, MatchSettings(20f, 10L)
    )

    @Test fun observationBeforeFixAndRepeatVisits() {
        coordinator.start()
        observe("fixture-a")
        observe("fixture-a")
        assertTrue(repository.snapshot().isEmpty())
        now = 104
        source.emit(fix(104))
        assertEquals(VisitStatus.RECORDED, statuses.last())
        assertEquals(100L, repository.snapshot().single().observation.elapsedNanos)
        observe("fixture-a")
        observe("fixture-b")
        assertEquals(2, repository.snapshot().size)
        assertEquals(104L, repository.snapshot().first { it.observation.sensor.name == "fixture-a" }
            .observation.elapsedNanos)
    }

    @Test fun matchesByMeasurementTimeRatherThanCallbackOrder() {
        coordinator.start()
        now = 108
        source.emit(fix(108))
        source.emit(fix(102))
        coordinator.observe(SensorObservation(BleSensorIdentity("fixture-a"), 107))
        assertEquals(108L, repository.snapshot().single().location.elapsedNanos)
    }

    @Test fun unusableFixesAndExpiredCandidatesAreRejected() {
        coordinator.start()
        observe("fixture-a")
        now = 102
        source.emit(fix(102, null))
        source.emit(fix(102, 21f))
        source.emit(fix(102, Float.NaN))
        assertEquals(VisitStatus.LOW_ACCURACY, statuses.last())
        assertTrue(repository.snapshot().isEmpty())
        now = 113
        coordinator.tick()
        assertEquals(VisitStatus.NO_FIX, statuses.last())
        source.emit(fix(113))
        assertTrue(repository.snapshot().isEmpty())
    }

    @Test fun staleAndFutureFixesCannotBeUsed() {
        coordinator.start()
        now = 120
        observe("fixture-a")
        source.emit(fix(109))
        source.emit(fix(121))
        assertTrue(repository.snapshot().isEmpty())
        source.emit(fix(120, 20f))
        assertEquals(1, repository.snapshot().size)
    }

    @Test fun providerFailuresStopTheLocationSession() {
        val expected = mapOf(
            LocationFailure.PERMISSION to VisitStatus.PERMISSION,
            LocationFailure.DISABLED to VisitStatus.DISABLED,
            LocationFailure.UNAVAILABLE to VisitStatus.UNAVAILABLE
        )
        expected.forEach { (failure, status) ->
            coordinator.start()
            source.fail(failure)
            observe("fixture-a")
            assertEquals(status, statuses.last())
        }
        assertEquals(3, source.stopCount)
        assertTrue(repository.snapshot().isEmpty())
    }

    @Test fun lateCallbackFromStoppedSessionCannotRecordAfterRestart() {
        coordinator.start()
        val staleCallback = source.fixCallback
        coordinator.stop()
        now = 110
        coordinator.start()
        observe("fixture-a")
        staleCallback(listOf(fix(110)))
        assertTrue(repository.snapshot().isEmpty())
        source.emit(fix(110))
        assertEquals(1, repository.snapshot().size)
    }

    @Test fun recentRepeatedAdvertisementSurvivesWhenTheFirstExpires() {
        coordinator.start()
        observe("fixture-a")
        now = 109
        observe("fixture-a")
        coordinator.observe(SensorObservation(BleSensorIdentity("fixture-a"), 106))
        now = 115
        source.emit(fix(114))
        assertEquals(109L, repository.snapshot().single().observation.elapsedNanos)
    }

    @Test fun movingBetweenSensorsMatchesEachAgainstTheEntireLocationBatch() {
        coordinator.start()
        now = 102
        observe("fixture-a")
        now = 108
        observe("fixture-b")
        now = 109
        val first = fix(102)
        val second = fix(108).copy(coordinates = Coordinates(0.001, 0.001))
        source.emit(first, second)

        val visits = repository.snapshot().associateBy { it.observation.sensor.name }
        assertEquals(first, visits.getValue("fixture-a").location)
        assertEquals(second, visits.getValue("fixture-b").location)
    }

    @Test fun nearestUsableFixWinsWithinAnOversizedBatch() {
        coordinator.start()
        now = 101
        observe("fixture-a")
        now = 109
        val accurate = fix(102, 2f)
        source.emit(fix(101, 30f), fix(102, 10f), accurate, *Array(40) { fix(108) })
        assertEquals(accurate, repository.snapshot().single().location)
    }

    @Test fun delayedInaccurateFixDoesNotOverrideNewerUsableStatus() {
        coordinator.start()
        now = 108
        source.emit(fix(108))
        observe("fixture-a")
        source.emit(fix(101, 100f))
        assertEquals(VisitStatus.RECORDED, statuses.last())
    }

    @Test fun emptyDeliveryAndOldSessionObservationsDoNotCreateVisits() {
        coordinator.start()
        coordinator.stop()
        now = 110
        coordinator.start()
        coordinator.observe(SensorObservation(BleSensorIdentity("fixture-a"), 109))
        source.emit()
        now = 121
        assertTrue(coordinator.tick())
        assertEquals(VisitStatus.NO_FIX, statuses.last())
        source.emit(fix(121))
        assertTrue(repository.snapshot().isEmpty())
    }

    @Test fun exactFreshnessBoundaryStillAllowsAMatch() {
        coordinator.start()
        observe("fixture-a")
        now = 110
        source.emit(fix(110))
        assertEquals(1, repository.snapshot().size)
    }

    private fun observe(id: String) = coordinator.observe(SensorObservation(BleSensorIdentity(id), now))

    private fun fix(time: Long, accuracy: Float? = 5f) =
        LocationFix(Coordinates(0.0, 0.0), accuracy, time)

    private class FakeLocationSource : LocationSource {
        lateinit var fixCallback: (List<LocationFix>) -> Unit
        private lateinit var failureCallback: (LocationFailure) -> Unit
        var stopCount = 0
            private set

        override fun start(
            onFixes: (List<LocationFix>) -> Unit,
            onFailure: (LocationFailure) -> Unit
        ) {
            fixCallback = onFixes
            failureCallback = onFailure
        }

        override fun stop() { stopCount++ }
        fun emit(vararg fixes: LocationFix) = fixCallback(fixes.toList())
        fun fail(failure: LocationFailure) = failureCallback(failure)
    }
}

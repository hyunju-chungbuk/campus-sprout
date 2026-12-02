package com.example.blescanner.collection

import com.example.blescanner.data.api.ApiResult
import com.example.blescanner.data.api.CampusApi
import com.example.blescanner.data.api.MissionSnapshot
import com.example.blescanner.data.api.SensorInfo
import com.example.blescanner.location.Coordinates
import com.example.blescanner.location.GeoDistance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MissionTrackerTest {
    private val sensors = listOf(
        sensor("sensor 01", 36.6280, 127.4560),
        sensor("sensor 02", 36.6290, 127.4560),
        sensor("sensor 03", 36.6280, 127.4575),
        sensor("sensor 04", 36.6275, 127.4550),
        sensor("sensor 05", 36.6295, 127.4580),
        sensor("sensor 06", 36.6285, 127.4565),
        SensorInfo("sensor 07", null, null, true),
        sensor("sensor 08", 36.6300, 127.4600, enabled = false)
    )

    @Test fun waitsUntilFiveCandidates() {
        val tracker = MissionTracker()
        assertFalse(tracker.shouldPrepare(4))
        assertTrue(tracker.shouldPrepare(5))
        val plan = tracker.plan(mission("sensor 01", "sensor 02", "sensor 03", "sensor 04"), sensors)
        assertEquals(CompletionPlan.Wait(4), plan)
    }

    @Test fun exactlyFiveCandidatesSubmitsThoseFiveWithAverageOfTenPairs() {
        val ids = listOf("sensor 01", "sensor 02", "sensor 03", "sensor 04", "sensor 05")
        val plan = MissionTracker().plan(mission(*ids.toTypedArray()), sensors) as CompletionPlan.Submit
        assertEquals(ids, plan.completion.sensorIds)
        assertEquals(expectedAverage(ids), plan.completion.averageDistanceMeters, 1e-9)
    }

    @Test fun moreThanFiveEligibleChoosesMaximumCombination() {
        // sensor 06 은 가운데에 있으므로 최대 조합에서 빠진다.
        val ids = listOf("sensor 06", "sensor 01", "sensor 02", "sensor 03", "sensor 04", "sensor 05")
        val plan = MissionTracker().plan(mission(*ids.toTypedArray()), sensors) as CompletionPlan.Submit
        assertEquals(listOf("sensor 01", "sensor 02", "sensor 03", "sensor 04", "sensor 05"),
            plan.completion.sensorIds)
    }

    @Test fun sensorsWithoutCoordinatesOrDisabledAreExcluded() {
        val ids = arrayOf("sensor 01", "sensor 02", "sensor 03", "sensor 04", "sensor 07", "sensor 08")
        assertEquals(CompletionPlan.Wait(4), MissionTracker().plan(mission(*ids), sensors))
        assertEquals(setOf("sensor 01", "sensor 02"),
            MissionTracker.eligibleCoordinates(listOf("sensor 01", "sensor 02", "sensor 07", "unknown"), sensors).keys)
    }

    @Test fun duplicateCandidateIdsCountOnce() {
        val ids = arrayOf("sensor 01", "sensor 01", "sensor 02", "sensor 03", "sensor 04")
        assertEquals(CompletionPlan.Wait(4), MissionTracker().plan(mission(*ids), sensors))
    }

    @Test fun completedMissionIsNeverSubmittedAgain() {
        val tracker = MissionTracker()
        val done = MissionSnapshot("m1", listOf("sensor 01"), 5, 5, "completed")
        assertEquals(CompletionPlan.AlreadyCompleted, tracker.plan(done, sensors))
        assertTrue(tracker.isCompleted)
        assertFalse(tracker.shouldPrepare(5))
    }

    @Test fun submittedCompletionBlocksSecondUntilRejectedOrReset() {
        val tracker = MissionTracker()
        tracker.markSubmitted(MissionCompletion(listOf("a"), 1.0))
        assertFalse(tracker.shouldPrepare(6))
        tracker.markRejected()
        assertTrue(tracker.shouldPrepare(6))
        tracker.markSubmitted(MissionCompletion(listOf("a"), 1.0))
        tracker.markCompleted()
        assertFalse(tracker.shouldPrepare(6))
        tracker.reset()
        assertTrue(tracker.shouldPrepare(5))
    }

    @Test fun plannerUsesApi05CandidatesAndApi01Coordinates() {
        val api = FakeApi(
            ApiResult.Success(mission("sensor 01", "sensor 02", "sensor 03", "sensor 04", "sensor 05")),
            ApiResult.Success(sensors)
        )
        val outcome = MissionCompletionPlanner(api, MissionTracker()).prepare()
        val plan = (outcome as MissionCompletionPlanner.Outcome.Planned).plan as CompletionPlan.Submit
        assertEquals(5, plan.completion.sensorIds.size)
        assertEquals(1, api.missionCalls)
        assertEquals(1, api.sensorCalls)
    }

    @Test fun plannerSkipsSensorLookupForCompletedMissionAndReportsFailures() {
        val done = FakeApi(ApiResult.Success(MissionSnapshot("m1", emptyList(), 5, 5, "completed")),
            ApiResult.Success(sensors))
        assertEquals(MissionCompletionPlanner.Outcome.Planned(CompletionPlan.AlreadyCompleted),
            MissionCompletionPlanner(done, MissionTracker()).prepare())
        assertEquals(0, done.sensorCalls)

        val down = FakeApi(ApiResult.HttpError(503, "down"), ApiResult.Success(sensors))
        assertEquals(MissionCompletionPlanner.Outcome.Failed(ApiResult.HttpError(503, "down")),
            MissionCompletionPlanner(down, MissionTracker()).prepare())
    }

    private class FakeApi(
        val mission: ApiResult<MissionSnapshot>,
        val sensors: ApiResult<List<SensorInfo>>
    ) : CampusApi {
        var missionCalls = 0
        var sensorCalls = 0
        override fun fetchCurrentMission() = mission.also { missionCalls++ }
        override fun fetchSensors() = sensors.also { sensorCalls++ }
    }

    private fun expectedAverage(ids: List<String>): Double {
        val byId = sensors.associateBy { it.sensorId }
        val points = ids.map { Coordinates(byId.getValue(it).lat!!, byId.getValue(it).lon!!) }
        var sum = 0.0
        for (i in points.indices) for (j in i + 1 until points.size) sum += GeoDistance.meters(points[i], points[j])
        return sum / 10
    }

    private fun mission(vararg ids: String) =
        MissionSnapshot("m1", ids.toList(), ids.size, 5, "collecting")

    private fun sensor(id: String, lat: Double, lon: Double, enabled: Boolean = true) =
        SensorInfo(id, lat, lon, enabled)
}

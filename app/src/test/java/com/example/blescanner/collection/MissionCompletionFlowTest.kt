package com.example.blescanner.collection

import com.example.blescanner.bridge.JsSink
import com.example.blescanner.data.api.ApiResult
import com.example.blescanner.data.api.CampusApi
import com.example.blescanner.data.api.MissionSnapshot
import com.example.blescanner.data.api.SensorInfo
import com.example.blescanner.location.Coordinates
import com.example.blescanner.location.GeoDistance
import com.example.blescanner.location.InMemoryVisitRepository
import com.example.blescanner.location.LocationFailure
import com.example.blescanner.location.LocationFix
import com.example.blescanner.location.LocationSource
import com.example.blescanner.location.SensorObservation
import com.example.blescanner.location.VisitCoordinator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 미션 완료 흐름 (B안): 수집 중에는 완료 요청을 보내지 않고, 수집 종료 시
 * API-05 + API-01 → 최대 평균 거리 5개 → 완료 요청 → 승인.
 */
class MissionCompletionFlowTest {
    private val sensors = listOf(
        SensorInfo("sensor 01", 36.6280, 127.4560, true),
        SensorInfo("sensor 02", 36.6290, 127.4560, true),
        SensorInfo("sensor 03", 36.6280, 127.4575, true),
        SensorInfo("sensor 04", 36.6275, 127.4550, true),
        SensorInfo("sensor 05", 36.6295, 127.4580, true),
        SensorInfo("sensor 06", 36.6285, 127.4565, true), // 가운데
        SensorInfo("sensor 10", 36.6281, 127.4561, true), // sensor 01 바로 옆
        SensorInfo("sensor 09", null, null, true) // 설치 좌표 없음 → 제외
    )
    private val five = listOf("sensor 01", "sensor 02", "sensor 03", "sensor 04", "sensor 05")
    private val seven = listOf("sensor 06", "sensor 10", "sensor 01", "sensor 02", "sensor 03", "sensor 04", "sensor 05")
    private val api = FakeApi()
    private val sender = FakeSender()
    private val flow = MissionCompletionFlow(api, sender)

    @Test fun sevenCandidatesOnStopSubmitMaximumCombination() {
        api.candidates = seven + "sensor 09"
        assertEquals(MissionOutcome.Completed, flow.finish())

        val completion = sender.sent.single()
        val (bestIds, bestAverage) = bruteForceMaximum(seven)
        assertEquals(bestIds.toSet(), completion.sensorIds.toSet())
        assertEquals(bestAverage, completion.averageDistanceMeters, 1e-9)
        assertEquals(expectedAverage(completion.sensorIds), completion.averageDistanceMeters, 1e-9)
        assertFalse("가운데 센서는 최대 조합에서 빠진다", "sensor 06" in completion.sensorIds)
        assertFalse(completion.sensorIds == seven.take(5)) // 처음 5개가 아니라 최대 조합
        // 승인 후에는 다시 제출하지 않는다.
        assertEquals(MissionOutcome.AlreadyCompleted, flow.finish())
        assertEquals(1, sender.sent.size)
    }

    @Test fun fourCandidatesOnStopSendNoCompletion() {
        api.candidates = five.take(4) + "sensor 09" // 좌표 없는 후보는 세지 않는다
        assertEquals(MissionOutcome.NotEnough(4, 5), flow.finish())
        assertTrue(sender.sent.isEmpty())
        assertFalse(flow.hasPending)
    }

    @Test fun exactlyFiveCandidatesSubmitThoseFiveWithAverageOfTenPairs() {
        api.candidates = five
        assertEquals(MissionOutcome.Completed, flow.finish())
        val completion = sender.sent.single()
        assertEquals(five, completion.sensorIds)
        assertEquals(expectedAverage(five), completion.averageDistanceMeters, 1e-9)
    }

    @Test fun networkFailureRetriesSameCompletion() {
        api.candidates = five
        sender.results += CompletionResult.RETRY_LATER
        assertEquals(MissionOutcome.RetryLater, flow.finish())
        assertTrue(flow.hasPending)

        assertEquals(MissionOutcome.Completed, flow.retryPending())
        assertEquals(2, sender.sent.size)
        assertEquals(sender.sent[0], sender.sent[1]) // 같은 completion → 백엔드가 같은 batchId 사용
        assertEquals(1, api.missionCalls) // 재전송 때 다시 조회하지 않는다
    }

    @Test fun rejectedCompletionIsNotResentButPreparedAgainNextStop() {
        api.candidates = five
        sender.results += CompletionResult.REJECTED
        assertEquals(MissionOutcome.Rejected, flow.finish())
        assertEquals(MissionOutcome.Waiting, flow.retryPending())
        assertEquals(1, sender.sent.size)

        assertEquals(MissionOutcome.Completed, flow.finish()) // 다음 수집 종료
        assertEquals(2, api.missionCalls)
    }

    @Test fun lookupFailureAndAlreadyCompletedMission() {
        api.mission = ApiResult.NetworkError(java.io.IOException("offline"))
        assertTrue(flow.finish() is MissionOutcome.LookupFailed)

        api.mission = ApiResult.Success(MissionSnapshot("m1", five, 5, 5, "completed"))
        assertEquals(MissionOutcome.AlreadyCompleted, flow.finish())
        assertTrue(sender.sent.isEmpty())

        flow.reset() // 새 세션
        api.mission = null
        api.candidates = five
        assertEquals(MissionOutcome.Completed, flow.finish())
    }

    /**
     * 가짜 백엔드로 전체 흐름 확인: 수집 중 후보가 5개가 되어도 완료 요청은 없고 진행 상황만 알린다.
     * 정지하면 완료 요청 → 서버 승인 → window.onMissionCompleted() + "미션 완료!".
     */
    @Test fun completionIsSentOnlyAfterStop() {
        api.candidates = five
        val (controller, backend, scripts) = startController()

        for (count in 1..5) backend.onBatchResponse(count)
        assertTrue(sender.sent.isEmpty())
        assertTrue(scripts.none { "onMissionCompleted" in it })
        assertTrue(scripts.last().contains("setNotice(\"후보 센서 5개 · 종료 후 5개 검증\")"))

        val beforeStop = scripts.size
        controller.stop()
        assertEquals(1, scripts.count { it == "if (typeof window.onMissionCompleted === 'function') window.onMissionCompleted();" })
        assertTrue(scripts.drop(beforeStop).any { it.contains("setNotice(\"미션 완료!\")") })
        assertEquals(five, sender.sent.single().sensorIds)
    }

    @Test fun stopWithFourCandidatesShowsProgressNotice() {
        api.candidates = five.take(4)
        val (controller, _, scripts) = startController()
        val beforeStop = scripts.size
        controller.stop()
        assertTrue(sender.sent.isEmpty())
        assertTrue(scripts.none { "onMissionCompleted" in it })
        assertTrue(scripts.drop(beforeStop).any { it.contains("setNotice(\"센서 4/5개 수집됨\")") })
    }

    private fun startController(): Triple<CollectionController, FakeBackend, MutableList<String>> {
        val scripts = mutableListOf<String>()
        val backend = FakeBackend(flow)
        var controller: CollectionController? = null
        val visits = VisitCoordinator(NoLocation, InMemoryVisitRepository(), { 0L }, { controller?.onVisitStatus(it) })
        controller = CollectionController(NoScanner(), visits, NoScheduler, backend)
        controller.js = JsSink { scripts += it }
        controller.start()
        return Triple(controller, backend, scripts)
    }

    /** feature/ble 의 실제 백엔드와 같은 방식으로 흐름을 쓰는 가짜 백엔드. */
    private class FakeBackend(private val flow: MissionCompletionFlow) : CollectionBackend {
        private var listener: CollectionBackend.Listener? = null
        override fun start(listener: CollectionBackend.Listener) {
            this.listener = listener
            flow.reset()
        }
        override fun stop() {
            when (val outcome = flow.finish()) {
                MissionOutcome.Completed -> listener?.onMissionCompleted()
                is MissionOutcome.NotEnough -> listener?.onMissionProgress(outcome.collected, outcome.goal)
                else -> Unit
            }
        }
        override fun record(reading: com.example.blescanner.SensorReading) {}
        /** API-03 측정값 응답: 후보 수만 알린다. */
        fun onBatchResponse(distinctCount: Int) {
            listener?.onMissionProgress(distinctCount, MissionTracker.GOAL)
        }
    }

    private inner class FakeApi : CampusApi {
        var candidates: List<String> = emptyList()
        var mission: ApiResult<MissionSnapshot>? = null
        var missionCalls = 0
        override fun fetchCurrentMission(): ApiResult<MissionSnapshot> {
            missionCalls++
            return mission ?: ApiResult.Success(MissionSnapshot("m1", candidates, candidates.size, 5, "collecting"))
        }
        override fun fetchSensors(): ApiResult<List<SensorInfo>> = ApiResult.Success(sensors)
    }

    private class FakeSender : CompletionSender {
        val sent = mutableListOf<MissionCompletion>()
        val results = ArrayDeque<CompletionResult>()
        override fun send(completion: MissionCompletion): CompletionResult {
            sent += completion
            return results.removeFirstOrNull() ?: CompletionResult.ACCEPTED
        }
    }

    private class NoScanner : SensorScanner {
        override var onObservation: ((SensorObservation) -> Unit)? = null
        override var onReading: ((com.example.blescanner.SensorReading) -> Unit)? = null
        override var onScanFailed: (() -> Unit)? = null
        override var isScanning = false
        override fun startScan(): Boolean { isScanning = true; return true }
        override fun stopScan() { isScanning = false }
    }

    private object NoLocation : LocationSource {
        override fun start(onFixes: (List<LocationFix>) -> Unit, onFailure: (LocationFailure) -> Unit) {}
        override fun stop() {}
    }

    private object NoScheduler : Scheduler {
        override fun postDelayed(delayMillis: Long, task: Runnable) {}
        override fun cancel(task: Runnable) {}
    }

    /** FiveSensorSelector 와 독립적으로, 후보 중 5개 조합을 모두 따져 최대 평균 거리를 구한다. */
    private fun bruteForceMaximum(candidates: List<String>): Pair<List<String>, Double> {
        var best: Pair<List<String>, Double> = emptyList<String>() to -1.0
        fun choose(start: Int, picked: List<String>) {
            if (picked.size == 5) {
                val average = expectedAverage(picked)
                if (average > best.second) best = picked to average
                return
            }
            for (i in start until candidates.size) choose(i + 1, picked + candidates[i])
        }
        choose(0, emptyList())
        return best
    }

    private fun expectedAverage(ids: List<String>): Double {
        val byId = sensors.associateBy { it.sensorId }
        val points = ids.map { Coordinates(byId.getValue(it).lat!!, byId.getValue(it).lon!!) }
        var sum = 0.0
        for (i in points.indices) for (j in i + 1 until points.size) sum += GeoDistance.meters(points[i], points[j])
        return sum / 10
    }
}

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
import org.junit.Assert.assertTrue
import org.junit.Test

/** 미션 완료 흐름: distinctCount ≥ 5 → API-05 + API-01 → 최대 평균 거리 5개 → 완료 요청 → 승인. */
class MissionCompletionFlowTest {
    private val sensors = listOf(
        SensorInfo("sensor 01", 36.6280, 127.4560, true),
        SensorInfo("sensor 02", 36.6290, 127.4560, true),
        SensorInfo("sensor 03", 36.6280, 127.4575, true),
        SensorInfo("sensor 04", 36.6275, 127.4550, true),
        SensorInfo("sensor 05", 36.6295, 127.4580, true),
        SensorInfo("sensor 09", null, null, true) // 설치 좌표 없음 → 제외
    )
    private val five = listOf("sensor 01", "sensor 02", "sensor 03", "sensor 04", "sensor 05")
    private val api = FakeApi()
    private val sender = FakeSender()
    private val flow = MissionCompletionFlow(api, sender)

    @Test fun waitsBelowFiveWithoutCallingServer() {
        assertEquals(MissionOutcome.Waiting, flow.onDistinctCount(4))
        assertEquals(0, api.missionCalls)
        assertTrue(sender.sent.isEmpty())
    }

    @Test fun fiveCandidatesSubmitCompletionWithAverageOfTenPairs() {
        api.candidates = five + "sensor 09"
        assertEquals(MissionOutcome.Completed, flow.onDistinctCount(5))

        val completion = sender.sent.single()
        assertEquals(five, completion.sensorIds)
        assertEquals(expectedAverage(five), completion.averageDistanceMeters, 1e-9)
        // 승인 후에는 다시 제출하지 않는다.
        assertEquals(MissionOutcome.AlreadyCompleted, flow.onDistinctCount(5))
        assertEquals(1, sender.sent.size)
    }

    @Test fun networkFailureRetriesSameCompletionLater() {
        api.candidates = five
        sender.results += CompletionResult.RETRY_LATER
        assertEquals(MissionOutcome.RetryLater, flow.onDistinctCount(5))
        assertTrue(flow.hasPending)

        assertEquals(MissionOutcome.Completed, flow.retryPending())
        assertEquals(2, sender.sent.size)
        assertEquals(sender.sent[0], sender.sent[1]) // 같은 completion → 백엔드가 같은 batchId 사용
        assertEquals(1, api.missionCalls) // 재전송 때 다시 조회하지 않는다
    }

    @Test fun rejectedCompletionIsPreparedAgainFromNewData() {
        api.candidates = five
        sender.results += CompletionResult.REJECTED
        assertEquals(MissionOutcome.Rejected, flow.onDistinctCount(5))
        assertEquals(MissionOutcome.Completed, flow.onDistinctCount(5))
        assertEquals(2, api.missionCalls)
    }

    @Test fun lookupFailureAndAlreadyCompletedMission() {
        api.mission = ApiResult.NetworkError(java.io.IOException("offline"))
        assertEquals(MissionOutcome.LookupFailed, flow.onDistinctCount(5))

        api.mission = ApiResult.Success(MissionSnapshot("m1", five, 5, 5, "completed"))
        assertEquals(MissionOutcome.AlreadyCompleted, flow.onDistinctCount(5))
        assertTrue(sender.sent.isEmpty())

        flow.reset() // 새 세션
        api.mission = null
        api.candidates = five
        assertEquals(MissionOutcome.Completed, flow.onDistinctCount(5))
    }

    /** 가짜 백엔드로 전체 흐름 확인: 센서 5개 → 서버 승인 → window.onMissionCompleted() + "미션 완료!". */
    @Test fun fiveSensorsEndToEndCallsOnMissionCompleted() {
        api.candidates = five
        val scripts = mutableListOf<String>()
        val backend = FakeBackend(flow)
        var controller: CollectionController? = null
        val visits = VisitCoordinator(NoLocation, InMemoryVisitRepository(), { 0L }, { controller?.onVisitStatus(it) })
        controller = CollectionController(NoScanner(), visits, NoScheduler, backend)
        controller.js = JsSink { scripts += it }
        controller.start()

        // API-03 측정값 응답의 distinctCount 가 1→5 로 늘어난다.
        for (count in 1..4) backend.onBatchResponse(count)
        assertTrue(scripts.none { "onMissionCompleted" in it })
        backend.onBatchResponse(5)

        assertEquals(1, scripts.count { it == "if (typeof window.onMissionCompleted === 'function') window.onMissionCompleted();" })
        assertTrue(scripts.last().contains("setNotice(\"미션 완료!\")"))
        assertEquals(five, sender.sent.single().sensorIds)
    }

    /** feature/ble 의 실제 백엔드와 같은 방식으로 흐름을 쓰는 가짜 백엔드. */
    private class FakeBackend(private val flow: MissionCompletionFlow) : CollectionBackend {
        private var listener: CollectionBackend.Listener? = null
        override fun start(listener: CollectionBackend.Listener) {
            this.listener = listener
            flow.reset()
        }
        override fun stop() {}
        override fun record(reading: com.example.blescanner.SensorReading) {}
        fun onBatchResponse(distinctCount: Int) {
            if (flow.onDistinctCount(distinctCount) == MissionOutcome.Completed) listener?.onMissionCompleted()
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

    private fun expectedAverage(ids: List<String>): Double {
        val byId = sensors.associateBy { it.sensorId }
        val points = ids.map { Coordinates(byId.getValue(it).lat!!, byId.getValue(it).lon!!) }
        var sum = 0.0
        for (i in points.indices) for (j in i + 1 until points.size) sum += GeoDistance.meters(points[i], points[j])
        return sum / 10
    }
}

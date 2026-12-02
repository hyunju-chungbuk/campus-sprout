package com.example.blescanner.collection

import com.example.blescanner.SensorReading
import com.example.blescanner.data.KeyValueStore
import com.example.blescanner.data.api.ApiResult
import com.example.blescanner.data.api.BatchResponse
import com.example.blescanner.data.api.CampusApi
import com.example.blescanner.data.api.CollectionApi
import com.example.blescanner.data.api.MissionSnapshot
import com.example.blescanner.data.api.SensorInfo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** API-02~04 연동: 10초 배치, 재전송 멱등성(NFR-06), 409 세션 복구, 4xx/5xx 처리, 종료 flush. */
class ServerCollectionBackendTest {
    private val http = FakeHttp()
    private val store = MemoryStore()
    private val worker = ManualWorker()
    private val listener = RecordingListener()
    private var now = 1_764_000_000_000L // 2025-11-24T16:00:00Z
    private var nextId = 0
    private val campus = FakeCampus()
    private val backend = ServerCollectionBackend(
        api = http,
        campusApi = campus,
        sessionStore = store,
        worker = worker,
        main = { it.run() },
        clock = { now },
        newBatchId = { "b${++nextId}" }
    )

    @Test fun startOpensSessionAndStoresId() {
        backend.start(listener)
        assertEquals(1, campus.sensorCalls) // API-01 을 먼저 불러 서버에 센서를 등록한다
        assertEquals(listOf("start"), http.calls)
        assertEquals("cs1", store.getString("collection_session_id"))
        assertEquals(ServerCollectionBackend.BATCH_INTERVAL_MILLIS, worker.period)
    }

    @Test fun batchHoldsLatestValuePerSensorWithContractFields() {
        backend.start(listener)
        backend.record(reading("sensor 18", 24.0, 700, -70))
        now += 2_000
        backend.record(reading("sensor 18", 25.1, 710, -65))
        backend.record(reading("sensor 07", 23.0, 812, null))
        worker.tick()

        val body = JSONObject(http.batches.single().second)
        assertEquals(setOf("batchId", "measurements", "completion"), body.keys().asSequence().toSet())
        assertEquals("b1", body.getString("batchId"))
        assertTrue(body.isNull("completion"))
        val rows = body.getJSONArray("measurements")
        assertEquals(2, rows.length())
        val first = rows.getJSONObject(0)
        assertEquals(setOf("sensorId", "measuredAt", "temperatureC", "co2Ppm", "rssi"), first.keys().asSequence().toSet())
        assertEquals("sensor 18", first.getString("sensorId"))
        assertEquals("2025-11-24T16:00:02.000Z", first.getString("measuredAt"))
        assertEquals(25.1, first.getDouble("temperatureC"), 0.0)
        assertEquals(710, first.getInt("co2Ppm"))
        assertEquals(-65, first.getInt("rssi"))
        assertTrue(rows.getJSONObject(1).isNull("rssi"))

        worker.tick() // 새 측정값이 없으면 보내지 않는다
        assertEquals(1, http.batches.size)
    }

    @Test fun unregisteredAndDisabledSensorsAreLeftOut() {
        backend.start(listener)
        backend.record(reading("sensor 20", 25.0, 700, -60)) // 사용 불가
        backend.record(reading("sensor 30", 25.0, 700, -60)) // 서버에 없음
        worker.tick()
        assertTrue(http.batches.isEmpty()) // 보낼 것이 없으면 요청하지 않는다
        backend.record(reading("sensor 30", 25.0, 700, -60))
        backend.record(reading("sensor 07", 23.0, 812, null))
        worker.tick()
        val rows = JSONObject(http.batches.single().second).getJSONArray("measurements")
        assertEquals(1, rows.length())
        assertEquals("sensor 07", rows.getJSONObject(0).getString("sensorId"))
    }

    @Test fun networkErrorAndServerErrorResendSameBatchIdAndBody() {
        backend.start(listener)
        backend.record(reading("sensor 18", 25.1, 710, -65))
        http.batchResults += ApiResult.NetworkError(IOException("offline"))
        http.batchResults += ApiResult.HttpError(503, "저장 실패")
        worker.tick()
        assertEquals(1, listener.errors)
        backend.record(reading("sensor 07", 23.0, 812, null)) // 재전송 중 들어온 값은 다음 배치로
        worker.tick()
        worker.tick()
        worker.tick()

        assertEquals(4, http.batches.size)
        val (first, second, third) = http.batches
        assertEquals(first, second)
        assertEquals(first, third) // 세 번 모두 같은 batchId·같은 본문 → 서버가 한 번만 저장
        assertEquals("b1", JSONObject(first.second).getString("batchId"))
        assertEquals(1, listener.errors) // 같은 오류가 이어지면 한 번만 알린다
        assertEquals(1, listener.recovered)
        val next = JSONObject(http.batches[3].second)
        assertEquals("b2", next.getString("batchId"))
        assertEquals("sensor 07", next.getJSONArray("measurements").getJSONObject(0).getString("sensorId"))
    }

    @Test fun clientErrorDropsBatchAndReportsServerError() {
        backend.start(listener)
        backend.record(reading("sensor 18", 25.1, 710, -65))
        http.batchResults += ApiResult.HttpError(422, "유효한 측정값이 없습니다.")
        worker.tick()
        assertEquals(1, listener.errors)
        worker.tick() // 버린 배치는 다시 보내지 않는다
        assertEquals(1, http.batches.size)

        backend.record(reading("sensor 18", 25.2, 711, -65))
        worker.tick()
        assertEquals("b2", JSONObject(http.batches.last().second).getString("batchId"))
        assertEquals(1, listener.recovered)
    }

    @Test fun closedSessionOnServerIsReopened() {
        backend.start(listener)
        backend.record(reading("sensor 18", 25.1, 710, -65))
        http.batchResults += ApiResult.HttpError(409, "종료된 세션입니다.")
        worker.tick()
        worker.tick()
        assertEquals(listOf("start", "batch:cs1", "start"), http.calls)
    }

    @Test fun conflictClosesStoredSessionAndStartsAgain() {
        store.putString("collection_session_id", "old")
        http.startResults += ApiResult.HttpError(409, "이미 수집 중인 세션이 있습니다.")
        backend.start(listener)
        assertEquals(listOf("start", "close:old", "start"), http.calls)
        assertEquals("cs1", store.getString("collection_session_id"))
        assertEquals(0, listener.startFailures)
    }

    @Test fun conflictWithAlreadyClosedStoredSessionStillStarts() {
        store.putString("collection_session_id", "old")
        http.startResults += ApiResult.HttpError(409, "이미 수집 중인 세션이 있습니다.")
        http.closeResults += ApiResult.HttpError(409, "이미 종료된 세션입니다.")
        backend.start(listener)
        assertEquals(listOf("start", "close:old", "start"), http.calls)
        assertEquals("cs1", store.getString("collection_session_id"))
    }

    @Test fun conflictWithoutStoredSessionFailsStart() {
        http.startResults += ApiResult.HttpError(409, "이미 수집 중인 세션이 있습니다.")
        backend.start(listener)
        assertEquals(listOf("start"), http.calls)
        assertEquals(1, listener.startFailures)
    }

    @Test fun sessionStartNetworkErrorRetriesOnNextTick() {
        http.startResults += ApiResult.NetworkError(IOException("offline"))
        backend.start(listener)
        assertEquals(1, listener.errors)
        backend.record(reading("sensor 18", 25.1, 710, -65))
        worker.tick() // 세션 다시 시도
        worker.tick() // 배치 전송
        assertEquals(listOf("start", "start", "batch:cs1"), http.calls)
        assertEquals(1, listener.recovered)
    }

    @Test fun stopFlushesRemainingBatchThenCloses() {
        backend.start(listener)
        backend.record(reading("sensor 18", 25.1, 710, -65))
        backend.stop()
        assertEquals(listOf("start", "batch:cs1", "close:cs1"), http.calls)
        assertEquals("", store.getString("collection_session_id"))
        assertTrue(worker.cancelled)
        backend.record(reading("sensor 18", 25.1, 710, -65)) // 정지 후 값은 받지 않는다
        assertEquals(1, http.batches.size)
    }

    @Test fun stopRetriesPendingBatchBeforeClosing() {
        backend.start(listener)
        backend.record(reading("sensor 18", 25.1, 710, -65))
        http.batchResults += ApiResult.NetworkError(IOException("offline"))
        worker.tick()
        backend.stop()
        assertEquals(listOf("start", "batch:cs1", "batch:cs1", "close:cs1"), http.calls)
        assertEquals(http.batches[0], http.batches[1])
    }

    @Test fun fiveDistinctSensorsSubmitCompletionAndNotifyAfterApproval() {
        backend.start(listener)
        backend.record(reading("sensor 01", 20.0, 500, -60))
        http.batchResults += ApiResult.Success(BatchResponse(1, 0, 5, false))
        worker.tick()

        val completion = JSONObject(http.batches.last().second)
        assertEquals("b2", completion.getString("batchId"))
        assertEquals(0, completion.getJSONArray("measurements").length())
        val body = completion.getJSONObject("completion")
        assertEquals(setOf("sensorIds", "averageDistanceMeters"), body.keys().asSequence().toSet())
        assertEquals(5, body.getJSONArray("sensorIds").length())
        assertTrue(body.getDouble("averageDistanceMeters") > 0)
        assertEquals(1, listener.completed)
    }

    @Test fun completionNetworkErrorIsResentWithSameBatchIdAndNotifiedOnce() {
        backend.start(listener)
        backend.record(reading("sensor 01", 20.0, 500, -60))
        http.batchResults += ApiResult.Success(BatchResponse(1, 0, 5, false))
        http.batchResults += ApiResult.NetworkError(IOException("offline"))
        worker.tick()
        assertEquals(0, listener.completed)
        worker.tick() // 새 측정값이 없어도 미뤄진 완료 요청을 다시 보낸다
        assertEquals(http.batches[1], http.batches[2])
        assertEquals(1, listener.completed)
        worker.tick()
        assertEquals(3, http.batches.size)
    }

    @Test fun rejectedCompletionReportsErrorWithoutNotifying() {
        backend.start(listener)
        backend.record(reading("sensor 01", 20.0, 500, -60))
        http.batchResults += ApiResult.Success(BatchResponse(1, 0, 5, false))
        http.batchResults += ApiResult.HttpError(422, "최대 평균 거리 조합을 선택해야 합니다.")
        worker.tick()
        assertEquals(0, listener.completed)
        assertEquals(1, listener.errors)
    }

    @Test fun stopFlushIncludesCompletionBeforeClose() {
        backend.start(listener)
        backend.record(reading("sensor 01", 20.0, 500, -60))
        http.batchResults += ApiResult.Success(BatchResponse(1, 0, 5, false))
        backend.stop()
        assertEquals(listOf("start", "batch:cs1", "batch:cs1", "close:cs1"), http.calls)
        assertFalse(JSONObject(http.batches[1].second).isNull("completion"))
        assertEquals(1, listener.completed)
    }

    @Test fun newSessionResetsState() {
        backend.start(listener)
        backend.stop()
        http.nextSession = "cs2"
        backend.start(listener)
        backend.record(reading("sensor 18", 25.1, 710, -65))
        worker.tick()
        assertEquals("batch:cs2", http.calls.last())
        assertEquals("b1", JSONObject(http.batches.last().second).getString("batchId"))
    }

    private fun reading(id: String, temp: Double, co2: Int, rssi: Int?) = SensorReading(id, temp, co2, 0L, rssi = rssi)

    /** API-02~04 를 흉내 내는 가짜 HTTP. 결과를 미리 넣지 않으면 성공을 돌려준다. */
    private class FakeHttp : CollectionApi {
        val calls = mutableListOf<String>()
        val batches = mutableListOf<Pair<String, String>>()
        val startResults = ArrayDeque<ApiResult<String>>()
        val batchResults = ArrayDeque<ApiResult<BatchResponse>>()
        val closeResults = ArrayDeque<ApiResult<Unit>>()
        var nextSession = "cs1"

        override fun startSession(): ApiResult<String> {
            calls += "start"
            return startResults.removeFirstOrNull() ?: ApiResult.Success(nextSession)
        }

        override fun sendBatch(sessionId: String, body: String): ApiResult<BatchResponse> {
            calls += "batch:$sessionId"
            batches += sessionId to body
            val completion = !JSONObject(body).isNull("completion")
            return batchResults.removeFirstOrNull() ?: ApiResult.Success(
                BatchResponse(if (completion) 0 else 1, 0, if (completion) 5 else 1, completion)
            )
        }

        override fun closeSession(sessionId: String): ApiResult<Unit> {
            calls += "close:$sessionId"
            return closeResults.removeFirstOrNull() ?: ApiResult.Success(Unit)
        }
    }

    private class FakeCampus : CampusApi {
        var sensorCalls = 0
        private val candidates = listOf("sensor 01", "sensor 02", "sensor 03", "sensor 04", "sensor 05")
        private val sensors = listOf(
            SensorInfo("sensor 07", null, null, true), // 설치 좌표 없음: 측정값은 받지만 미션 후보는 아님
            SensorInfo("sensor 18", null, null, true),
            SensorInfo("sensor 20", 36.0, 127.0, false), // 사용 불가
            SensorInfo("sensor 01", 36.6280, 127.4560, true),
            SensorInfo("sensor 02", 36.6290, 127.4560, true),
            SensorInfo("sensor 03", 36.6280, 127.4575, true),
            SensorInfo("sensor 04", 36.6275, 127.4550, true),
            SensorInfo("sensor 05", 36.6295, 127.4580, true)
        )
        override fun fetchSensors(): ApiResult<List<SensorInfo>> = ApiResult.Success(sensors).also { sensorCalls++ }
        override fun fetchCurrentMission(): ApiResult<MissionSnapshot> =
            ApiResult.Success(MissionSnapshot("m1", candidates, 5, 5, "collecting"))
    }

    /** 작업을 바로 실행하고, 반복 작업은 tick() 으로 직접 돌린다. */
    private class ManualWorker : BackendWorker {
        private var repeating: Runnable? = null
        var period = 0L
        var cancelled = false
        override fun execute(task: Runnable) = task.run()
        override fun repeat(periodMillis: Long, task: Runnable): () -> Unit {
            period = periodMillis
            repeating = task
            cancelled = false
            return { cancelled = true; repeating = null }
        }
        fun tick() { repeating?.run() }
    }

    private class MemoryStore : KeyValueStore {
        private val map = mutableMapOf<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) { map[key] = value }
    }

    private class RecordingListener : CollectionBackend.Listener {
        var errors = 0
        var recovered = 0
        var startFailures = 0
        var completed = 0
        override fun onServerError() { errors++ }
        override fun onServerRecovered() { recovered++ }
        override fun onStartFailed() { startFailures++ }
        override fun onMissionCompleted() { completed++ }
    }
}

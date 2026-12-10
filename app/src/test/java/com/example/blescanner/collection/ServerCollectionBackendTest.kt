package com.example.blescanner.collection

import com.example.blescanner.SensorReading
import com.example.blescanner.data.KeyValueStore
import com.example.blescanner.data.api.ApiResult
import com.example.blescanner.data.api.BatchResponse
import com.example.blescanner.data.api.CampusApi
import com.example.blescanner.data.api.CollectionApi
import com.example.blescanner.data.api.MissionSnapshot
import com.example.blescanner.data.api.RejectedMeasurement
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
    private val campus = FakeCampus(http.calls)
    private val logs = mutableListOf<String>()
    private val five = listOf("sensor 01", "sensor 02", "sensor 03", "sensor 04", "sensor 05")
    private val backend = ServerCollectionBackend(
        api = http,
        campusApi = campus,
        sessionStore = store,
        worker = worker,
        main = { it.run() },
        clock = { now },
        newBatchId = { "b${++nextId}" },
        log = { logs += it }
    )

    @Test fun registeredSensorListIsReportedEvenBeforeCollectionStarts() {
        backend.refreshRegisteredSensors(listener)
        val sensors = listener.catalogs.single().orEmpty()
        assertTrue(sensors.any { it.sensorId == "sensor 18" && it.enabled })
        assertTrue(sensors.any { it.sensorId == "sensor 20" && !it.enabled })
        assertTrue(http.calls.isEmpty())

        campus.sensorError = ApiResult.NetworkError(IOException("offline"))
        backend.refreshRegisteredSensors(listener)
        assertEquals(listOf(sensors, null), listener.catalogs)
    }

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

    @Test fun zeroTemperatureFaultIsSentWithTemperatureZeroAndCo2() {
        campus.extraSensors += SensorInfo("sensor 31", 36.62, 127.45, true)
        backend.start(listener)
        backend.record(SensorReading("sensor 31", 0.0, 700, 0L, humidity = 0.0, rssi = -70, temperatureFault = true))
        worker.tick()
        val row = JSONObject(http.batches.single().second).getJSONArray("measurements").getJSONObject(0)
        assertEquals(setOf("sensorId", "measuredAt", "temperatureC", "co2Ppm", "rssi"), row.keys().asSequence().toSet())
        assertEquals("sensor 31", row.getString("sensorId"))
        assertEquals(0.0, row.getDouble("temperatureC"), 0.0) // null 이 아니라 0 (서버 필수 필드)
        assertEquals(700, row.getInt("co2Ppm"))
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
        assertEquals(2, http.batches.size) // 두 번째 실패 후에는 20초 간격
        worker.tick()
        worker.tick()

        assertEquals(4, http.batches.size)
        assertEquals(listOf(
            BatchDelivery("b1", BatchDeliveryStatus.RETRY),
            BatchDelivery("b1", BatchDeliveryStatus.RETRY),
            BatchDelivery("b1", BatchDeliveryStatus.SENT, 1, 0),
            BatchDelivery("b2", BatchDeliveryStatus.SENT, 1, 0)
        ), listener.deliveries.map { it.copy(detail = null) })
        assertTrue(listener.deliveries[0].detail.orEmpty().contains("IOException"))
        assertTrue(listener.deliveries[1].detail.orEmpty().contains("503"))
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
        assertEquals(BatchDelivery("b1", BatchDeliveryStatus.FAILED, detail = "HTTP 422 유효한 측정값이 없습니다."),
            listener.deliveries.single())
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
        assertEquals(listOf("start", "batch:cs1", "API-05", "close:cs1"), http.calls)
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
        assertEquals(listOf("start", "batch:cs1", "batch:cs1", "API-05", "close:cs1"), http.calls)
        assertEquals(http.batches[0], http.batches[1])
    }

    @Test fun sixDistinctSensorsDuringCollectionOnlyReportProgress() {
        val candidates = five + "sensor 06"
        campus.candidates = candidates
        backend.start(listener)
        for ((count, id) in candidates.withIndex()) {
            backend.record(reading(id, 20.0, 500, -60))
            http.batchResults += ApiResult.Success(BatchResponse(1, 0, count + 1, false))
            worker.tick()
        }
        http.batchResults += ApiResult.Success(BatchResponse(0, 0, 6, false))
        worker.tick() // 늘지 않으면 다시 알리지 않는다
        assertTrue(http.batches.all { JSONObject(it.second).isNull("completion") })
        assertEquals(0, campus.missionCalls) // 수집 중에는 API-05 를 부르지 않는다
        assertEquals(0, listener.completed)
        assertEquals((1..6).map { it to 5 }, listener.progress)
    }

    @Test fun stopFlushesBatchThenSubmitsCompletionThenCloses() {
        campus.candidates = five
        backend.start(listener)
        backend.record(reading("sensor 01", 20.0, 500, -60))
        backend.stop()
        assertEquals(listOf("start", "batch:cs1", "API-05", "batch:cs1", "close:cs1"), http.calls)

        val completion = JSONObject(http.batches.last().second)
        assertEquals("b2", completion.getString("batchId"))
        assertEquals(0, completion.getJSONArray("measurements").length())
        val body = completion.getJSONObject("completion")
        assertEquals(setOf("sensorIds", "averageDistanceMeters"), body.keys().asSequence().toSet())
        assertEquals(5, body.getJSONArray("sensorIds").length())
        assertTrue(body.getDouble("averageDistanceMeters") > 0)
        assertEquals(1, listener.completed)
    }

    @Test fun stopWithSevenCandidatesSubmitsMaximumCombination() {
        campus.candidates = listOf("sensor 06") + five + "sensor 10"
        backend.start(listener)
        backend.stop()
        val ids = JSONObject(http.batches.single().second).getJSONObject("completion").getJSONArray("sensorIds")
        val selected = List(ids.length()) { ids.getString(it) }.toSet()
        assertEquals(5, selected.size)
        assertFalse("가운데 센서는 최대 조합에서 빠진다", "sensor 06" in selected)
        assertEquals(1, listener.completed)
    }

    @Test fun stopWithFourCandidatesSendsNoCompletionAndReportsProgress() {
        campus.candidates = five.take(4)
        backend.start(listener)
        backend.record(reading("sensor 01", 20.0, 500, -60))
        backend.stop()
        assertEquals(listOf("start", "batch:cs1", "API-05", "close:cs1"), http.calls)
        assertTrue(http.batches.all { JSONObject(it.second).isNull("completion") })
        assertEquals(0, listener.completed)
        assertEquals(4 to 5, listener.progress.last())
    }

    @Test fun completionNetworkErrorIsResentWithSameBatchIdDuringStop() {
        campus.candidates = five
        backend.start(listener)
        http.batchResults += ApiResult.NetworkError(IOException("offline"))
        backend.stop()
        assertEquals(CloseStage.REWARD, listener.closeProgress.last()?.stage)
        assertEquals(listOf("start", "API-05", "batch:cs1"), http.calls)
        worker.advance(4_999)
        assertEquals(1, http.batches.size)
        worker.advance(1)
        assertEquals(listOf("start", "API-05", "batch:cs1", "batch:cs1", "close:cs1"), http.calls)
        assertEquals(http.batches[0], http.batches[1])
        assertEquals(1, listener.completed)
    }

    @Test fun approvedMissionKeepsSessionUntilCloseRetryIsConfirmed() {
        campus.candidates = five
        backend.start(listener)
        http.closeResults += ApiResult.NetworkError(IOException("offline"))
        http.closeResults += ApiResult.HttpError(409, "이미 종료된 세션입니다.")
        http.onClose = {
            assertEquals(SessionCloseState.CLOSING, backend.sessionCloseState)
            assertEquals(1, listener.completed)
        }

        backend.stop()
        assertEquals(SessionCloseState.RETRY, backend.sessionCloseState)
        assertEquals("cs1", store.getString("collection_session_id"))
        assertEquals(1, listener.closeFinished)

        backend.retryClose(listener)
        assertEquals(SessionCloseState.CLOSED, backend.sessionCloseState)
        assertEquals("", store.getString("collection_session_id"))
        assertEquals(2, listener.closeFinished)
        assertEquals(listOf("start", "API-05", "batch:cs1", "close:cs1", "close:cs1"), http.calls)
    }

    @Test fun pendingFinalBatchSurvivesDisconnectAndRetriesWithTheSameSessionAndBody() {
        backend.start(listener)
        backend.record(reading("sensor 01", 20.0, 500, -60))
        repeat(2) { http.batchResults += ApiResult.NetworkError(IOException("offline")) }

        backend.stop()
        assertEquals(SessionCloseState.RETRY, backend.sessionCloseState)
        assertEquals(CloseStage.MEASUREMENTS, listener.closeProgress.last()?.stage)
        assertEquals(5L, listener.closeProgress.last()?.retryInSeconds)
        worker.advance(5_000)
        assertEquals(2, http.batches.size)
        assertEquals(10L, listener.closeProgress.last()?.retryInSeconds)
        worker.advance(9_999)
        assertFalse("close:cs1" in http.calls)
        worker.advance(1)
        assertEquals(SessionCloseState.CLOSED, backend.sessionCloseState)
        assertEquals(3, http.batches.size)
        assertEquals(1, http.batches.distinct().size)
        assertEquals("close:cs1", http.calls.last())
    }

    @Test fun missionLookupFailureBlocksCloseUntilTheAutomaticRetry() {
        campus.missionError = ApiResult.NetworkError(IOException("offline"))
        backend.start(listener)
        backend.stop()
        assertEquals(CloseStage.MISSION_LOOKUP, listener.closeProgress.last()?.stage)
        assertEquals(listOf("start", "API-05"), http.calls)

        campus.missionError = null
        worker.advance(5_000)
        assertEquals(listOf("start", "API-05", "API-05", "close:cs1"), http.calls)
        assertEquals(SessionCloseState.CLOSED, backend.sessionCloseState)
    }

    @Test fun closeRetriesAreBoundedAndANewNetworkRearmsThem() {
        backend.start(listener)
        repeat(6) { http.closeResults += ApiResult.NetworkError(IOException("offline")) }
        backend.stop()
        worker.advance(135_000)
        assertEquals(6, http.calls.count { it == "close:cs1" })
        assertEquals(1, campus.missionCalls)
        assertEquals(CloseStage.SESSION_CLOSE, listener.closeProgress.last()?.stage)
        assertEquals(null, listener.closeProgress.last()?.retryInSeconds)
        worker.advance(60_000)
        assertEquals(6, http.calls.count { it == "close:cs1" })

        backend.onNetworkAvailable()
        backend.onNetworkAvailable()
        worker.advance(5_000)
        assertEquals(7, http.calls.count { it == "close:cs1" })
        assertEquals(1, campus.missionCalls)
        assertEquals(SessionCloseState.CLOSED, backend.sessionCloseState)
    }

    @Test fun finalMeasurementErrorIsVisibleEvenWhenTheSessionCloses() {
        backend.start(listener)
        backend.record(reading("sensor 18", 25.1, 710, -65))
        http.batchResults += ApiResult.HttpError(422, "유효한 측정값이 없습니다.")
        backend.stop()

        assertEquals(SessionCloseState.CLOSED, backend.sessionCloseState)
        assertEquals(CloseProgress(CloseStage.MEASUREMENTS, "HTTP 422 유효한 측정값이 없습니다."),
            listener.closeProgress.last())
    }

    @Test fun pendingSessionFromPreviousProcessCanBeClosed() {
        store.putString("collection_session_id", "saved")
        assertEquals(SessionCloseState.RETRY, backend.sessionCloseState)
        backend.retryClose(listener)
        assertEquals(listOf("close:saved"), http.calls)
        assertEquals(SessionCloseState.CLOSED, backend.sessionCloseState)
    }

    @Test fun rejectedCompletionIsNotResent() {
        campus.candidates = five
        backend.start(listener)
        http.batchResults += ApiResult.HttpError(422, "최대 평균 거리 조합을 선택해야 합니다.")
        backend.stop()
        assertEquals(listOf("start", "API-05", "batch:cs1", "close:cs1"), http.calls)
        assertEquals(0, listener.completed)
        assertEquals(1, listener.errors)
    }

    @Test fun sensorTimestampWithinSixtySecondsIsMeasuredAtOtherwisePhoneTime() {
        backend.start(listener) // 세션 시작 = now
        now += 30_000
        backend.record(SensorReading("sensor 18", 25.1, 710, now / 1000 - 5, rssi = -65)) // 5초 느림
        backend.record(SensorReading("sensor 07", 23.0, 812, now / 1000 + 600)) // 10분 빠름
        worker.tick()
        val rows = JSONObject(http.batches.single().second).getJSONArray("measurements")
        assertEquals("2025-11-24T16:00:25.000Z", rows.getJSONObject(0).getString("measuredAt")) // 센서 시각
        assertEquals("2025-11-24T16:00:30.000Z", rows.getJSONObject(1).getString("measuredAt")) // 휴대전화 시각
        val line = logs.single { it.startsWith("measuredAt:") }
        assertTrue(line, "sensor 18=센서" in line)
        assertTrue(line, "sensor 07=휴대전화(센서 차이 600초)" in line)
    }

    @Test fun sameSensorTimestampIsNotSentTwice() {
        backend.start(listener)
        val timestamp = now / 1000 + 1
        backend.record(SensorReading("sensor 18", 25.1, 710, timestamp))
        worker.tick()
        now += 10_000
        backend.record(SensorReading("sensor 18", 25.1, 710, timestamp)) // 센서가 같은 광고를 다시 보냄
        worker.tick()
        assertEquals(1, http.batches.size) // 다시 보내면 서버가 duplicate_observation 으로 거부한다
        backend.record(SensorReading("sensor 18", 25.3, 712, timestamp + 10))
        worker.tick()
        assertEquals(2, http.batches.size)
    }

    @Test fun partialRejectionsAreLoggedAndCounted() {
        backend.start(listener)
        backend.record(reading("sensor 18", 25.1, 710, -65))
        backend.record(reading("sensor 07", 23.0, 812, null))
        http.batchResults += ApiResult.Success(
            BatchResponse(1, 1, 1, false, listOf(RejectedMeasurement(1, "sensor 07", "future_measured_at")))
        )
        worker.tick()
        assertEquals(1, backend.rejectedMeasurementCount)
        assertEquals(BatchDelivery("b1", BatchDeliveryStatus.SENT, 1, 1, "future_measured_at (1)"),
            listener.deliveries.single())
        assertTrue(logs.any { "sensorId=sensor 07" in it && "사유=future_measured_at" in it })
        assertEquals(0, listener.rejectionNotices) // 일부만 거부되면 안내하지 않는다
        assertEquals(0, listener.errors)
    }

    @Test fun allRejectedBatchIsNotResentAndNoticeShownOnce() {
        backend.start(listener)
        val rejected = listOf(
            RejectedMeasurement(0, "sensor 18", "before_collection_start"),
            RejectedMeasurement(1, "sensor 07", "duplicate_observation")
        )
        backend.record(reading("sensor 18", 25.1, 710, -65))
        backend.record(reading("sensor 07", 23.0, 812, null))
        http.batchResults += ApiResult.HttpError(422, "유효한 측정값이 없습니다.", rejected)
        worker.tick()
        worker.tick() // 다시 보내지 않는다
        assertEquals(1, http.batches.size)
        assertEquals(2, backend.rejectedMeasurementCount)
        assertEquals(BatchDelivery("b1", BatchDeliveryStatus.REJECTED, 0, 2,
            "before_collection_start (1), duplicate_observation (1)"), listener.deliveries.single())
        assertEquals(1, listener.rejectionNotices)
        assertEquals(0, listener.errors) // 서버 연결 오류가 아니다
        assertTrue(logs.any { "sensorId=sensor 18" in it && "사유=before_collection_start" in it })

        now += 10_000
        backend.record(reading("sensor 18", 25.2, 711, -65))
        http.batchResults += ApiResult.HttpError(404, "등록된 센서를 찾을 수 없습니다.",
            listOf(RejectedMeasurement(0, "sensor 18", "unregistered_sensor")))
        worker.tick()
        assertEquals(1, listener.rejectionNotices) // 이어지는 전체 거부는 한 번만 안내
        assertEquals(3, backend.rejectedMeasurementCount)
        assertEquals("cs1", store.getString("collection_session_id")) // 세션은 그대로

        now += 10_000
        backend.record(reading("sensor 18", 25.3, 712, -65))
        worker.tick() // 받아들여지면 다시 안내할 수 있다
        now += 10_000
        backend.record(reading("sensor 18", 25.4, 713, -65))
        http.batchResults += ApiResult.HttpError(422, "유효한 측정값이 없습니다.", rejected.take(1))
        worker.tick()
        assertEquals(2, listener.rejectionNotices)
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
        var onClose: (() -> Unit)? = null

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
            onClose?.invoke()
            return closeResults.removeFirstOrNull() ?: ApiResult.Success(Unit)
        }
    }

    /** API-01·API-05. 미션 후보는 기본으로 없다 (종료 시 완료 요청 없음). */
    private class FakeCampus(private val calls: MutableList<String>) : CampusApi {
        var sensorCalls = 0
        var missionCalls = 0
        var candidates: List<String> = emptyList()
        val extraSensors = mutableListOf<SensorInfo>()
        private val sensors = listOf(
            SensorInfo("sensor 07", null, null, true), // 설치 좌표 없음: 측정값은 받지만 미션 후보는 아님
            SensorInfo("sensor 18", null, null, true),
            SensorInfo("sensor 20", 36.0, 127.0, false), // 사용 불가
            SensorInfo("sensor 01", 36.6280, 127.4560, true),
            SensorInfo("sensor 02", 36.6290, 127.4560, true),
            SensorInfo("sensor 03", 36.6280, 127.4575, true),
            SensorInfo("sensor 04", 36.6275, 127.4550, true),
            SensorInfo("sensor 05", 36.6295, 127.4580, true),
            SensorInfo("sensor 06", 36.6285, 127.4565, true), // 가운데
            SensorInfo("sensor 10", 36.6281, 127.4561, true) // sensor 01 바로 옆
        )
        var sensorError: ApiResult.NetworkError? = null
        var missionError: ApiResult.NetworkError? = null

        override fun fetchSensors(): ApiResult<List<SensorInfo>> {
            sensorCalls++
            return sensorError ?: ApiResult.Success(sensors + extraSensors)
        }
        override fun fetchCurrentMission(): ApiResult<MissionSnapshot> {
            missionCalls++
            calls += "API-05"
            return missionError ?: ApiResult.Success(MissionSnapshot("m1", candidates, candidates.size, 5, "collecting"))
        }
    }

    /** 작업을 바로 실행하고, 반복 작업은 tick() 으로 직접 돌린다. */
    private class ManualWorker : BackendWorker {
        private var repeating: Runnable? = null
        private val delayed = mutableListOf<Pair<Long, Runnable>>()
        private var elapsed = 0L

        override fun after(delayMillis: Long, task: Runnable): () -> Unit {
            val item = elapsed + delayMillis to task
            delayed += item
            return { delayed.remove(item) }
        }

        fun advance(millis: Long) {
            val until = elapsed + millis
            while (true) {
                val next = delayed.filter { it.first <= until }.minByOrNull { it.first } ?: break
                elapsed = next.first
                delayed.remove(next)
                next.second.run()
            }
            elapsed = until
        }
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
        var closeFinished = 0
        val progress = mutableListOf<Pair<Int, Int>>()
        var rejectionNotices = 0
        val catalogs = mutableListOf<List<SensorInfo>?>()
        val deliveries = mutableListOf<BatchDelivery>()
        val closeProgress = mutableListOf<CloseProgress?>()
        override fun onServerError() { errors++ }
        override fun onServerRecovered() { recovered++ }
        override fun onStartFailed() { startFailures++ }
        override fun onMissionCompleted() { completed++ }
        override fun onSessionCloseFinished() { closeFinished++ }
        override fun onMissionProgress(collected: Int, goal: Int) { progress += collected to goal }
        override fun onMeasurementsRejected() { rejectionNotices++ }
        override fun onRegisteredSensors(sensors: List<SensorInfo>?) { catalogs.add(sensors) }
        override fun onBatchDelivery(delivery: BatchDelivery) { deliveries += delivery }
        override fun onCloseProgress(progress: CloseProgress?) { closeProgress += progress }
    }
}

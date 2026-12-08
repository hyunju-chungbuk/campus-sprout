package com.example.blescanner.data.api

import com.example.blescanner.SensorReading
import com.example.blescanner.collection.MissionCompletion
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 실제 HTTP 로 API-02~04 의 URL, 메서드, 헤더, 본문 필드가 server/routes_collection.py ·
 * measurement_batches.py 와 일치하는지 확인한다. 응답 예시는 서버 코드가 돌려주는 형태 그대로다.
 */
class OkHttpCollectionApiTest {
    private val server = MockWebServer()
    private lateinit var api: OkHttpCampusApi

    @Before fun setUp() {
        server.start()
        api = OkHttpCampusApi(server.url("/api/v1").toString(), { "client-123" })
    }

    @After fun tearDown() = server.shutdown()

    @Test fun startSessionPostsEmptyJson() {
        server.enqueue(json(201, """{"status":"OK","message":"성공","data":{"sessionId":"cs001","state":"collecting"}}"""))
        assertEquals(ApiResult.Success("cs001"), api.startSession())

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/v1/collection/sessions", request.path)
        assertEquals("client-123", request.getHeader("X-Client-Id"))
        assertTrue(request.getHeader("Content-Type")!!.startsWith("application/json"))
        assertEquals("{}", request.body.readUtf8())
    }

    @Test fun conflictIsHttpErrorWithServerMessage() {
        server.enqueue(json(409, """{"status":"ERROR","message":"이미 수집 중인 세션이 있습니다.","data":null}"""))
        assertEquals(ApiResult.HttpError(409, "이미 수집 중인 세션이 있습니다."), api.startSession())
    }

    @Test fun measurementBatchPathBodyAndResponse() {
        server.enqueue(json(200, """{"status":"OK","message":"성공","data":{"accepted":1,"rejected":0,""" +
            """"missionId":"m001","distinctCount":3,"goal":5,"reward":null}}"""))
        val body = BatchJson.measurements(
            "b001",
            listOf(TimedReading(SensorReading("sensor 18", 25.1, 710, 0L, rssi = -65), 1_763_787_600_000L))
        )
        assertEquals(ApiResult.Success(BatchResponse(1, 0, 3, false)), api.sendBatch("cs001", body))

        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/v1/collection/sessions/cs001/measurements", request.path)
        assertEquals("client-123", request.getHeader("X-Client-Id"))
        val sent = JSONObject(request.body.readUtf8())
        // 서버 parse_batch: 최상위 키는 정확히 이 세 개
        assertEquals(setOf("batchId", "measurements", "completion"), sent.keys().asSequence().toSet())
        val row = sent.getJSONArray("measurements").getJSONObject(0)
        // 서버 MEASUREMENT_FIELDS
        assertEquals(setOf("sensorId", "measuredAt", "temperatureC", "co2Ppm", "rssi"), row.keys().asSequence().toSet())
        assertEquals("2025-11-22T05:00:00.000Z", row.getString("measuredAt"))
        // 서버 UTC_TIMESTAMP 정규식과 같은 형식
        val utc = Regex("""[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]{1,6})?(?:Z|\+00:00)""")
        assertTrue(utc.matches(row.getString("measuredAt")))
        assertTrue(row.get("co2Ppm") is Int)
    }

    @Test fun completionBatchAndApprovedResponse() {
        server.enqueue(json(200, """{"status":"OK","message":"성공","data":{"missionId":"m001",""" +
            """"sensorIds":["sensor 01","sensor 02","sensor 03","sensor 04","sensor 05"],"distinctCount":5,"goal":5,""" +
            """"state":"completed","averageDistanceMeters":85.0,"reward":{"grade":"advanced","quantity":1}}}"""))
        val ids = listOf("sensor 01", "sensor 02", "sensor 03", "sensor 04", "sensor 05")
        val body = BatchJson.completion("b002", MissionCompletion(ids, 85.0))
        assertEquals(ApiResult.Success(BatchResponse(0, 0, 5, true)), api.sendBatch("cs001", body))

        val sent = JSONObject(server.takeRequest().body.readUtf8())
        assertEquals(0, sent.getJSONArray("measurements").length())
        val completion = sent.getJSONObject("completion")
        // 서버 _validate_selection: 키는 정확히 이 두 개
        assertEquals(setOf("sensorIds", "averageDistanceMeters"), completion.keys().asSequence().toSet())
        assertEquals(5, completion.getJSONArray("sensorIds").length())
        assertEquals(85.0, completion.getDouble("averageDistanceMeters"), 0.0)
    }

    /** submit_batch: 일부 거부면 200 + data.rejectedMeasurements[{index, reason, measurement}]. */
    @Test fun partialRejectionsAreParsedFromSuccessResponse() {
        server.enqueue(json(200, """{"status":"OK","message":"성공","data":{"accepted":1,"rejected":1,""" +
            """"missionId":"m001","distinctCount":3,"goal":5,"reward":null,"rejectedMeasurements":[""" +
            """{"index":1,"reason":"future_measured_at","measurement":{"sensorId":"sensor 07",""" +
            """"measuredAt":"2026-11-30T05:02:00Z","temperatureC":23.0,"co2Ppm":812,"rssi":null}}]}}"""))
        val result = api.sendBatch("cs001", "{}") as ApiResult.Success
        assertEquals(listOf(RejectedMeasurement(1, "sensor 07", "future_measured_at")), result.data.rejectedMeasurements)
        assertEquals(1, result.data.rejected)
    }

    /** routes_collection.store_measurements: 전체 거부면 422(또는 404) + data.rejectedMeasurements. */
    @Test fun allRejectedErrorCarriesRejections() {
        server.enqueue(json(422, """{"status":"ERROR","message":"유효한 측정값이 없습니다.","data":{"rejectedMeasurements":[""" +
            """{"index":0,"reason":"before_collection_start","measurement":{"sensorId":"sensor 18"}},""" +
            """{"index":1,"reason":"invalid_measurement","measurement":null}]}}"""))
        assertEquals(
            ApiResult.HttpError(422, "유효한 측정값이 없습니다.", listOf(
                RejectedMeasurement(0, "sensor 18", "before_collection_start"),
                RejectedMeasurement(1, null, "invalid_measurement")
            )),
            api.sendBatch("cs001", "{}")
        )
    }

    @Test fun closeSessionPostsEmptyJson() {
        server.enqueue(json(200, """{"status":"OK","message":"성공","data":{"sessionId":"cs001","state":"closed"}}"""))
        assertEquals(ApiResult.Success(Unit), api.closeSession("cs001"))
        val request = server.takeRequest()
        assertEquals("/api/v1/collection/sessions/cs001/close", request.path)
        assertEquals("{}", request.body.readUtf8())
    }

    @Test fun closeSessionRejectsSuccessWithoutMatchingClosedState() {
        server.enqueue(json(200, """{"status":"OK","data":{"sessionId":"cs001","state":"collecting"}}"""))
        server.enqueue(json(200, """{"status":"OK","data":{"sessionId":"other","state":"closed"}}"""))
        assertTrue(api.closeSession("cs001") is ApiResult.NetworkError)
        assertTrue(api.closeSession("cs001") is ApiResult.NetworkError)
    }

    @Test fun serverErrorAndBrokenConnection() {
        server.enqueue(json(503, """{"status":"ERROR","message":"측정 배치를 저장하지 못했습니다.","data":null}"""))
        assertEquals(ApiResult.HttpError(503, "측정 배치를 저장하지 못했습니다."), api.sendBatch("cs001", "{}"))
        val unreachable = OkHttpCampusApi("http://127.0.0.1:1/api/v1", { "client-123" })
        assertTrue(unreachable.sendBatch("cs001", "{}") is ApiResult.NetworkError)
    }

    private fun json(code: Int, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)
}

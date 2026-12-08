package com.example.blescanner.data.api

import com.example.blescanner.SensorReading
import com.example.blescanner.collection.MissionCompletion
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** API-03 응답에서 앱이 쓰는 값. */
data class BatchResponse(
    val accepted: Int,
    val rejected: Int,
    val distinctCount: Int,
    /** 완료 요청이 승인되어 미션 state 가 "completed" 인지. */
    val missionCompleted: Boolean,
    /** 일부만 거부되었을 때 거부된 행. */
    val rejectedMeasurements: List<RejectedMeasurement> = emptyList()
)

/**
 * API-03 data.rejectedMeasurements 의 한 항목.
 * 서버 형태: {"index": 요청 measurements 의 위치, "reason": 사유, "measurement": 보낸 행 또는 null}.
 * reason 은 invalid_measurement, unregistered_sensor, disabled_sensor, before_collection_start,
 * future_measured_at, duplicate_observation 중 하나다 (server/measurement_batches.py).
 */
data class RejectedMeasurement(val index: Int, val sensorId: String?, val reason: String)

/** 수집 세션과 측정값 배치 (API-02~04). 동기 호출이므로 백그라운드 스레드에서 쓴다. */
interface CollectionApi {
    /** API-02 POST /collection/sessions → sessionId */
    fun startSession(): ApiResult<String>

    /** API-03 POST /collection/sessions/{sessionId}/measurements. [body] 는 [BatchJson] 이 만든 JSON. */
    fun sendBatch(sessionId: String, body: String): ApiResult<BatchResponse>

    /** API-04 POST /collection/sessions/{sessionId}/close */
    fun closeSession(sessionId: String): ApiResult<Unit>
}

/** 측정값 + API-03 measuredAt 으로 보낼 시각 ([com.example.blescanner.collection.MeasuredAtPolicy] 가 고름). */
data class TimedReading(val reading: SensorReading, val measuredAtMillis: Long)

/**
 * API-03 요청 본문. 재전송할 때 서버가 같은 요청으로 인식하도록(NFR-06) 본문은 한 번 만든 문자열을
 * 그대로 다시 보낸다.
 */
object BatchJson {
    /** {"batchId":..,"measurements":[{sensorId, measuredAt, temperatureC, co2Ppm, rssi}],"completion":null} */
    fun measurements(batchId: String, readings: List<TimedReading>): String {
        val array = JSONArray()
        for ((reading, measuredAt) in readings) {
            array.put(
                JSONObject()
                    .put("sensorId", reading.sensorId)
                    .put("measuredAt", utcTimestamp(measuredAt))
                    .put("temperatureC", reading.temperatureC)
                    .put("co2Ppm", reading.co2Ppm)
                    .put("rssi", reading.rssi ?: JSONObject.NULL)
            )
        }
        return JSONObject()
            .put("batchId", batchId)
            .put("measurements", array)
            .put("completion", JSONObject.NULL)
            .toString()
    }

    /** {"batchId":..,"measurements":[],"completion":{"sensorIds":[5개],"averageDistanceMeters":D}} */
    fun completion(batchId: String, completion: MissionCompletion): String =
        JSONObject()
            .put("batchId", batchId)
            .put("measurements", JSONArray())
            .put(
                "completion",
                JSONObject()
                    .put("sensorIds", JSONArray(completion.sensorIds))
                    .put("averageDistanceMeters", completion.averageDistanceMeters)
            )
            .toString()

    /** 시각을 ISO 8601 UTC 로 ("2026-11-22T05:00:00.123Z"). */
    fun utcTimestamp(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(millis))
}

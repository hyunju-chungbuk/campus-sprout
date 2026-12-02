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
    val missionCompleted: Boolean
)

/** 수집 세션과 측정값 배치 (API-02~04). 동기 호출이므로 백그라운드 스레드에서 쓴다. */
interface CollectionApi {
    /** API-02 POST /collection/sessions → sessionId */
    fun startSession(): ApiResult<String>

    /** API-03 POST /collection/sessions/{sessionId}/measurements. [body] 는 [BatchJson] 이 만든 JSON. */
    fun sendBatch(sessionId: String, body: String): ApiResult<BatchResponse>

    /** API-04 POST /collection/sessions/{sessionId}/close */
    fun closeSession(sessionId: String): ApiResult<Unit>
}

/** 휴대전화가 측정값을 받은 시각 + 측정값. */
data class TimedReading(val reading: SensorReading, val receivedAtMillis: Long)

/**
 * API-03 요청 본문. 재전송할 때 서버가 같은 요청으로 인식하도록(NFR-06) 본문은 한 번 만든 문자열을
 * 그대로 다시 보낸다.
 */
object BatchJson {
    /** {"batchId":..,"measurements":[{sensorId, measuredAt, temperatureC, co2Ppm, rssi}],"completion":null} */
    fun measurements(batchId: String, readings: List<TimedReading>): String {
        val array = JSONArray()
        for ((reading, receivedAt) in readings) {
            array.put(
                JSONObject()
                    .put("sensorId", reading.sensorId)
                    .put("measuredAt", utcTimestamp(receivedAt))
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

    /** 휴대전화 시각을 ISO 8601 UTC 로 ("2026-11-22T05:00:00.123Z"). */
    fun utcTimestamp(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date(millis))
}

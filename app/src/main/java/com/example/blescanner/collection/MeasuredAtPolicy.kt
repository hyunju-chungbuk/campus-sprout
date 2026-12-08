package com.example.blescanner.collection

import kotlin.math.abs

/**
 * API-03 measuredAt 에 어느 시각을 쓸지 정한다.
 *
 * 센서가 광고에 넣은 Unix 시각(초)이 휴대전화 시각에서 ±[MAX_SKEW_MILLIS] 안에 있고, 수집 세션이
 * 시작된 뒤라면 센서 시각을 쓴다. 아니면(센서 시계가 틀림, 0, 세션 전 값) 휴대전화가 받은 시각을 쓴다.
 *
 * 서버(server/measurement_batches.py)는 measuredAt 이 세션·미션 시작 시각 이상이고 서버 현재 시각 + 60초
 * 이하인지 확인한다. 센서 시각은 세션 시작 이후로, 휴대전화 시각 + 60초 이하로만 고르므로 서버 범위 안에 든다
 * (휴대전화와 서버 시계가 맞다는 가정은 휴대전화 시각을 쓸 때와 같다).
 */
object MeasuredAtPolicy {
    const val MAX_SKEW_MILLIS = 60_000L

    enum class Source(val label: String) { SENSOR("센서"), PHONE("휴대전화") }

    data class Choice(val millis: Long, val source: Source, val sensorSkewMillis: Long)

    /**
     * @param deviceTimestampSeconds 센서 광고의 Unix 시각(초)
     * @param receivedAtMillis 휴대전화가 측정값을 받은 시각
     * @param sessionStartMillis 휴대전화 기준 세션 시작 시각 (API-02 성공 시각). 모르면 null → 휴대전화 시각
     */
    fun choose(deviceTimestampSeconds: Long, receivedAtMillis: Long, sessionStartMillis: Long?): Choice {
        val sensorMillis = deviceTimestampSeconds * 1000
        val skew = sensorMillis - receivedAtMillis
        val usable = sessionStartMillis != null &&
            deviceTimestampSeconds > 0 &&
            sensorMillis >= sessionStartMillis &&
            abs(skew) <= MAX_SKEW_MILLIS
        return if (usable) Choice(sensorMillis, Source.SENSOR, skew) else Choice(receivedAtMillis, Source.PHONE, skew)
    }
}

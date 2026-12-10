package com.example.blescanner

/**
 * 공용 BLE 포맷(0x181A)에서 읽은, 정규화된 유효 측정값 1개.
 * 자체 서버(API-03)와 화면(window.onSensorReading)에 쓰인다.
 *
 * @property sensorId 공식 이름 ("sensor 07" 등)
 * @property co2Ppm 연구실 센서는 co2, 오픈소스 센서는 eCO2
 * @property deviceTimestamp 센서가 광고에 넣은 Unix 시각(초). 휴대전화 시각과 ±60초 안이고 세션 시작 뒤면
 *   서버 measuredAt 에 쓴다 ([com.example.blescanner.collection.MeasuredAtPolicy]).
 * @property humidity 오픈소스 센서만 있음
 * @property macAddress 보조 정보
 * @property temperatureFault opensrc3·4 의 알려진 온도 0 오류. 서버(API-03)에는 temperatureC 0 그대로 보내고
 *   (서버가 sensor 31·32 의 0 온도는 빼고 CO₂ 만 쓴다), 화면(onSensorReading)에는 보내지 않는다.
 */
data class SensorReading(
    val sensorId: String,
    val temperatureC: Double,
    val co2Ppm: Int,
    val deviceTimestamp: Long,
    val humidity: Double? = null,
    val rssi: Int? = null,
    val macAddress: String? = null,
    val temperatureFault: Boolean = false
)

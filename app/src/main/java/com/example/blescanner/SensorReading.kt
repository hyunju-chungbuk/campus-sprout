package com.example.blescanner

/**
 * 공용 BLE 포맷(0x181A)에서 읽은, 정규화된 유효 측정값 1개.
 * 자체 서버(API-03)와 화면(window.onSensorReading)에 쓰인다.
 *
 * @property sensorId 공식 이름 ("sensor 07" 등)
 * @property co2Ppm 연구실 센서는 co2, 오픈소스 센서는 eCO2
 * @property deviceTimestamp 센서가 광고에 넣은 Unix 시각(초). 서버 measuredAt 에는 휴대전화 시각을 쓴다.
 * @property humidity 오픈소스 센서만 있음
 * @property macAddress 보조 정보
 */
data class SensorReading(
    val sensorId: String,
    val temperatureC: Double,
    val co2Ppm: Int,
    val deviceTimestamp: Long,
    val humidity: Double? = null,
    val rssi: Int? = null,
    val macAddress: String? = null
)

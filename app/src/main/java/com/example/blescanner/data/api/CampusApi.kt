package com.example.blescanner.data.api

/** 자체 서버 호출 결과 (docs/api-spec 공통 응답 {status, message, data}). */
sealed interface ApiResult<out T> {
    data class Success<T>(val data: T) : ApiResult<T>
    /**
     * 서버가 2xx 가 아닌 상태 코드로 응답함. API-03 에서 측정값이 모두 거부되면(422/404)
     * 서버가 data.rejectedMeasurements 로 거부 사유를 함께 보낸다.
     */
    data class HttpError(
        val code: Int,
        val message: String,
        val rejectedMeasurements: List<RejectedMeasurement> = emptyList()
    ) : ApiResult<Nothing>
    /** 쓸 수 있는 응답이 없음 (연결 실패, 시간 초과, 읽을 수 없는 본문). 재시도해도 안전하다. */
    data class NetworkError(val cause: Throwable) : ApiResult<Nothing>
}

/** API-01 센서 항목. 설치 위치를 모르면 좌표는 null. */
data class SensorInfo(
    val sensorId: String,
    val lat: Double?,
    val lon: Double?,
    val enabled: Boolean
)

/** API-05 현재 미션. */
data class MissionSnapshot(
    val missionId: String,
    val sensorIds: List<String>,
    val distinctCount: Int,
    val goal: Int,
    val state: String
) {
    val isCompleted: Boolean get() = state == STATE_COMPLETED

    companion object {
        const val STATE_COMPLETED = "completed"
    }
}

/** 자체 서버용 동기 클라이언트. 백그라운드 스레드에서 호출한다. */
interface CampusApi {
    /** API-01 GET /sensors */
    fun fetchSensors(): ApiResult<List<SensorInfo>>

    /** API-05 GET /mission/current */
    fun fetchCurrentMission(): ApiResult<MissionSnapshot>
}

package com.example.blescanner.collection

import com.example.blescanner.data.api.ApiResult
import com.example.blescanner.data.api.CampusApi
import com.example.blescanner.data.api.MissionSnapshot
import com.example.blescanner.data.api.SensorInfo
import com.example.blescanner.location.Coordinates
import com.example.blescanner.location.FiveSensorResult
import com.example.blescanner.location.FiveSensorSelector

/** API-03 의 `completion` 객체. */
data class MissionCompletion(val sensorIds: List<String>, val averageDistanceMeters: Double)

/** 서버가 알려 준 후보 수를 보고 다음에 할 일. */
sealed interface CompletionPlan {
    /** 설치 좌표가 있는 후보가 5개 미만. 계속 수집한다. */
    data class Wait(val eligibleCount: Int) : CompletionPlan
    /** 현재 미션은 서버에서 이미 완료됨. 다시 제출하지 않는다. */
    data object AlreadyCompleted : CompletionPlan
    data class Submit(val completion: MissionCompletion) : CompletionPlan
}

/**
 * 미션 완료 판단 (FR-14, B안). 수집 중 distinctCount 가 5 이상이 되어도 바로 제출하지 않고,
 * 수집을 끝낼 때 서버가 인정한 후보 전체로 한 번 판단한다. 서버는 인정 후보 전체 중 평균 거리가
 * 최대인 조합만 승인하므로, 후보가 5개보다 많으면 최대 조합을 고르고 정확히 5개면 그 5개를 그대로 쓴다.
 *
 * 거리는 API-01 의 설치 좌표만 사용한다 (FR-15). 휴대전화 GPS 는 쓰지 않는다.
 * 스레드 안전하지 않으므로 하나의 작업 스레드에서만 호출한다.
 */
class MissionTracker {
    private var completed = false
    private var submitted: MissionCompletion? = null

    val isCompleted: Boolean get() = completed

    /** 새 수집 세션은 새 미션일 수 있으므로 처음부터 다시 시작한다. */
    fun reset() {
        completed = false
        submitted = null
    }

    /** 완료되지 않았고 응답을 기다리는 완료 요청도 없어서 새로 준비할 수 있는지. */
    val canSubmit: Boolean get() = !completed && submitted == null

    /** 순수 선택 단계: 후보는 API-05, 좌표는 API-01 에서 온다. */
    fun plan(mission: MissionSnapshot, sensors: List<SensorInfo>): CompletionPlan {
        if (mission.isCompleted) {
            completed = true
            return CompletionPlan.AlreadyCompleted
        }
        val coordinates = eligibleCoordinates(mission.sensorIds, sensors)
        return when (val selection = FiveSensorSelector.select(coordinates)) {
            is FiveSensorResult.InsufficientSensors -> CompletionPlan.Wait(selection.count)
            is FiveSensorResult.Selection -> CompletionPlan.Submit(
                MissionCompletion(selection.sensorNames, selection.averageDistanceMeters)
            )
        }
    }

    /** 완료 요청을 API-03 으로 보내기로 함. 두 번째 요청을 만들지 않게 막는다. */
    fun markSubmitted(completion: MissionCompletion) {
        submitted = completion
    }

    /** 서버가 완료 요청을 승인함 (보상 지급). */
    fun markCompleted() {
        completed = true
    }

    /** 서버가 완료 요청을 거절함. 다음 수집 종료 때 새 데이터로 다시 준비할 수 있게 한다. */
    fun markRejected() {
        submitted = null
    }

    companion object {
        const val GOAL = 5

        /** 사용 가능하고 설치 좌표가 있는 후보만 남긴다. 나머지는 제외한다. */
        fun eligibleCoordinates(
            candidateIds: Collection<String>,
            sensors: List<SensorInfo>
        ): Map<String, Coordinates> {
            val byId = sensors.associateBy { it.sensorId }
            return candidateIds.distinct().mapNotNull { id ->
                val sensor = byId[id] ?: return@mapNotNull null
                val lat = sensor.lat ?: return@mapNotNull null
                val lon = sensor.lon ?: return@mapNotNull null
                if (!sensor.enabled || lat !in -90.0..90.0 || lon !in -180.0..180.0) {
                    return@mapNotNull null
                }
                id to Coordinates(lat, lon)
            }.toMap()
        }
    }
}

/** API-05 와 API-01 을 조회해 [CompletionPlan] 으로 바꾼다. 블로킹 호출. */
class MissionCompletionPlanner(
    private val api: CampusApi,
    private val tracker: MissionTracker
) {
    sealed interface Outcome {
        data class Planned(val plan: CompletionPlan) : Outcome
        data class Failed(val error: ApiResult<Nothing>) : Outcome
    }

    fun prepare(): Outcome {
        val mission = when (val result = api.fetchCurrentMission()) {
            is ApiResult.Success -> result.data
            is ApiResult.HttpError -> return Outcome.Failed(result)
            is ApiResult.NetworkError -> return Outcome.Failed(result)
        }
        if (mission.isCompleted) return Outcome.Planned(tracker.plan(mission, emptyList()))
        val candidateCount = mission.sensorIds.distinct().size
        if (candidateCount < MissionTracker.GOAL) return Outcome.Planned(CompletionPlan.Wait(candidateCount))
        // 서버는 미션별로 좌표를 고정하고 그 좌표로 D 를 검증하므로 API-01 을 지금 다시 읽는다.
        val sensors = when (val result = api.fetchSensors()) {
            is ApiResult.Success -> result.data
            is ApiResult.HttpError -> return Outcome.Failed(result)
            is ApiResult.NetworkError -> return Outcome.Failed(result)
        }
        return Outcome.Planned(tracker.plan(mission, sensors))
    }
}

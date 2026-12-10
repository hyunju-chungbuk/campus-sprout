package com.example.blescanner.collection

import com.example.blescanner.data.api.ApiResult
import com.example.blescanner.data.api.CampusApi

/** API-03 완료 요청의 결과. */
enum class CompletionResult {
    /** 서버가 승인함 (2xx). */
    ACCEPTED,
    /** 서버가 거절함 (4xx). 다시 보내지 않는다. */
    REJECTED,
    /** 네트워크 오류·5xx. 같은 batchId 로 나중에 다시 보낸다. */
    RETRY_LATER
}

/**
 * 완료 요청 `{"batchId":..,"measurements":[],"completion":{..}}` 을 실제로 보내는 쪽.
 * feature/ble 의 서버 백엔드가 구현한다. 같은 [MissionCompletion] 을 다시 보내면
 * 같은 batchId 를 써야 한다 (NFR-06).
 */
fun interface CompletionSender {
    fun send(completion: MissionCompletion): CompletionResult
}

/** [MissionCompletionFlow] 한 단계의 결과. */
sealed interface MissionOutcome {
    /** 보낼 완료 요청이 없음. */
    data object Waiting : MissionOutcome
    /** 설치 좌표가 있는 후보가 5개 미만이라 완료 요청을 보내지 않음. setNotice 로 진행 상황을 알린다. */
    data class NotEnough(val collected: Int, val goal: Int) : MissionOutcome
    /** 서버가 이번 완료 요청을 승인함. 이때만 window.onMissionCompleted() 를 부른다. */
    data object Completed : MissionOutcome
    /** 이미 완료된 미션 (이전 세션 등). 다시 알리지 않는다. */
    data object AlreadyCompleted : MissionOutcome
    /** 서버가 완료 요청을 거절함. 다시 보내지 않는다. */
    data object Rejected : MissionOutcome
    /** 완료 요청 전송이 미뤄짐. 같은 요청을 [MissionCompletionFlow.retryPending] 으로 다시 보낸다. */
    data object RetryLater : MissionOutcome
    /** API-05/API-01 조회 실패. */
    data class LookupFailed(val error: ApiResult<Nothing>) : MissionOutcome
}

/**
 * 미션 완료 흐름 (FR-14~16, SD-03, B안):
 * 수집 중에는 distinctCount 가 5 이상이 되어도 완료 요청을 보내지 않는다. 사용자가 수집을 끝내면
 * 백엔드가 남은 배치를 모두 보낸 뒤 [finish] 를 부른다:
 * API-05 후보 + API-01 설치 좌표 → 최대 평균 거리 5개 선택([com.example.blescanner.location.FiveSensorSelector])
 * → [CompletionSender] 로 API-03 완료 요청 → 서버 승인 시 [MissionOutcome.Completed]. 그다음 백엔드가 API-04 로
 * 세션을 닫는다. 후보가 5개 미만이면 완료 요청 없이 [MissionOutcome.NotEnough] 를 돌려준다.
 *
 * 블로킹 호출이며 백엔드의 작업 스레드 하나에서만 사용한다.
 */
class MissionCompletionFlow(
    api: CampusApi,
    private val sender: CompletionSender,
    private val tracker: MissionTracker = MissionTracker()
) {
    private val planner = MissionCompletionPlanner(api, tracker)
    private var pending: MissionCompletion? = null

    /** 아직 서버 응답을 받지 못한 완료 요청이 있는지. */
    val hasPending: Boolean get() = pending != null

    /** 새 수집 세션을 시작할 때 호출한다. */
    fun reset() {
        tracker.reset()
        pending = null
    }

    /** 수집 종료 시, 남은 측정값 배치를 다 보낸 뒤 한 번 호출한다. */
    fun finish(onSubmitting: () -> Unit = {}): MissionOutcome {
        if (pending != null) {
            onSubmitting()
            return sendPending()
        }
        if (tracker.isCompleted) return MissionOutcome.AlreadyCompleted
        if (!tracker.canSubmit) return MissionOutcome.Waiting

        val outcome = planner.prepare()
        if (outcome is MissionCompletionPlanner.Outcome.Failed) return MissionOutcome.LookupFailed(outcome.error)
        return when (val plan = (outcome as MissionCompletionPlanner.Outcome.Planned).plan) {
            is CompletionPlan.Wait -> MissionOutcome.NotEnough(plan.eligibleCount, MissionTracker.GOAL)
            CompletionPlan.AlreadyCompleted -> MissionOutcome.AlreadyCompleted
            is CompletionPlan.Submit -> {
                tracker.markSubmitted(plan.completion)
                pending = plan.completion
                onSubmitting()
                sendPending()
            }
        }
    }

    /** 미뤄진 완료 요청이 있으면 같은 요청을 다시 보낸다 (종료 flush 중 재시도). */
    fun retryPending(): MissionOutcome =
        if (pending != null) sendPending() else MissionOutcome.Waiting

    private fun sendPending(): MissionOutcome {
        val completion = pending ?: return MissionOutcome.Waiting
        return when (sender.send(completion)) {
            CompletionResult.ACCEPTED -> {
                pending = null
                tracker.markCompleted()
                MissionOutcome.Completed
            }
            CompletionResult.REJECTED -> {
                pending = null
                tracker.markRejected()
                MissionOutcome.Rejected
            }
            CompletionResult.RETRY_LATER -> MissionOutcome.RetryLater
        }
    }
}

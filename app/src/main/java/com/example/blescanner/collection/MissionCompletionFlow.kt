package com.example.blescanner.collection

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
    /** 아직 완료 조건이 아님. */
    data object Waiting : MissionOutcome
    /** 서버가 이번 완료 요청을 승인함. 이때만 window.onMissionCompleted() 를 부른다. */
    data object Completed : MissionOutcome
    /** 이미 완료된 미션 (이전 세션 등). 다시 알리지 않는다. */
    data object AlreadyCompleted : MissionOutcome
    /** 서버가 완료 요청을 거절함. 다음 측정값 응답에서 다시 준비한다. */
    data object Rejected : MissionOutcome
    /** 완료 요청 전송이 미뤄짐. 다음 주기에 같은 요청을 다시 보낸다. */
    data object RetryLater : MissionOutcome
    /** API-05/API-01 조회 실패. 다음 측정값 응답에서 다시 시도한다. */
    data object LookupFailed : MissionOutcome
}

/**
 * 미션 완료 흐름 (FR-14~16):
 * API-03 응답의 distinctCount ≥ 5 → API-05 후보 + API-01 설치 좌표 → 최대 평균 거리 5개 선택
 * → [CompletionSender] 로 API-03 완료 요청 → 서버 승인 시 [MissionOutcome.Completed].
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

    /** API-03 측정값 요청이 성공할 때마다 응답의 distinctCount 로 호출한다. */
    fun onDistinctCount(distinctCount: Int): MissionOutcome {
        if (pending != null) return sendPending()
        if (tracker.isCompleted) return MissionOutcome.AlreadyCompleted
        if (!tracker.shouldPrepare(distinctCount)) return MissionOutcome.Waiting

        val outcome = planner.prepare()
        if (outcome is MissionCompletionPlanner.Outcome.Failed) return MissionOutcome.LookupFailed
        return when (val plan = (outcome as MissionCompletionPlanner.Outcome.Planned).plan) {
            is CompletionPlan.Wait -> MissionOutcome.Waiting
            CompletionPlan.AlreadyCompleted -> MissionOutcome.AlreadyCompleted
            is CompletionPlan.Submit -> {
                tracker.markSubmitted(plan.completion)
                pending = plan.completion
                sendPending()
            }
        }
    }

    /** 미뤄진 완료 요청이 있으면 다시 보낸다 (주기마다, 수집 종료 시 flush). */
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

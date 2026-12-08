package com.example.blescanner.collection

import com.example.blescanner.SensorReading
import com.example.blescanner.data.KeyValueStore
import com.example.blescanner.data.api.ApiResult
import com.example.blescanner.data.api.BatchJson
import com.example.blescanner.data.api.CampusApi
import com.example.blescanner.data.api.CollectionApi
import com.example.blescanner.data.api.RejectedMeasurement
import com.example.blescanner.data.api.SensorInfo
import com.example.blescanner.data.api.TimedReading
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** 백엔드 작업을 순서대로 실행하는 단일 작업 스레드. */
interface BackendWorker {
    fun execute(task: Runnable)
    /** [periodMillis] 마다 반복한다. 반환값을 호출하면 반복을 멈춘다. */
    fun repeat(periodMillis: Long, task: Runnable): () -> Unit
}

/** 실제 앱용 [BackendWorker]. 작업 중 예외가 나도 반복이 멈추지 않게 감싼다. */
class ExecutorBackendWorker(
    private val log: (String) -> Unit = {},
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
) : BackendWorker {
    override fun execute(task: Runnable) {
        executor.execute(safe(task))
    }

    override fun repeat(periodMillis: Long, task: Runnable): () -> Unit {
        val future = executor.scheduleWithFixedDelay(safe(task), periodMillis, periodMillis, TimeUnit.MILLISECONDS)
        return { future.cancel(false) }
    }

    /** 이미 넣은 작업(종료 flush 등)은 끝까지 실행하고 새 작업은 받지 않는다. */
    fun shutdown() = executor.shutdown()

    private fun safe(task: Runnable) = Runnable {
        try {
            task.run()
        } catch (error: RuntimeException) {
            log("백엔드 작업 실패: $error")
        }
    }
}

/**
 * 자체 서버와의 수집 1회 (FR-04, FR-05, NFR-06).
 *
 * - 세션을 만들기 전에 API-01 을 호출한다. 서버는 이때 공용 지도에서 센서 목록과 설치 좌표를 등록하므로,
 *   이 호출이 없으면 측정값이 "등록되지 않은 센서"로 거절된다 (FR-01). 받은 목록에 없거나 사용 불가인
 *   센서의 측정값은 배치에서 뺀다.
 * - API-02 로 세션을 만든다. 409(이미 수집 중)이면 저장해 둔 sessionId 를 API-04 로 닫고 다시 만든다.
 * - 10초마다 센서별 마지막 측정값 1개씩을 API-03 배치로 보낸다. measuredAt 은 [MeasuredAtPolicy] 로
 *   센서 시각 또는 휴대전화 시각(UTC)을 고르고, 같은 센서 시각은 다시 보내지 않는다.
 *   batchId 는 UUID. 네트워크 오류·5xx 면 같은 batchId·같은 본문으로 다시 보내고, 4xx 면 버리고
 *   SERVER_ERROR 를 알린다.
 * - 응답의 rejectedMeasurements 는 (sensorId, 사유)로 로그에 남기고 센다. 배치 전체가 거부되면(422/404 +
 *   rejectedMeasurements) 다시 보내지 않고 "일부 측정값이 거부됐어요" 를 알린다.
 * - 응답의 distinctCount 가 늘면 진행 상황만 알린다. 5 이상이 되어도 완료 요청은 보내지 않는다 (B안).
 * - 수집 종료 시: 남은 배치를 보냄 → [MissionCompletionFlow.finish] (API-05 후보 + API-01 좌표 →
 *   최대 평균 거리 5개 → API-03 완료 요청) → API-04 로 세션을 닫는다. 후보가 5개 미만이면
 *   완료 요청 없이 진행 상황(N/5)을 알린다.
 *
 * [record] 만 메인 스레드에서 호출되고, 나머지 상태는 [worker] 스레드에서만 다룬다.
 */
class ServerCollectionBackend(
    private val api: CollectionApi,
    private val campusApi: CampusApi,
    private val sessionStore: KeyValueStore,
    private val worker: BackendWorker,
    private val main: (Runnable) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newBatchId: () -> String = { UUID.randomUUID().toString() },
    private val log: (String) -> Unit = {}
) : CollectionBackend, CompletionSender {

    private class PendingBatch(val batchId: String, val body: String)
    /** 휴대전화가 측정값을 받은 시각 + 측정값. measuredAt 은 배치를 만들 때 고른다. */
    private data class Received(val reading: SensorReading, val receivedAtMillis: Long)
    private class PendingCompletion(val completion: MissionCompletion, val batchId: String, val body: String)

    private val flow = MissionCompletionFlow(campusApi, this)

    private val lock = Any()
    /** 센서별 마지막 측정값. 다음 배치에 들어간다. */
    private val latest = LinkedHashMap<String, Received>()
    @Volatile private var accepting = false
    @Volatile private var closingSession = false

    override val sessionCloseState: SessionCloseState
        get() = when {
            closingSession -> SessionCloseState.CLOSING
            storedSessionId() != null -> SessionCloseState.RETRY
            else -> SessionCloseState.CLOSED
        }
    /** 메인 스레드(start/stop)에서만 다룬다. */
    private var stopRepeat: (() -> Unit)? = null

    // ---- 작업 스레드 전용 ----
    private var listener: CollectionBackend.Listener? = null
    private var sessionId: String? = null
    private var pendingBatch: PendingBatch? = null
    private var pendingCompletion: PendingCompletion? = null
    private var serverError = false
    /** API-01 로 받은 사용 가능한 센서 ID. 조회에 실패하면 null (거르지 않음). */
    private var registeredSensors: Set<String>? = null
    /** 마지막으로 알린 distinctCount. 늘었을 때만 다시 알린다. */
    private var reportedDistinctCount = 0
    /** 휴대전화 기준 세션 시작 시각 (API-02 성공). [MeasuredAtPolicy] 에 쓴다. */
    private var sessionStartMillis: Long? = null
    /** 센서별로 마지막에 보낸 센서 시각 measuredAt. 같은 관측을 다시 보내면 서버가 duplicate_observation 으로 거부한다. */
    private val lastSentMeasuredAt = HashMap<String, Long>()
    /** 이번 세션에서 서버가 거부한 측정값 수. */
    private var rejectedCount = 0
    /** 전체 거부 안내를 이미 보였는지. 측정값이 다시 받아들여지면 초기화한다. */
    private var rejectionNoticeShown = false

    /** 테스트용: 이번 세션에서 거부된 측정값 수. */
    internal val rejectedMeasurementCount: Int get() = rejectedCount

    override fun start(listener: CollectionBackend.Listener) {
        accepting = true
        synchronized(lock) { latest.clear() }
        stopRepeat?.invoke()
        worker.execute {
            this.listener = listener
            sessionId = null
            pendingBatch = null
            pendingCompletion = null
            serverError = false
            registeredSensors = null
            reportedDistinctCount = 0
            sessionStartMillis = null
            lastSentMeasuredAt.clear()
            rejectedCount = 0
            rejectionNoticeShown = false
            flow.reset()
            openSession()
        }
        stopRepeat = worker.repeat(BATCH_INTERVAL_MILLIS) { tick() }
    }

    override fun refreshRegisteredSensors(listener: CollectionBackend.Listener) {
        worker.execute { fetchRegisteredSensors(listener) }
    }

    override fun stop() = scheduleClose()

    override fun retryClose(listener: CollectionBackend.Listener) = scheduleClose(listener)

    private fun scheduleClose(retryListener: CollectionBackend.Listener? = null) {
        if (closingSession) return
        closingSession = true
        accepting = false
        stopRepeat?.invoke()
        stopRepeat = null
        worker.execute {
            if (retryListener != null) listener = retryListener
            flushAndClose()
        }
    }

    /** 정규화된 유효 측정값. 센서별로 마지막 값만 남긴다. */
    override fun record(reading: SensorReading) {
        if (!accepting) return
        synchronized(lock) { latest[reading.sensorId] = Received(reading, clock()) }
    }

    // ---- 아래는 작업 스레드에서만 호출 ----

    /** 10초 주기 작업. */
    internal fun tick() {
        if (sessionId == null) {
            openSession()
            return
        }
        sendMeasurements()
    }

    /** API-01 로 센서를 등록·갱신한 뒤 API-02. 409 면 저장된 세션을 닫고 한 번 더 시도한다. */
    internal fun openSession() {
        fetchRegisteredSensors(listener)?.let { sensors ->
            registeredSensors = sensors.filter { it.enabled }.map { it.sensorId }.toSet()
        }
        when (val result = api.startSession()) {
            is ApiResult.Success -> onSessionOpened(result.data)
            is ApiResult.NetworkError -> reportError("API-02 네트워크 오류: ${result.cause}")
            is ApiResult.HttpError -> when {
                result.code == 409 -> recoverConflict()
                result.code >= 500 -> reportError("API-02 ${result.code} ${result.message}")
                else -> startFailed("API-02 ${result.code} ${result.message}")
            }
        }
    }

    private fun fetchRegisteredSensors(target: CollectionBackend.Listener?): List<SensorInfo>? {
        val result = campusApi.fetchSensors()
        when (result) {
            is ApiResult.Success -> log("API-01 센서 ${result.data.size}개 조회")
            is ApiResult.HttpError -> log("API-01 ${result.code} ${result.message}")
            is ApiResult.NetworkError -> log("API-01 네트워크 오류: ${result.cause}")
        }
        val sensors = (result as? ApiResult.Success)?.data
        main { target?.onRegisteredSensors(sensors) }
        return sensors
    }

    private fun recoverConflict() {
        val stale = storedSessionId()
        if (stale == null) {
            startFailed("API-02 409: 닫을 세션 ID 가 없음")
            return
        }
        log("API-02 409: 이전 세션 $stale 을 닫고 다시 시작")
        if (!confirmSessionClose(stale)) return
        when (val retry = api.startSession()) {
            is ApiResult.Success -> onSessionOpened(retry.data)
            is ApiResult.NetworkError -> reportError("API-02 네트워크 오류: ${retry.cause}")
            is ApiResult.HttpError ->
                if (retry.code >= 500) reportError("API-02 ${retry.code} ${retry.message}")
                else startFailed("API-02 재시도 ${retry.code} ${retry.message}")
        }
    }

    private fun onSessionOpened(id: String) {
        sessionId = id
        sessionStartMillis = clock()
        sessionStore.putString(SESSION_KEY, id)
        log("API-02 세션 시작 $id")
        reportRecovered()
    }

    /** API-03 측정값 배치 1개를 보낸다 (재전송 대기 중인 배치가 있으면 그것부터). */
    internal fun sendMeasurements() {
        val session = sessionId ?: return
        val batch = pendingBatch ?: takeSnapshot()?.let { readings ->
            val id = newBatchId()
            PendingBatch(id, BatchJson.measurements(id, readings))
        }
        if (batch == null) return
        pendingBatch = batch
        when (val result = api.sendBatch(session, batch.body)) {
            is ApiResult.Success -> {
                pendingBatch = null
                log("API-03 ${batch.batchId} 전송 성공 (accepted=${result.data.accepted}, " +
                    "rejected=${result.data.rejected}, distinctCount=${result.data.distinctCount})")
                reportDelivery(BatchDelivery(batch.batchId, BatchDeliveryStatus.SENT, result.data.accepted, result.data.rejected))
                logRejections(batch.batchId, result.data.rejectedMeasurements)
                if (result.data.accepted > 0) rejectionNoticeShown = false
                reportRecovered()
                reportProgress(result.data.distinctCount)
            }
            is ApiResult.NetworkError -> {
                reportDelivery(BatchDelivery(batch.batchId, BatchDeliveryStatus.RETRY))
                reportError("API-03 ${batch.batchId} 네트워크 오류, 재전송 예정: ${result.cause}")
            }
            is ApiResult.HttpError -> if (result.code >= 500) {
                reportDelivery(BatchDelivery(batch.batchId, BatchDeliveryStatus.RETRY))
                reportError("API-03 ${batch.batchId} ${result.code}, 재전송 예정")
            } else if (result.rejectedMeasurements.isNotEmpty()) {
                // 서버는 정상: 보낸 측정값이 모두 거부됨. 같은 내용을 다시 보내도 또 거부되므로 버린다.
                pendingBatch = null
                log("API-03 ${batch.batchId} ${result.code} ${result.message}: 측정값 전체 거부, 배치 폐기")
                reportDelivery(BatchDelivery(batch.batchId, BatchDeliveryStatus.REJECTED, 0, result.rejectedMeasurements.size))
                logRejections(batch.batchId, result.rejectedMeasurements)
                reportRecovered()
                notifyAllRejected()
            } else {
                pendingBatch = null
                if ((result.code == 404 || result.code == 409) && SESSION_WORD in result.message) {
                    // 서버에서 세션이 없어지거나 닫힘: 다음 주기에 새로 만든다.
                    sessionId = null
                }
                reportDelivery(BatchDelivery(batch.batchId, BatchDeliveryStatus.FAILED))
                reportError("API-03 ${batch.batchId} ${result.code} ${result.message}, 배치 폐기")
            }
        }
    }

    /** [CompletionSender]: API-03 완료 요청. 같은 completion 은 같은 batchId·본문으로 다시 보낸다. */
    override fun send(completion: MissionCompletion): CompletionResult {
        val session = sessionId ?: return CompletionResult.RETRY_LATER
        val pending = pendingCompletion?.takeIf { it.completion == completion }
            ?: newBatchId().let { id -> PendingCompletion(completion, id, BatchJson.completion(id, completion)) }
        pendingCompletion = pending
        return when (val result = api.sendBatch(session, pending.body)) {
            is ApiResult.Success -> {
                pendingCompletion = null
                log("API-03 완료 요청 ${pending.batchId} 승인 (D=${completion.averageDistanceMeters})")
                CompletionResult.ACCEPTED
            }
            is ApiResult.NetworkError -> CompletionResult.RETRY_LATER
            is ApiResult.HttpError -> if (result.code >= 500) {
                CompletionResult.RETRY_LATER
            } else {
                pendingCompletion = null
                log("API-03 완료 요청 ${pending.batchId} 거절: ${result.code} ${result.message}")
                CompletionResult.REJECTED
            }
        }
    }

    private fun reportDelivery(delivery: BatchDelivery) {
        val target = listener
        main { target?.onBatchDelivery(delivery) }
    }

    private fun logRejections(batchId: String, rejections: List<RejectedMeasurement>) {
        if (rejections.isEmpty()) return
        rejectedCount += rejections.size
        for (rejection in rejections) {
            log("API-03 $batchId 거부: sensorId=${rejection.sensorId ?: "?"}, 사유=${rejection.reason}")
        }
        log("API-03 이번 세션 거부 누적 ${rejectedCount}개")
    }

    private fun notifyAllRejected() {
        if (rejectionNoticeShown) return
        rejectionNoticeShown = true
        val target = listener
        main { target?.onMeasurementsRejected() }
    }

    /** 수집 중 진행 상황: 서버가 인정한 후보 수가 늘었을 때만 알린다. */
    private fun reportProgress(distinctCount: Int) {
        if (distinctCount <= reportedDistinctCount) return
        reportedDistinctCount = distinctCount
        val target = listener
        main { target?.onMissionProgress(distinctCount, MissionTracker.GOAL) }
    }

    /** 수집 종료 시 완료 판단: 미뤄지면 같은 요청을 [FLUSH_ATTEMPTS] 번까지 다시 보낸다. */
    private fun finishMission(): Boolean {
        var outcome = flow.finish()
        var attempt = 1
        while (outcome == MissionOutcome.RetryLater && attempt < FLUSH_ATTEMPTS && sessionId != null) {
            outcome = flow.retryPending()
            attempt++
        }
        when (outcome) {
            MissionOutcome.Completed -> {
                val target = listener
                main { target?.onMissionCompleted() }
            }
            is MissionOutcome.NotEnough -> {
                log("후보 ${outcome.collected}/${outcome.goal}개: 완료 요청을 보내지 않음")
                val target = listener
                main { target?.onMissionProgress(outcome.collected, outcome.goal) }
            }
            MissionOutcome.Rejected -> reportError("미션 완료 요청이 거절됨")
            MissionOutcome.RetryLater -> reportError("미션 완료 요청을 보내지 못함")
            MissionOutcome.LookupFailed -> reportError("API-05/API-01 조회 실패: 완료 요청을 보내지 못함")
            MissionOutcome.Waiting, MissionOutcome.AlreadyCompleted -> Unit
        }
        return outcome != MissionOutcome.RetryLater && outcome != MissionOutcome.LookupFailed
    }

    /** 수집 종료: 남은 배치 flush → 완료 판단·요청 → API-04. */
    private fun flushAndClose() {
        val target = listener
        try {
            val session = sessionId ?: storedSessionId()
            if (sessionId != null) {
                for (attempt in 1..FLUSH_ATTEMPTS) {
                    if (pendingBatch == null && !hasReadings()) break
                    sendMeasurements()
                    if (sessionId == null) break
                }
                if (sessionId != null) {
                    if (pendingBatch != null || hasReadings() || !finishMission()) return
                }
            }
            if (session != null && !confirmSessionClose(session)) return
            sessionId = null
            pendingBatch = null
            pendingCompletion = null
            listener = null
            synchronized(lock) { latest.clear() }
        } finally {
            closingSession = false
            main { target?.onSessionCloseFinished() }
        }
    }

    /** API-04 가 세션 종료, 미존재 또는 이미 종료됨을 확인한 경우만 저장 ID 를 지운다. */
    private fun confirmSessionClose(session: String): Boolean {
        when (val result = api.closeSession(session)) {
            is ApiResult.Success -> Unit
            is ApiResult.HttpError -> if (result.code != 404 && result.code != 409) {
                reportError("API-04 ${result.code} ${result.message}")
                return false
            }
            is ApiResult.NetworkError -> {
                reportError("API-04 네트워크 오류: ${result.cause}")
                return false
            }
        }
        clearStoredSession()
        log("API-04 세션 종료 확인 $session")
        return true
    }

    /**
     * 센서별 마지막 측정값(받은 시각 포함)을 배치용으로 바꾼다: 등록된 센서만 남기고, measuredAt 을 고르고,
     * 이미 보낸 (센서, 시각) 은 뺀다. 어느 시각을 썼는지 로그에 남긴다.
     */
    private fun takeSnapshot(): List<TimedReading>? {
        val received = synchronized(lock) { latest.values.toList().also { latest.clear() } }
        val known = registeredSensors
        val usable = if (known == null) received else received.filter { it.reading.sensorId in known }
        val notes = ArrayList<String>()
        val readings = usable.mapNotNull { (reading, receivedAt) ->
            val choice = MeasuredAtPolicy.choose(reading.deviceTimestamp, receivedAt, sessionStartMillis)
            val id = reading.sensorId
            notes += if (choice.source == MeasuredAtPolicy.Source.SENSOR) {
                // 센서가 같은 광고를 다시 보낸 것: 서버가 duplicate_observation 으로 거부하므로 보내지 않는다.
                if (lastSentMeasuredAt[id] == choice.millis) {
                    notes += "$id=같은 센서 시각 생략"
                    return@mapNotNull null
                }
                lastSentMeasuredAt[id] = choice.millis
                "$id=${choice.source.label}"
            } else {
                "$id=${choice.source.label}(센서 차이 ${choice.sensorSkewMillis / 1000}초)"
            }
            TimedReading(reading, choice.millis)
        }
        if (notes.isNotEmpty()) log("measuredAt: ${notes.joinToString(", ")}")
        return readings.ifEmpty { null }
    }

    private fun hasReadings(): Boolean = synchronized(lock) { latest.isNotEmpty() }

    private fun storedSessionId(): String? = sessionStore.getString(SESSION_KEY)?.takeIf { it.isNotBlank() }

    private fun clearStoredSession() = sessionStore.putString(SESSION_KEY, "")

    private fun reportError(message: String) {
        log(message)
        if (serverError) return
        serverError = true
        val target = listener
        main { target?.onServerError() }
    }

    private fun reportRecovered() {
        if (!serverError) return
        serverError = false
        val target = listener
        main { target?.onServerRecovered() }
    }

    private fun startFailed(message: String) {
        log(message)
        val target = listener
        main { target?.onStartFailed() }
    }

    companion object {
        const val BATCH_INTERVAL_MILLIS = 10_000L
        const val FLUSH_ATTEMPTS = 3
        private const val SESSION_KEY = "collection_session_id"
        private const val SESSION_WORD = "세션"
    }
}

package com.example.blescanner.collection

import com.example.blescanner.SensorReading
import com.example.blescanner.bridge.CollectionError
import com.example.blescanner.bridge.CollectionPhase
import com.example.blescanner.bridge.CollectionState
import com.example.blescanner.bridge.JsCallbacks
import com.example.blescanner.bridge.JsSink
import com.example.blescanner.bridge.Notices
import com.example.blescanner.bridge.VisitWireStatus
import com.example.blescanner.data.api.SensorInfo
import com.example.blescanner.location.SensorObservation
import com.example.blescanner.location.VisitCoordinator
import com.example.blescanner.location.VisitStatus

/** 컨트롤러가 보는 BLE 스캔 (SensorBleClient 가 구현). */
interface SensorScanner {
    var onObservation: ((SensorObservation) -> Unit)?
    /** 정규화된 유효 측정값 (공용 BLE 포맷). */
    var onReading: ((SensorReading) -> Unit)?
    var onScanFailed: (() -> Unit)?
    val isScanning: Boolean
    fun setDiagnosticListener(listener: ((BleAdvertisementDiagnostic) -> Unit)?) {}
    fun startScan(): Boolean
    fun stopScan()
}

/** 메인 스레드 지연 실행 (Android 는 Handler, 테스트는 수동 시계). */
interface Scheduler {
    fun postDelayed(delayMillis: Long, task: Runnable)
    fun cancel(task: Runnable)
}

enum class SessionCloseState(val wire: String) {
    CLOSED("closed"), OPEN("open"), CLOSING("closing"), RETRY("retry")
}

/** 수집 1회의 서버 쪽 처리 (세션, 배치, 완료 요청). */
interface CollectionBackend {
    fun start(listener: Listener)
    fun refreshRegisteredSensors(listener: Listener) {}
    /**
     * 남은 배치를 보내고, API-05·API-01 로 고른 5개로 완료 요청(API-03)을 보낸 뒤 세션을 닫는다(API-04).
     * 호출한 쪽을 막으면 안 된다.
     */
    fun stop()
    val sessionCloseState: SessionCloseState get() = SessionCloseState.CLOSED
    fun retryClose(listener: Listener) = stop()
    /** 수집 중 받은 유효 측정값. 메인 스레드에서 호출된다. */
    fun record(reading: SensorReading)

    interface Listener {
        /** 콜백은 메인 스레드에서 호출된다. */
        fun onServerError()
        fun onServerRecovered()
        /** 세션을 만들 수 없어 수집을 계속할 수 없음. */
        fun onStartFailed()
        /** 서버가 API-03 완료 요청을 승인함. */
        fun onMissionCompleted()
        /** API-04 시도를 마치고 종료 상태를 다시 조회할 수 있음. */
        fun onSessionCloseFinished() {}
        /**
         * 미션 진행 상황: 서버가 인정한 후보 [collected] 개 / [goal] 개.
         * 수집 중 후보가 늘었을 때와, 수집 종료 시 후보가 모자라 완료 요청을 보내지 않았을 때 호출된다.
         */
        fun onMissionProgress(collected: Int, goal: Int)
        /** API-03 배치의 측정값이 모두 거부됨 (다시 보내지 않음). */
        fun onMeasurementsRejected()
        fun onRegisteredSensors(sensors: List<SensorInfo>?) {}
        fun onBatchDelivery(delivery: BatchDelivery) {}
        fun onCloseProgress(progress: CloseProgress?) {}
    }
}

/**
 * 화면과 상관없이 수집 1회를 관리한다. Activity 의 ViewModel 과 수명이 같아서
 * WebView 페이지 이동이나 화면 회전 중에도 수집이 이어지고, Activity 가 끝나면(앱 종료)
 * [shutdown] 으로 멈춘다 (NFR-01, NFR-02). 모든 메서드는 메인 스레드에서 호출한다.
 */
class CollectionController(
    private val scanner: SensorScanner,
    private val visits: VisitCoordinator,
    private val scheduler: Scheduler,
    private val backend: CollectionBackend? = null,
    private val noSensorTimeoutMillis: Long = NO_SENSOR_TIMEOUT_MILLIS
) {
    /** WebView 가 붙을 때마다 바뀐다. 붙은 페이지가 없으면 null. */
    @Volatile var js: JsSink? = null

    @Volatile var state: CollectionState = CollectionState.IDLE
        private set

    @Volatile var report = CollectionReport()
        private set

    private var lastVisit: VisitWireStatus? = null
    /** start() 시작부터 로컬 정지까지 true. start 도중 오는 콜백도 받기 위함. */
    private var active = false
    private var serverError = false
    private var sensorSeen = false
    private var advertisements = 0
    private var parsedAdvertisements = 0
    private val parseFailures = linkedMapOf<String, Int>()
    private val recentAdvertisements = linkedSetOf<BleAdvertisementDiagnostic>()
    private var blePublishQueued = false
    private val blePublish = Runnable { publishBleDiagnostics() }

    private val visitTick = object : Runnable {
        override fun run() {
            if (visits.tick()) scheduler.postDelayed(VISIT_TICK_MILLIS, this)
        }
    }
    private val noSensorCheck = Runnable {
        if (state.phase == CollectionPhase.COLLECTING && !sensorSeen) publishError(CollectionError.NO_SENSOR)
    }

    private val backendListener = object : CollectionBackend.Listener {
        override fun onServerError() {
            serverError = true
            if (state.phase == CollectionPhase.COLLECTING) publishError(CollectionError.SERVER_ERROR)
        }

        override fun onServerRecovered() {
            serverError = false
            if (state.phase == CollectionPhase.COLLECTING && state.error == CollectionError.SERVER_ERROR) {
                publish(CollectionState(CollectionPhase.COLLECTING))
            }
        }

        override fun onStartFailed() {
            if (isCollecting) stop(CollectionError.SERVER_ERROR)
        }

        override fun onMissionCompleted() {
            run(JsCallbacks.missionCompletedScript())
            run(JsCallbacks.setNoticeScript(Notices.MISSION_COMPLETED))
        }

        override fun onSessionCloseFinished() {
            publish(state)
        }

        override fun onMissionProgress(collected: Int, goal: Int) {
            run(JsCallbacks.setNoticeScript(Notices.sensorsCollected(collected, goal)))
        }

        override fun onMeasurementsRejected() {
            run(JsCallbacks.setNoticeScript(Notices.MEASUREMENTS_REJECTED))
        }

        override fun onRegisteredSensors(sensors: List<SensorInfo>?) {
            publishReport(report.copy(sensors = sensors?.toList() ?: report.sensors, sensorLookupFailed = sensors == null))
        }

        override fun onCloseProgress(progress: CloseProgress?) {
            publishReport(report.copy(close = progress))
        }

        override fun onBatchDelivery(delivery: BatchDelivery) {
            val previous = report.batches.filterNot { it.batchId == delivery.batchId }
            publishReport(report.copy(batches = (listOf(delivery) + previous).take(RECENT_BATCH_LIMIT)))
        }
    }

    init {
        scanner.onObservation = ::onObservation
        scanner.onReading = ::onReading
        scanner.setDiagnosticListener(::onBleAdvertisement)
        scanner.onScanFailed = { if (state.phase == CollectionPhase.COLLECTING) stop(CollectionError.BLUETOOTH_OFF) }
    }

    val isCollecting: Boolean get() = state.phase == CollectionPhase.COLLECTING
    val sessionCloseState: SessionCloseState
        get() = if (isCollecting) SessionCloseState.OPEN else backend?.sessionCloseState ?: SessionCloseState.CLOSED

    /** BLE + 위치 + 서버 세션을 시작한다. 권한과 블루투스는 미리 확인되어 있어야 한다. */
    fun start() {
        if (sessionCloseState != SessionCloseState.CLOSED) {
            publish(state) // 새로 붙은 페이지가 현재 상태를 따라잡게 한다
            return
        }
        sensorSeen = false
        serverError = false
        lastVisit = null
        advertisements = 0
        parsedAdvertisements = 0
        parseFailures.clear()
        recentAdvertisements.clear()
        active = true
        // 스캐너가 광고를 전달하기 전에 위치 세션의 시계를 먼저 시작한다.
        visits.start()
        if (!scanner.startScan()) {
            active = false
            visits.stop()
            publish(CollectionState(CollectionPhase.IDLE, CollectionError.BLUETOOTH_OFF), forceNotice = true)
            return
        }
        publishReport(report.copy(batches = emptyList(), ble = null, close = null))
        publish(CollectionState(CollectionPhase.COLLECTING))
        scheduler.cancel(visitTick)
        scheduler.postDelayed(VISIT_TICK_MILLIS, visitTick)
        scheduler.cancel(noSensorCheck)
        scheduler.postDelayed(noSensorTimeoutMillis, noSensorCheck)
        backend?.start(backendListener)
    }

    fun refreshRegisteredSensors() {
        backend?.refreshRegisteredSensors(backendListener)
    }

    /** 사용자 정지: 로컬 스캔은 바로 끝나고, 백엔드는 백그라운드에서 flush → 완료 요청 → 세션 종료를 한다. */
    fun stop(error: CollectionError? = null) {
        if (!isCollecting) {
            if (error != null) {
                publish(CollectionState(CollectionPhase.IDLE, error), forceNotice = true)
            } else if (sessionCloseState == SessionCloseState.RETRY) {
                backend?.retryClose(backendListener)
                publish(state)
            }
            return
        }
        backend?.stop()
        stopLocal(error)
    }

    /** 시작 전에 발견한 문제 (권한 거부, 블루투스 꺼짐) 를 알린다. */
    fun reportStartError(error: CollectionError) {
        if (!isCollecting) publish(CollectionState(CollectionPhase.IDLE, error), forceNotice = true)
    }

    /** 앱 종료 (Activity 가 finishing). */
    fun shutdown() {
        stop()
        js = null
        scanner.setDiagnosticListener(null)
    }

    /**
     * BLE 모듈이 정규화된 유효 측정값마다 호출한다: 화면(onSensorReading)과 서버 배치로 보낸다.
     * 온도 0 오류(opensrc3·4)인 값은 화면에 0°C 가 보이지 않게 onSensorReading 을 건너뛰고 서버로만 보낸다.
     */
    fun onReading(reading: SensorReading) {
        if (!isCollecting) return
        markSensorSeen()
        if (!reading.temperatureFault) {
            run(JsCallbacks.sensorReadingScript(reading.sensorId, reading.temperatureC, reading.co2Ppm, reading.rssi))
        }
        backend?.record(reading)
    }

    private fun onBleAdvertisement(advertisement: BleAdvertisementDiagnostic) {
        if (!active) return
        advertisements++
        val failure = advertisement.failure
        if (failure == null) parsedAdvertisements++
        else parseFailures[failure] = (parseFailures[failure] ?: 0) + 1

        val name = advertisement.name
        if (advertisement.sensorId != null || advertisement.serviceData.isNotEmpty() ||
            name?.startsWith("sensor", ignoreCase = true) == true || name?.startsWith("opensrc", ignoreCase = true) == true
        ) {
            recentAdvertisements.remove(advertisement)
            recentAdvertisements.add(advertisement)
            if (recentAdvertisements.size > 12) recentAdvertisements.remove(recentAdvertisements.first())
        }
        if (!blePublishQueued) {
            blePublishQueued = true
            scheduler.postDelayed(1_000L, blePublish)
        }
    }

    private fun publishBleDiagnostics() {
        blePublishQueued = false
        publishReport(report.copy(ble = BleDiagnostics(
            advertisements, parsedAdvertisements, parseFailures.toMap(), recentAdvertisements.toList().asReversed()
        )))
    }

    fun onVisitStatus(status: VisitStatus) {
        if (!active) return
        val wire = VisitWireStatus.from(status)
        if (wire == lastVisit) return
        lastVisit = wire
        run(JsCallbacks.visitStateScript(wire))
    }

    private fun onObservation(observation: SensorObservation) {
        if (!active) return
        markSensorSeen()
        visits.observe(observation)
    }

    private fun markSensorSeen() {
        if (sensorSeen) return
        sensorSeen = true
        scheduler.cancel(noSensorCheck)
        if (state.error == CollectionError.NO_SENSOR) {
            publish(CollectionState(CollectionPhase.COLLECTING, if (serverError) CollectionError.SERVER_ERROR else null))
        }
    }

    private fun stopLocal(error: CollectionError?) {
        active = false
        scheduler.cancel(visitTick)
        scheduler.cancel(noSensorCheck)
        scheduler.cancel(blePublish)
        publishBleDiagnostics()
        visits.stop()
        scanner.stopScan()
        lastVisit = null
        publish(CollectionState(CollectionPhase.IDLE, error))
    }

    private fun publishError(error: CollectionError) {
        publish(CollectionState(CollectionPhase.COLLECTING, error))
    }

    /**
     * 상태를 바꾸고 onCollectionState 를 보낸다. 수집 여부가 바뀌면 setCollecting, 새 오류면 setNotice.
     * [forceNotice] 는 사용자가 다시 시작을 눌렀을 때처럼 같은 오류라도 안내를 다시 보여 줄 때 쓴다.
     */
    private fun publish(newState: CollectionState, forceNotice: Boolean = false) {
        val previous = state
        state = newState
        run(JsCallbacks.collectionStateScript(newState))
        if (previous.phase != newState.phase) {
            run(JsCallbacks.setCollectingScript(newState.phase == CollectionPhase.COLLECTING))
        }
        val error = newState.error
        if (error != null && (forceNotice || error != previous.error)) run(JsCallbacks.setNoticeScript(Notices.forError(error)))
    }

    private fun publishReport(newReport: CollectionReport) {
        report = newReport
        run(JsCallbacks.collectionReportScript(newReport))
    }

    private fun run(script: String) {
        js?.run(script)
    }

    companion object {
        const val VISIT_TICK_MILLIS = 1_000L
        const val NO_SENSOR_TIMEOUT_MILLIS = 30_000L
        private const val RECENT_BATCH_LIMIT = 30
    }
}

package com.example.blescanner.bridge

import com.example.blescanner.collection.BleDeviceDiagnostic
import com.example.blescanner.collection.BleDiagnosticCounts
import com.example.blescanner.collection.CollectionReport
import com.example.blescanner.location.VisitStatus
import org.json.JSONArray
import org.json.JSONObject

/** JS 브리지 계약의 수집 상태. */
enum class CollectionPhase(val wire: String) { IDLE("idle"), COLLECTING("collecting") }

/** JS 브리지 계약의 `error` 값. */
enum class CollectionError { PERMISSION_DENIED, BLUETOOTH_OFF, NO_SENSOR, SERVER_ERROR }

data class CollectionState(val phase: CollectionPhase, val error: CollectionError? = null) {
    companion object {
        val IDLE = CollectionState(CollectionPhase.IDLE)
    }
}

/** window.onVisitState 의 `status` 값 (GPS 품질, 기기 안에서만 사용하고 서버로 보내지 않음). */
enum class VisitWireStatus(val wire: String) {
    OK("ok"), PERMISSION_DENIED("permission_denied"), LOW_ACCURACY("low_accuracy"), NO_FIX("no_fix");

    companion object {
        fun from(status: VisitStatus): VisitWireStatus = when (status) {
            VisitStatus.WAITING, VisitStatus.RECORDED -> OK
            VisitStatus.LOW_ACCURACY -> LOW_ACCURACY
            VisitStatus.PERMISSION -> PERMISSION_DENIED
            VisitStatus.NO_FIX, VisitStatus.DISABLED, VisitStatus.UNAVAILABLE -> NO_FIX
        }
    }
}

/** setNotice 로 화면에 보여 주는 짧은 안내 문구 (FR-20). */
object Notices {
    const val PERMISSION_DENIED = "블루투스와 위치 권한을 허용해 주세요"
    const val BLUETOOTH_OFF = "블루투스를 켜 주세요"
    const val NO_SENSOR = "센서를 찾지 못했어요"
    const val SERVER_ERROR = "서버 연결에 실패했어요"
    const val MISSION_COMPLETED = "미션 완료!"
    const val NOT_READY = "준비 중이에요"
    const val MEASUREMENTS_REJECTED = "일부 측정값이 거부됐어요"

    /** 미션 진행 상황. 예: "센서 3/5개 수집됨". */
    fun sensorsCollected(collected: Int, goal: Int): String =
        if (collected < goal) "센서 $collected/${goal}개 수집됨"
        else "후보 센서 ${collected}개 · 종료 후 ${goal}개 검증"

    fun forError(error: CollectionError): String = when (error) {
        CollectionError.PERMISSION_DENIED -> PERMISSION_DENIED
        CollectionError.BLUETOOTH_OFF -> BLUETOOTH_OFF
        CollectionError.NO_SENSOR -> NO_SENSOR
        CollectionError.SERVER_ERROR -> SERVER_ERROR
    }
}

/**
 * Kotlin → JS 콜백을 모두 한곳에서 정의한다.
 *
 * 함수 이름은 web/ 과의 계약이므로 바꾸거나 임의로 추가하지 않는다.
 * JSON 은 org.json 으로 만들고, 화면에는 Android.getCollectionState() 와 같은 **JSON 문자열**로
 * 넘긴다. 객체로 넘기도록 바꿔야 하면 [jsonArgument] 한 곳만 고치면 된다.
 * 모든 호출은 `if (typeof window.X === 'function') window.X(...)` 로 감싸서,
 * 화면에 함수가 없으면 조용히 건너뛴다.
 */
object JsCallbacks {
    const val ON_COLLECTION_STATE = "onCollectionState"
    const val ON_COLLECTION_REPORT = "onCollectionReport"
    const val ON_SENSOR_READING = "onSensorReading"
    const val ON_VISIT_STATE = "onVisitState"
    const val ON_MISSION_COMPLETED = "onMissionCompleted"
    const val SET_COLLECTING = "setCollecting"
    const val SET_NOTICE = "setNotice"
    const val REFRESH_ALL = "refreshAll"

    // ---- JSON 본문 ----

    /** {"state":"collecting","error":null}. Android.getCollectionState() 도 같은 형태를 반환한다. */
    fun collectionStateJson(state: CollectionState): String =
        JSONObject()
            .put("state", state.phase.wire)
            .put("error", state.error?.name ?: JSONObject.NULL)
            .toString()

    /** {"sensorId":"sensor 18","temperatureC":25.1,"co2Ppm":710,"rssi":-65}; rssi 는 없으면 null. */
    fun sensorReadingJson(sensorId: String, temperatureC: Double, co2Ppm: Int, rssi: Int?): String =
        JSONObject()
            .put("sensorId", sensorId)
            .put("temperatureC", temperatureC)
            .put("co2Ppm", co2Ppm)
            .put("rssi", rssi ?: JSONObject.NULL)
            .toString()

    /** {"status":"ok"} */
    fun visitStateJson(status: VisitWireStatus): String =
        JSONObject().put("status", status.wire).toString()

    fun collectionReportJson(report: CollectionReport): String {
        val sensors = report.sensors?.map {
            JSONObject().put("sensorId", it.sensorId).put("enabled", it.enabled)
        }?.let { JSONArray(it) }
        val batches = report.batches.map {
            JSONObject()
                .put("batchId", it.batchId)
                .put("status", it.status.wire)
                .put("accepted", it.accepted ?: JSONObject.NULL)
                .put("rejected", it.rejected ?: JSONObject.NULL)
                .put("detail", it.detail ?: JSONObject.NULL)
        }
        val ble = report.ble?.let {
            JSONObject()
                .put("all", bleCountsJson(it.all))
                .put("campus", bleCountsJson(it.campus))
                .put("campusDevices", JSONArray(it.campusDevices.map(::bleDeviceJson)))
                .put("otherDevices", JSONArray(it.otherDevices.map(::bleDeviceJson)))
        }
        val close = report.close?.let {
            JSONObject()
                .put("stage", it.stage.wire)
                .put("error", it.error ?: JSONObject.NULL)
                .put("retryInSeconds", it.retryInSeconds ?: JSONObject.NULL)
        }
        return JSONObject()
            .put("sensors", sensors ?: JSONObject.NULL)
            .put("sensorLookupFailed", report.sensorLookupFailed)
            .put("batches", JSONArray(batches))
            .put("ble", ble ?: JSONObject.NULL)
            .put("close", close ?: JSONObject.NULL)
            .toString()
    }

    private fun bleCountsJson(counts: BleDiagnosticCounts): JSONObject = JSONObject()
        .put("received", counts.received)
        .put("parsed", counts.parsed)
        .put("advertises181a", counts.advertises181a)
        .put("has181aData", counts.has181aData)
        .put("failures", JSONObject(counts.failures))

    private fun bleDeviceJson(device: BleDeviceDiagnostic): JSONObject {
        val sample = device.sample
        val details = device.details
        val serviceData = details.serviceData.map {
            JSONObject().put("uuid", it.uuid).put("length", it.length).put("sampleHex", it.sampleHex)
        }
        return JSONObject()
            .put("macAddress", sample.macAddress ?: JSONObject.NULL)
            .put("localName", sample.localName ?: JSONObject.NULL)
            .put("cachedName", details.cachedName.name ?: JSONObject.NULL)
            .put("cachedNameStatus", details.cachedName.status)
            .put("parsingName", sample.parsingName ?: JSONObject.NULL)
            .put("sensorId", sample.sensorId ?: JSONObject.NULL)
            .put("rssi", device.lastRssi)
            .put("lastSeenMillis", device.lastSeenMillis)
            .put("sampledAtMillis", sample.receivedAtMillis)
            .put("received", device.received)
            .put("serviceUuids", JSONArray(details.serviceUuids))
            .put("serviceData", JSONArray(serviceData))
            .put("advertises181a", sample.advertises181a)
            .put("serviceData181aLength", sample.serviceData181aLength ?: JSONObject.NULL)
            .put("failure", sample.failure ?: JSONObject.NULL)
    }

    // ---- WebView.evaluateJavascript 에 넘길 스크립트 ----

    fun collectionReportScript(report: CollectionReport): String =
        call(ON_COLLECTION_REPORT, jsonArgument(collectionReportJson(report)))

    fun collectionStateScript(state: CollectionState): String =
        call(ON_COLLECTION_STATE, jsonArgument(collectionStateJson(state)))

    fun sensorReadingScript(sensorId: String, temperatureC: Double, co2Ppm: Int, rssi: Int?): String =
        call(ON_SENSOR_READING, jsonArgument(sensorReadingJson(sensorId, temperatureC, co2Ppm, rssi)))

    fun visitStateScript(status: VisitWireStatus): String =
        call(ON_VISIT_STATE, jsonArgument(visitStateJson(status)))

    /** 계약상 인자가 없다. 서버가 API-03 완료 요청을 승인한 뒤에만 호출한다. */
    fun missionCompletedScript(): String = call(ON_MISSION_COMPLETED, "")

    /** 수집이 시작되거나 멈출 때마다 호출한다. */
    fun setCollectingScript(collecting: Boolean): String = call(SET_COLLECTING, collecting.toString())

    /** 안내 문구. JSONObject.quote 로 안전한 JS 문자열 리터럴로 만든다. */
    fun setNoticeScript(text: String): String = call(SET_NOTICE, JSONObject.quote(text))

    /** 홈 화면으로 돌아왔을 때 화면이 서버 데이터를 다시 읽게 한다. */
    fun refreshAllScript(): String = call(REFRESH_ALL, "")

    /** JSON 을 문자열 인자로 넘긴다. 객체로 넘기려면 여기서 `json` 을 그대로 반환하면 된다. */
    private fun jsonArgument(json: String): String = JSONObject.quote(json)

    internal fun call(function: String, argument: String): String =
        "if (typeof window.$function === 'function') window.$function($argument);"
}

/** 완성된 스크립트를 받는다. Android 구현은 이를 WebView 로 전달한다. */
fun interface JsSink {
    fun run(script: String)
}

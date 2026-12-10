package com.example.blescanner.bridge

import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import com.example.blescanner.AppConfig
import com.example.blescanner.collection.CollectionController

/** 브리지가 호스트 Activity 에 요구하는 동작. 메인 스레드에서 호출된다. */
interface BridgeHost {
    /** 권한과 블루투스를 확인한 뒤 수집을 시작하거나, 오류를 JS 로 알린다. */
    fun requestStartCollection()
    /** web/ 에 해당 페이지가 있는지 (JS 브리지 스레드에서 호출될 수 있음). */
    fun hasPage(page: String): Boolean
    fun openPage(page: String)
    /** WebView 기록이 있으면 뒤로 가고, 없으면 홈 화면을 연다. */
    fun finishScreen()
    /** window.setNotice 로 안내 문구를 보낸다. */
    fun showNotice(text: String)
}

/**
 * 화면에 `window.Android` 로 노출된다.
 *
 * 계약 메서드: getClientId, startCollection, stopCollection, getCollectionState.
 * web/home.html 이 쓰는 추가 메서드: isCollecting, openCollection, openMission, openSensorMap,
 * finishScreen, getBaseUrl 및 API-04 확인용 getSessionCloseState.
 * 수집 화면은 getCollectionReport와 refreshRegisteredSensors로 센서 목록과 전송 결과를 확인한다.
 * JavascriptInterface 메서드는 백그라운드 스레드에서 실행되므로 화면·컨트롤러를 건드리는 일은
 * 메인 스레드로 넘긴다.
 */
class WebAppBridge(
    private val host: BridgeHost,
    private val controller: CollectionController,
    private val clientId: () -> String,
    private val main: Handler = Handler(Looper.getMainLooper())
) {
    // ---- 계약 ----

    @JavascriptInterface
    fun getClientId(): String = clientId()

    @JavascriptInterface
    fun startCollection() {
        main.post { host.requestStartCollection() }
    }

    @JavascriptInterface
    fun stopCollection() {
        main.post { controller.stop() }
    }

    @JavascriptInterface
    fun getCollectionState(): String = JsCallbacks.collectionStateJson(controller.state)

    @JavascriptInterface
    fun getSessionCloseState(): String = controller.sessionCloseState.wire

    @JavascriptInterface
    fun getCollectionReport(): String = JsCallbacks.collectionReportJson(controller.report.copy(ble = null))

    @JavascriptInterface
    fun setBleDiagnosticsVisible(visible: Boolean) {
        main.post { controller.setBleDiagnosticsVisible(visible) }
    }

    @JavascriptInterface
    fun refreshRegisteredSensors() {
        main.post { controller.refreshRegisteredSensors() }
    }

    // ---- web/home.html 용 (계약 외) ----

    @JavascriptInterface
    fun isCollecting(): Boolean = controller.isCollecting

    @JavascriptInterface
    fun openCollection() = open(AppConfig.COLLECTION_PAGE)

    @JavascriptInterface
    fun openMission() = open(AppConfig.MISSION_PAGE)

    @JavascriptInterface
    fun openHome() = open(AppConfig.HOME_PAGE)

    /** 센서 지도 화면은 아직 없을 수 있다. 페이지가 없으면 "준비 중이에요" 안내만 띄운다. */
    @JavascriptInterface
    fun openSensorMap() = open(AppConfig.SENSOR_MAP_PAGE)

    @JavascriptInterface
    fun finishScreen() {
        main.post { host.finishScreen() }
    }

    /** 게임 화면과 Native 가 같은 Flask 주소를 사용하도록 제공한다. */
    @JavascriptInterface
    fun getBaseUrl(): String = AppConfig.serverBaseUrl

    private fun open(page: String) {
        val exists = host.hasPage(page)
        main.post { if (exists) host.openPage(page) else host.showNotice(Notices.NOT_READY) }
    }

    companion object {
        const val NAME = "Android"
    }
}

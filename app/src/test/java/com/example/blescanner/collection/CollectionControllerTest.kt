package com.example.blescanner.collection

import com.example.blescanner.SensorReading
import com.example.blescanner.bridge.CollectionError
import com.example.blescanner.bridge.CollectionPhase
import com.example.blescanner.bridge.CollectionState
import com.example.blescanner.bridge.JsCallbacks
import com.example.blescanner.data.api.SensorInfo
import com.example.blescanner.location.BleSensorIdentity
import com.example.blescanner.location.InMemoryVisitRepository
import com.example.blescanner.location.LocationFailure
import com.example.blescanner.location.LocationFix
import com.example.blescanner.location.LocationSource
import com.example.blescanner.location.SensorObservation
import com.example.blescanner.location.VisitCoordinator
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionControllerTest {
    private val scanner = FakeScanner()
    private val scheduler = ManualScheduler()
    private val scripts = mutableListOf<String>()
    private val location = FakeLocation()
    private var controller: CollectionController? = null
    private val visits = VisitCoordinator(location, InMemoryVisitRepository(), { 0L }, { controller?.onVisitStatus(it) })
    private val backend = FakeBackend()

    private fun newController() = CollectionController(scanner, visits, scheduler, backend, 30_000)
        .also { controller = it; it.js = com.example.blescanner.bridge.JsSink { s -> scripts += s } }

    @Test fun startAndStopPublishContractStates() {
        val c = newController()
        c.start()
        assertTrue(scanner.isScanning)
        assertEquals(CollectionState(CollectionPhase.COLLECTING), c.state)
        assertEquals(1, backend.starts)
        assertTrue(scripts.any { "onVisitState" in it && "\\\"ok\\\"" in it })
        assertTrue(scripts.any { "onCollectionState" in it && "collecting" in it })

        c.stop()
        assertFalse(scanner.isScanning)
        assertEquals(CollectionState.IDLE, c.state)
        assertEquals(1, backend.stops)
    }

    @Test fun screenChangesDoNotStopCollection() {
        val c = newController()
        c.start()
        // WebView 페이지 이동은 JS sink 를 떼었다가 다시 붙인다. 수집은 이어진다.
        c.js = null
        c.js = com.example.blescanner.bridge.JsSink { scripts += it }
        assertTrue(c.isCollecting)
        assertTrue(scanner.isScanning)
        c.shutdown() // 앱 종료
        assertFalse(scanner.isScanning)
        assertEquals(1, backend.stops)
    }

    @Test fun collectionReportRetainsCatalogAndReplacesRetriedBatchAcrossScreens() {
        val c = newController()
        val sensors = listOf(SensorInfo("sensor 01", 36.0, 127.0, true))
        c.refreshRegisteredSensors()
        val listener = checkNotNull(backend.listener)
        listener.onRegisteredSensors(sensors)
        listener.onRegisteredSensors(null)
        assertEquals(sensors, c.report.sensors)
        assertTrue(c.report.sensorLookupFailed)

        c.start()
        listener.onBatchDelivery(BatchDelivery("b1", BatchDeliveryStatus.RETRY))
        val waiting = JSONObject(JsCallbacks.collectionReportJson(c.report))
            .getJSONArray("batches").getJSONObject(0)
        assertEquals("retry", waiting.getString("status"))
        assertTrue(waiting.isNull("accepted"))
        assertTrue(waiting.isNull("rejected"))
        assertTrue(scripts.any { "onCollectionReport" in it })

        c.js = null
        val sent = BatchDelivery("b1", BatchDeliveryStatus.SENT, 1, 2)
        listener.onBatchDelivery(sent)
        c.stop()
        assertEquals(listOf(sent), c.report.batches)
        val restored = JSONObject(JsCallbacks.collectionReportJson(c.report))
        assertEquals("sensor 01", restored.getJSONArray("sensors").getJSONObject(0).getString("sensorId"))
        val batch = restored.getJSONArray("batches").getJSONObject(0)
        assertEquals(1, batch.getInt("accepted"))
        assertEquals(2, batch.getInt("rejected"))
        c.start()
        assertTrue(c.report.batches.isEmpty())
        assertEquals(sensors, c.report.sensors)
    }

    @Test fun diagnosticsAreOnlyCollectedWhileVisibleAndCanBeReopenedAfterStopping() {
        val c = newController()
        c.start()
        val parsed = BleAdvertisementDiagnostic(
            "AA:BB:CC:DD:EE:01", " ", "sensor 1", "sensor 01", -75, 1_000, 0, false, 8, null
        )
        val rejected = parsed.copy(
            localName = null, parsingName = null, sensorId = null, rssi = -65,
            receivedAtMillis = 2_000, elapsedMillis = 1_000, serviceData181aLength = 7, failure = "missing_name"
        )
        val detail = BleAdvertisementDetails(
            BleCachedName("sensor 1", "available"), emptyList(),
            listOf(BleServiceDataSample("181a", 7, "01 02"))
        )
        assertEquals(null, scanner.diagnostic)
        c.setBleDiagnosticsVisible(true)
        val reportsBefore = scripts.count { "onCollectionReport" in it }
        checkNotNull(scanner.diagnostic).invoke(parsed) { detail }
        scanner.diagnostic?.invoke(rejected) { detail }
        scanner.diagnostic?.invoke(rejected) { detail }
        assertEquals(null, c.report.ble)
        scheduler.advance(999)
        assertEquals(null, c.report.ble)
        scheduler.advance(1)

        val ble = checkNotNull(c.report.ble)
        assertEquals(3L, ble.all.received)
        assertEquals(1L, ble.all.parsed)
        assertEquals(3L, ble.campus.has181aData)
        assertEquals(mapOf("missing_name" to 2L), ble.campus.failures)
        assertEquals(3L, ble.campusDevices.single().received)
        assertEquals(reportsBefore + 1, scripts.count { "onCollectionReport" in it })

        c.setBleDiagnosticsVisible(false)
        assertEquals(null, scanner.diagnostic)
        c.stop()
        c.setBleDiagnosticsVisible(true)
        val reportCall = argumentsOf("onCollectionReport").last()
        val reportJson = JSONObject("{\"value\":$reportCall}").getString("value")
        val json = JSONObject(reportJson).getJSONObject("ble")
        val row = json.getJSONArray("campusDevices").getJSONObject(0)
        assertEquals(3, json.getJSONObject("all").getInt("received"))
        assertEquals(7, row.getInt("serviceData181aLength"))
        assertEquals("01 02", row.getJSONArray("serviceData").getJSONObject(0).getString("sampleHex"))
        assertEquals("AA:BB:CC:DD:EE:01", row.getString("macAddress"))
        assertEquals(-65, row.getInt("rssi"))
        assertEquals(2_000, row.getInt("lastSeenMillis"))

        assertEquals(ble, c.report.ble)
        c.setBleDiagnosticsVisible(false)
        c.start()
        assertEquals(null, c.report.ble)
    }

    @Test fun noSensorAfterTimeoutAndClearedOnFirstObservation() {
        val c = newController()
        c.start()
        scheduler.advance(30_000)
        assertEquals(CollectionState(CollectionPhase.COLLECTING, CollectionError.NO_SENSOR), c.state)
        scanner.onObservation?.invoke(SensorObservation(BleSensorIdentity("sensor 01"), 0L))
        assertEquals(CollectionState(CollectionPhase.COLLECTING), c.state)
    }

    @Test fun serverErrorWhileCollectingAndRecovery() {
        val c = newController()
        c.start()
        backend.listener!!.onServerError()
        assertEquals(CollectionError.SERVER_ERROR, c.state.error)
        assertTrue(c.isCollecting)
        backend.listener!!.onServerRecovered()
        assertEquals(null, c.state.error)
    }

    @Test fun sessionStartFailureStopsWithServerError() {
        val c = newController()
        c.start()
        backend.listener!!.onStartFailed()
        assertEquals(CollectionState(CollectionPhase.IDLE, CollectionError.SERVER_ERROR), c.state)
        assertFalse(scanner.isScanning)
    }

    @Test fun scanStartFailureReportsBluetoothOff() {
        scanner.failStart = true
        val c = newController()
        c.start()
        assertEquals(CollectionState(CollectionPhase.IDLE, CollectionError.BLUETOOTH_OFF), c.state)
        assertEquals(0, backend.starts)
    }

    @Test fun permissionErrorReportedWhileIdle() {
        val c = newController()
        c.reportStartError(CollectionError.PERMISSION_DENIED)
        assertEquals(CollectionState(CollectionPhase.IDLE, CollectionError.PERMISSION_DENIED), c.state)
    }

    @Test fun gpsStatusIsForwardedLocallyOnce() {
        val c = newController()
        c.start()
        location.fail(LocationFailure.PERMISSION)
        assertEquals(1, scripts.count { "onVisitState" in it && "permission_denied" in it })
    }

    @Test fun missionCompletedCallbackHasNoArgument() {
        val c = newController()
        c.start()
        backend.listener!!.onMissionCompleted()
        assertTrue(scripts.any { it.endsWith("window.onMissionCompleted();") })
    }

    @Test fun setCollectingOnEveryStartAndStop() {
        val c = newController()
        c.start()
        assertEquals(listOf("true"), collectingArgs())
        c.start() // 이미 수집 중: 상태만 다시 알리고 setCollecting 은 다시 보내지 않는다
        assertEquals(listOf("true"), collectingArgs())
        c.stop()
        assertEquals(listOf("true", "false"), collectingArgs())
    }

    @Test fun noticesForEachErrorInKorean() {
        val c = newController()
        c.reportStartError(CollectionError.PERMISSION_DENIED)
        c.reportStartError(CollectionError.PERMISSION_DENIED) // 다시 눌러도 다시 안내
        assertEquals(2, notices().count { it == "블루투스와 위치 권한을 허용해 주세요" })

        scanner.failStart = true
        c.start()
        assertTrue("블루투스를 켜 주세요" in notices())

        scanner.failStart = false
        c.start()
        scheduler.advance(30_000)
        assertTrue("센서를 찾지 못했어요" in notices())

        backend.listener!!.onServerError()
        backend.listener!!.onServerError() // 같은 오류가 이어지면 한 번만
        assertEquals(1, notices().count { it == "서버 연결에 실패했어요" })
    }

    @Test fun missionCompletedAlsoShowsNotice() {
        val c = newController()
        c.start()
        backend.listener!!.onMissionCompleted()
        assertEquals("미션 완료!", notices().last())
        assertEquals(1, scripts.count { it.endsWith("window.onMissionCompleted();") })
    }

    @Test fun missionProgressIsShownWithSetNoticeEvenAfterStop() {
        val c = newController()
        c.start()
        backend.listener!!.onMissionProgress(3, 5)
        assertEquals("센서 3/5개 수집됨", notices().last())
        c.stop() // 정지 후 백엔드가 후보 부족을 알려도 보여 준다
        backend.listener!!.onMissionProgress(4, 5)
        assertEquals("센서 4/5개 수집됨", notices().last())
        assertTrue(scripts.none { it.endsWith("window.onMissionCompleted();") })
    }

    @Test fun allMeasurementsRejectedShowsNotice() {
        val c = newController()
        c.start()
        backend.listener!!.onMeasurementsRejected()
        assertEquals("일부 측정값이 거부됐어요", notices().last())
        assertEquals(CollectionState(CollectionPhase.COLLECTING), c.state) // 오류 상태로 바꾸지 않는다
    }

    @Test fun zeroTemperatureFaultGoesToBackendButNotToScreen() {
        val c = newController()
        c.start()
        val fault = SensorReading("sensor 31", 0.0, 700, 0L, humidity = 0.0, rssi = -70, temperatureFault = true)
        scanner.onReading?.invoke(fault)
        assertTrue(scripts.none { "onSensorReading" in it }) // 화면에 0°C 를 보이지 않는다
        assertEquals(listOf(fault), backend.readings) // CO₂ 는 서버로 보낸다
        assertTrue(notices().none { it == "센서를 찾지 못했어요" })
    }

    @Test fun readingsOnlyWhileCollectingGoToScreenAndBackend() {
        val c = newController()
        val reading = SensorReading("sensor 01", 20.0, 500, 0L, rssi = -60)
        scanner.onReading?.invoke(reading)
        assertTrue(scripts.none { "onSensorReading" in it })
        assertTrue(backend.readings.isEmpty())
        c.start()
        scanner.onReading?.invoke(reading)
        assertEquals(1, scripts.count { "onSensorReading" in it })
        assertEquals(listOf(reading), backend.readings)
    }

    private fun argumentsOf(function: String): List<String> =
        scripts.filter { it.startsWith("if (typeof window.$function ") }
            .map { it.substringAfter(") window.$function(").removeSuffix(");") }

    private fun collectingArgs() = argumentsOf("setCollecting")

    private fun notices() = argumentsOf("setNotice").map { JSONObject("{\"v\":$it}").getString("v") }

    private class FakeScanner : SensorScanner {
        override var onObservation: ((SensorObservation) -> Unit)? = null
        override var onReading: ((SensorReading) -> Unit)? = null
        override var onScanFailed: (() -> Unit)? = null
        override var isScanning = false
        var failStart = false
        var diagnostic: ((BleAdvertisementDiagnostic, () -> BleAdvertisementDetails) -> Unit)? = null
        override fun setDiagnosticListener(listener: ((BleAdvertisementDiagnostic, () -> BleAdvertisementDetails) -> Unit)?) {
            diagnostic = listener
        }
        override fun startScan(): Boolean {
            if (failStart) return false
            isScanning = true
            return true
        }
        override fun stopScan() { isScanning = false }
    }

    private class FakeLocation : LocationSource {
        private var failure: ((LocationFailure) -> Unit)? = null
        override fun start(onFixes: (List<LocationFix>) -> Unit, onFailure: (LocationFailure) -> Unit) {
            failure = onFailure
        }
        override fun stop() {}
        fun fail(reason: LocationFailure) = failure?.invoke(reason)
    }

    private class FakeBackend : CollectionBackend {
        var starts = 0
        var stops = 0
        var listener: CollectionBackend.Listener? = null
        val readings = mutableListOf<SensorReading>()
        override fun start(listener: CollectionBackend.Listener) { starts++; this.listener = listener }
        override fun refreshRegisteredSensors(listener: CollectionBackend.Listener) { this.listener = listener }
        override fun stop() { stops++ }
        override fun record(reading: SensorReading) { readings += reading }
    }

    private class ManualScheduler : Scheduler {
        private var now = 0L
        private val tasks = mutableListOf<Pair<Long, Runnable>>()
        override fun postDelayed(delayMillis: Long, task: Runnable) { tasks += (now + delayMillis) to task }
        override fun cancel(task: Runnable) { tasks.removeAll { it.second === task } }
        fun advance(millis: Long) {
            val until = now + millis
            while (true) {
                val next = tasks.filter { it.first <= until }.minByOrNull { it.first } ?: break
                tasks.remove(next)
                now = next.first
                next.second.run()
            }
            now = until
        }
    }
}

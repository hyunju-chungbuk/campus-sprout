package com.example.blescanner

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.example.blescanner.collection.BleAdvertisementDetails
import com.example.blescanner.collection.BleAdvertisementDiagnostic
import com.example.blescanner.collection.BleCachedName
import com.example.blescanner.collection.BleServiceDataSample
import com.example.blescanner.collection.SensorScanner
import com.example.blescanner.collection.bleParsingName
import com.example.blescanner.collection.bleSampleHex
import com.example.blescanner.data.api.PUBLIC_UPLOAD_INTERVAL_MILLIS
import com.example.blescanner.data.api.PublicSensorUploader
import com.example.blescanner.location.BleSensorIdentity
import com.example.blescanner.location.SensorObservation
import com.example.blescanner.location.VisitSensorProtocol

class SensorBleClient(private val context: Context) : SensorScanner {

    interface OnDataTransmittedListener {
        fun onDataTransmitted(
            sensorData: SensorData,
            urlUsed: String,
            isSuccess: Boolean,
            responseOrError: String
        )

        fun onRawDataReceived(
            macAddress: String,
            rawHex: String
        )
    }

    var listener: OnDataTransmittedListener? = null

    override var onObservation: ((SensorObservation) -> Unit)? = null
    override var onReading: ((SensorReading) -> Unit)? = null
    override var onScanFailed: (() -> Unit)? = null
    private var diagnosticListener: ((BleAdvertisementDiagnostic, () -> BleAdvertisementDetails) -> Unit)? = null

    override fun setDiagnosticListener(listener: ((BleAdvertisementDiagnostic, () -> BleAdvertisementDetails) -> Unit)?) {
        diagnosticListener = listener
    }

    private val httpClient = HttpApiClient()
    private val publicSensorUploader = PublicSensorUploader(
        elapsedMillis = SystemClock::elapsedRealtime,
        logFailure = { Log.w("SensorBleClient", it) }
    )
    private val visitServiceUuid = ParcelUuid.fromString(VisitSensorProtocol.SERVICE_UUID)

    private val androidId: String? by lazy {
        Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ANDROID_ID
        )
    }

    /*
     * ★ 7팀 실제 키인지는 모름. 확인 필요.
     */
    private val teamKey = "opensrc-team 7"

    private val bluetoothAdapter: BluetoothAdapter? by lazy {
        val bluetoothManager =
            context.getSystemService(Context.BLUETOOTH_SERVICE)
                    as? BluetoothManager

        bluetoothManager?.adapter
    }

    private val bluetoothLeScanner: BluetoothLeScanner?
        get() = bluetoothAdapter?.bluetoothLeScanner

    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeCallback: ScanCallback? = null
    private var activeScanner: BluetoothLeScanner? = null

    override val isScanning: Boolean
        get() = activeCallback != null

    private val lastProcessedTimestampMap =
        mutableMapOf<String, Long>()

    private fun newScanCallback(): ScanCallback =
        object : ScanCallback() {

            @SuppressLint("MissingPermission")
            override fun onScanResult(
                callbackType: Int,
                result: ScanResult?
            ) {
                super.onScanResult(
                    callbackType,
                    result
                )

                if (activeCallback !== this) return
                val callback = this
                val scanResult = result ?: return
                val device = scanResult.device ?: return

                val scanRecord = scanResult.scanRecord
                val visitPayload = scanRecord?.getServiceData(visitServiceUuid)
                val payload = extractSensorPayload(scanResult)

                val macAddress = device.address ?: "00:00:00:00:00:00"
                val knownMac = macAddress.takeUnless { it == "00:00:00:00:00:00" }
                val cachedForParsing = if (visitPayload != null || payload != null) readCachedName(device) else null
                val deviceName = cachedForParsing?.name
                val advertisedName = scanRecord?.deviceName
                val localName = bleParsingName(advertisedName, deviceName)
                val officialName = VisitSensorProtocol.officialNameForVisit(localName, visitPayload)
                if (officialName != null) {
                    val observedSensor = BleSensorIdentity(officialName, knownMac)
                    onObservation?.invoke(SensorObservation(observedSensor, scanResult.timestampNanos))
                }

                // 공용 포맷(0x181A): Local name 과 길이를 확인하고 정규화한 유효 측정값만 전달한다.
                val reading = SensorDataParser.parseAdvertisement(localName, visitPayload, scanResult.rssi, knownMac)
                diagnosticListener?.let { report ->
                    val sensorId = officialName ?: VisitSensorProtocol.officialName(localName)
                    val failure = when {
                        reading != null -> null
                        scanRecord == null -> "no_scan_record"
                        deviceName == "Opensrc_team7" || localName == "Opensrc_team7" -> "legacy_post_only"
                        localName.isNullOrBlank() -> "missing_name"
                        sensorId == null -> "unknown_name"
                        visitPayload == null -> "missing_181a"
                        officialName == null -> "invalid_length"
                        else -> "invalid_payload"
                    }
                    val advertisement = BleAdvertisementDiagnostic(
                        macAddress = knownMac,
                        localName = advertisedName?.take(64),
                        parsingName = localName?.take(64),
                        sensorId = sensorId,
                        rssi = scanResult.rssi,
                        receivedAtMillis = System.currentTimeMillis(),
                        elapsedMillis = scanResult.timestampNanos / 1_000_000L,
                        advertises181a = scanRecord?.serviceUuids?.contains(visitServiceUuid) == true,
                        serviceData181aLength = visitPayload?.size,
                        failure = failure
                    )
                    report(advertisement) {
                        describeAdvertisement(scanRecord, visitPayload, cachedForParsing ?: readCachedName(device))
                    }
                }
                reading?.let {
                    onReading?.invoke(reading)
                    if (deviceName != "Opensrc_team7") publicSensorUploader.send(reading, androidId)
                }

                // 아래는 기존 공용 서버 업로드 경로 (Opensrc_team7, MAC 별 2초 제한). 그대로 유지한다.

                if (deviceName != "Opensrc_team7" || payload == null) return

                val sensorData = SensorDataParser.parse(
                    bytes = payload,
                    sender = androidId ?: "UNKNOWN_DEVICE",
                    sensorName = deviceName,
                    macAddress = macAddress,
                    teamKey = teamKey
                ) ?: return

                /*
                 * 화면 확인용.
                 * 서버 JSON에는 raw를 보내지 않음.
                 */
                listener?.onRawDataReceived(
                    macAddress,
                    SensorDataParser.bytesToHex(payload)
                )

                /*
                 * 같은 센서 데이터를 너무 빠르게
                 * 연속 전송하지 않도록 제한
                 */
                val currentTime =
                    System.currentTimeMillis()

                val lastTime =
                    lastProcessedTimestampMap[
                        macAddress
                    ] ?: 0L

                if (
                    currentTime - lastTime < PUBLIC_UPLOAD_INTERVAL_MILLIS
                ) {
                    return
                }

                lastProcessedTimestampMap[
                    macAddress
                ] = currentTime

                Log.d(
                    "SensorBleClient",
                    """
                    Sending SensorData
                    Sensor: ${sensorData.sensor}
                    MAC: ${sensorData.mac}
                    Temp: ${sensorData.temp}
                    Humidity: ${sensorData.humidity}
                    AQI: ${sensorData.aqi}
                    TVOC: ${sensorData.tvoc}
                    eCO2: ${sensorData.eco2}
                    Timestamp: ${sensorData.timestamp}
                    """.trimIndent()
                )

                httpClient.sendSensorData(
                    sensorData,
                    object :
                        HttpApiClient.HttpCallback {

                        override fun onSuccess(
                            urlUsed: String,
                            responseBody: String
                        ) {
                            reportTransmission(callback, sensorData, urlUsed, true, responseBody)
                        }

                        override fun onError(
                            urlUsed: String,
                            statusCode: Int,
                            errorBody: String
                        ) {
                            reportTransmission(
                                callback, sensorData, urlUsed, false,
                                "Status: $statusCode, Msg: $errorBody"
                            )
                        }
                    }
                )
            }

            override fun onScanFailed(
                errorCode: Int
            ) {
                if (activeCallback !== this) return

                Log.e(
                    "SensorBleClient",
                    "BLE scan failed: $errorCode"
                )

                activeCallback = null
                activeScanner = null
                this@SensorBleClient.onScanFailed?.invoke()
            }
        }

    /*
     * 이번 주 패킷:
     * ServiceData = 13 bytes
     */
    private fun extractSensorPayload(
        result: ScanResult
    ): ByteArray? {

        val scanRecord =
            result.scanRecord ?: return null

        val serviceDataMap =
            scanRecord.serviceData

        if (!serviceDataMap.isNullOrEmpty()) {

            for ((uuid, bytes) in serviceDataMap) {

                Log.d(
                    "SensorBleClient",
                    "ServiceData UUID=$uuid, size=${bytes.size}"
                )

                if (bytes.size == 13) {

                    Log.d(
                        "SensorBleClient",
                        "Valid 13-byte ServiceData found"
                    )

                    return bytes
                }
            }
        }

        return null
    }

    @SuppressLint("MissingPermission")
    private fun readCachedName(device: BluetoothDevice): BleCachedName = try {
        val name = device.name
        BleCachedName(name, if (name.isNullOrBlank()) "missing" else "available")
    } catch (_: SecurityException) {
        BleCachedName(null, "permission_denied")
    }

    private fun describeAdvertisement(
        record: ScanRecord?,
        visitPayload: ByteArray?,
        cachedName: BleCachedName
    ): BleAdvertisementDetails {
        val serviceData = buildList {
            if (visitPayload != null) {
                add(BleServiceDataSample(visitServiceUuid.toString(), visitPayload.size, bleSampleHex(visitPayload)))
            }
            for ((uuid, bytes) in record?.serviceData.orEmpty()) {
                if (size == 6) break
                if (uuid != visitServiceUuid) add(BleServiceDataSample(uuid.toString(), bytes.size, bleSampleHex(bytes)))
            }
        }
        return BleAdvertisementDetails(
            cachedName.copy(name = cachedName.name?.take(64)),
            record?.serviceUuids.orEmpty().take(8).map { it.toString() },
            serviceData
        )
    }

    private fun reportTransmission(
        callback: ScanCallback,
        sensorData: SensorData,
        urlUsed: String,
        isSuccess: Boolean,
        responseOrError: String
    ) {
        mainHandler.post {
            if (activeCallback === callback) {
                listener?.onDataTransmitted(sensorData, urlUsed, isSuccess, responseOrError)
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun startScan(): Boolean {
        if (activeCallback != null) return true

        return try {
            val scanner = bluetoothLeScanner ?: return false
            if (bluetoothAdapter?.isEnabled != true) return false

            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            val callback = newScanCallback()
            activeScanner = scanner
            activeCallback = callback
            scanner.startScan(null, settings, callback)
            if (activeCallback !== callback) return false
            Log.d("SensorBleClient", "BLE scan started")
            true
        } catch (error: Exception) {
            stopScan()
            Log.e("SensorBleClient", "Failed to start BLE scan", error)
            false
        }
    }

    @SuppressLint("MissingPermission")
    override fun stopScan() {
        val callback = activeCallback ?: return
        val scanner = activeScanner
        activeCallback = null
        activeScanner = null

        try {
            scanner?.stopScan(callback)
            Log.d("SensorBleClient", "BLE scan stopped")
        } catch (error: Exception) {
            Log.e("SensorBleClient", "Failed to stop BLE scan", error)
        }
    }
}
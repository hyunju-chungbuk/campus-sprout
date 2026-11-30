package com.example.blescanner

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.edit
import androidx.core.location.LocationManagerCompat
import com.example.blescanner.location.CollectionPermissions
import com.example.blescanner.location.FiveSensorResult
import com.example.blescanner.location.FiveSensorSelector
import com.example.blescanner.location.FusedLocationSource
import com.example.blescanner.location.InMemoryVisitRepository
import com.example.blescanner.location.NutrientGrade
import com.example.blescanner.location.PublicSensorMapClient
import com.example.blescanner.location.SensorInstallationCatalog
import com.example.blescanner.location.VisitCoordinator
import com.example.blescanner.location.VisitStatus
import okhttp3.Call
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var sensorBleClient: SensorBleClient

    private lateinit var statusText: TextView
    private lateinit var testHttpButton: Button
    private lateinit var startButton: Button
    private lateinit var stopButton: Button

    private lateinit var distancePreviewButton: Button
    private val sensorMapClient by lazy { PublicSensorMapClient() }
    private var distancePreviewCall: Call? = null
    private var distancePreviewGeneration = 0L

    private lateinit var visitStatusText: TextView
    private lateinit var visits: VisitCoordinator
    private val handler = Handler(Looper.getMainLooper())
    private val visitTick = object : Runnable {
        override fun run() {
            if (visits.tick()) handler.postDelayed(this, 1_000)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        if (hasScanPermission()) {
            startCollection()
        } else {
            statusText.setText(R.string.scan_permission_required)
        }
    }

    override fun onCreate(
        savedInstanceState: Bundle?
    ) {
        super.onCreate(savedInstanceState)

        setContentView(R.layout.activity_main)

        statusText =
            findViewById(R.id.statusText)

        testHttpButton =
            findViewById(R.id.testHttpButton)

        startButton =
            findViewById(R.id.startButton)

        stopButton =
            findViewById(R.id.stopButton)

        sensorBleClient =
            SensorBleClient(applicationContext)

        distancePreviewButton = findViewById(R.id.distancePreviewButton)
        distancePreviewButton.setOnClickListener { previewSensorDistances() }

        visitStatusText = findViewById(R.id.visitStatusText)
        visits = VisitCoordinator(
            FusedLocationSource(applicationContext),
            visitRepository,
            SystemClock::elapsedRealtimeNanos,
            ::showVisitStatus
        )
        sensorBleClient.onObservation = visits::observe
        sensorBleClient.onScanFailed = {
            stopCollection()
            statusText.setText(R.string.scan_failed)
        }

        sensorBleClient.listener =
            object :
                SensorBleClient.OnDataTransmittedListener {

                override fun onDataTransmitted(
                    sensorData: SensorData,
                    urlUsed: String,
                    isSuccess: Boolean,
                    responseOrError: String
                ) {
                    runOnUiThread {

                        val statusHeader =
                            if (isSuccess) {
                                "HTTP TRANSMISSION SUCCESS"
                            } else {
                                "HTTP TRANSMISSION ERROR"
                            }

                        val responseDetails =
                            if (isSuccess) {
                                parseAndFormatResponse(
                                    responseOrError
                                )
                            } else {
                                responseOrError
                            }

                        statusText.text =
                            """
                            [$statusHeader]

                            URL:
                            $urlUsed

                            Sensor:
                            ${sensorData.sensor}

                            MAC:
                            ${sensorData.mac}

                            Temp:
                            ${sensorData.temp} °C

                            Humidity:
                            ${sensorData.humidity} %

                            AQI:
                            ${sensorData.aqi}

                            TVOC:
                            ${sensorData.tvoc} ppb

                            eCO2:
                            ${sensorData.eco2} ppm

                            Timestamp:
                            ${sensorData.timestamp}

                            --- Server Response ---
                            $responseDetails
                            """.trimIndent()
                    }
                }

                override fun onRawDataReceived(
                    macAddress: String,
                    rawHex: String
                ) {
                    runOnUiThread {

                        statusText.text =
                            """
                            BLE SENSOR DETECTED

                            MAC:
                            $macAddress

                            13-byte ServiceData:
                            $rawHex

                            Sending to server...
                            """.trimIndent()
                    }
                }
            }

        /*
         * 실제 센서 없이 서버 POST만 시험하는 버튼.
         *
         * 현재는 정확한 Team 7 key가 확인되지 않았으므로
         * 임의 데이터를 서버로 보내지 않게 막아둠.
         */
        testHttpButton.setOnClickListener {

            statusText.text = "Sending test data to server..."

            val testData = SensorData(
                key = "opensrc-team 7",
                sender = "android-test",
                sensor = "team7 sensor",
                mac = "00:11:22:33:44:55",
                temp = 24.1,
                humidity = 48.0,
                aqi = 2,
                tvoc = 90,
                eco2 = 620,
                timestamp = System.currentTimeMillis() / 1000,
                lat = 0.0,
                lon = 0.0
            )

            HttpApiClient().sendSensorData(
                testData,
                object : HttpApiClient.HttpCallback {

                    override fun onSuccess(
                        urlUsed: String,
                        responseBody: String
                    ) {
                        runOnUiThread {
                            statusText.text =
                                """
                        SERVER UPLOAD SUCCESS

                        URL:
                        $urlUsed

                        Response:
                        $responseBody
                        """.trimIndent()
                        }
                    }

                    override fun onError(
                        urlUsed: String,
                        statusCode: Int,
                        errorBody: String
                    ) {
                        runOnUiThread {
                            statusText.text =
                                """
                        SERVER UPLOAD FAILED

                        URL:
                        $urlUsed

                        Status:
                        $statusCode

                        Error:
                        $errorBody
                        """.trimIndent()
                        }
                    }
                }
            )
        }

        statusText.setText(R.string.scan_ready)
        startButton.setOnClickListener {
            if (!hasScanPermission()) {
                requestPermissions()
            } else {
                startCollection()
            }
        }

        stopButton.setOnClickListener {
            stopCollection()
            statusText.setText(R.string.scan_stopped)
        }
    }

    private fun previewSensorDistances() {
        val recordedVisits = visitRepository.snapshot()
        if (recordedVisits.isEmpty()) {
            showDistancePreview(getString(R.string.distance_no_visits))
            return
        }

        val generation = ++distancePreviewGeneration
        distancePreviewButton.isEnabled = false
        distancePreviewCall = sensorMapClient.fetch { result ->
            val message = result.fold(
                onSuccess = { formatDistancePreview(it.resolveVisits(recordedVisits)) },
                onFailure = { getString(R.string.distance_map_unavailable) }
            )
            runOnUiThread {
                if (generation != distancePreviewGeneration || isFinishing || isDestroyed) {
                    return@runOnUiThread
                }
                distancePreviewCall = null
                distancePreviewButton.isEnabled = true
                showDistancePreview(message)
            }
        }
    }

    private fun formatDistancePreview(candidates: SensorInstallationCatalog.VisitCandidates): String {
        val preview = when (val best = FiveSensorSelector.select(candidates.coordinatesByName)) {
            is FiveSensorResult.InsufficientSensors ->
                getString(R.string.distance_not_enough_sensors, best.count)
            is FiveSensorResult.Selection -> {
                val assessment = best.assess()
                val grade = when (assessment.grade) {
                    NutrientGrade.STANDARD -> R.string.nutrient_standard
                    NutrientGrade.ADVANCED -> R.string.nutrient_advanced
                    NutrientGrade.PREMIUM -> R.string.nutrient_premium
                }
                getString(
                    R.string.distance_preview_result,
                    best.sensorNames.joinToString(", "),
                    assessment.totalDistanceMeters,
                    assessment.averageDistanceMeters,
                    getString(grade),
                    assessment.grade.growthPoints
                )
            }
        }
        return if (candidates.missingCoordinates.isEmpty() && candidates.unresolvedSensors.isEmpty()) {
            preview
        } else {
            preview + "\n\n" + getString(
                R.string.distance_excluded_sensors,
                candidates.missingCoordinates.size,
                candidates.unresolvedSensors.size
            )
        }
    }

    private fun showDistancePreview(message: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.distance_preview_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun startCollection() {
        if (!hasScanPermission()) return
        try {
            if (!isBluetoothEnabled()) {
                startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                return
            }
        } catch (_: SecurityException) {
            statusText.setText(R.string.scan_permission_required)
            return
        }

        val locationManager = getSystemService(LocationManager::class.java)
        if (locationManager == null || !LocationManagerCompat.isLocationEnabled(locationManager)) {
            statusText.setText(R.string.scan_location_disabled)
            return
        }

        // Establish the location session clock before the scanner can deliver advertisements.
        visits.start()
        if (sensorBleClient.startScan()) {
            handler.removeCallbacks(visitTick)
            handler.postDelayed(visitTick, 1_000)
            statusText.setText(R.string.scan_running)
        } else {
            stopCollection()
            statusText.setText(R.string.scan_failed)
        }
    }

    private fun stopCollection() {
        handler.removeCallbacks(visitTick)
        visits.stop()
        sensorBleClient.stopScan()
        visitStatusText.setText(R.string.visit_idle)
    }

    private fun showVisitStatus(status: VisitStatus) {
        visitStatusText.setText(
            when (status) {
                VisitStatus.WAITING -> R.string.visit_waiting
                VisitStatus.RECORDED -> R.string.visit_recorded
                VisitStatus.NO_FIX -> R.string.visit_no_fix
                VisitStatus.LOW_ACCURACY -> R.string.visit_low_accuracy
                VisitStatus.PERMISSION -> R.string.visit_permission
                VisitStatus.DISABLED -> R.string.visit_disabled
                VisitStatus.UNAVAILABLE -> R.string.visit_unavailable
            }
        )
    }

    private fun parseAndFormatResponse(
        responseJson: String
    ): String {

        return try {

            val json =
                JSONObject(responseJson)

            val result =
                json.optString(
                    "result",
                    "N/A"
                )

            val message =
                json.optString(
                    "message",
                    ""
                )

            val verified =
                if (json.has("verified")) {
                    json.opt("verified")
                        ?.toString()
                        ?: "N/A"
                } else {
                    "N/A"
                }

            """
            Result: $result
            Message: $message
            Verified: $verified
            """.trimIndent()

        } catch (_: Exception) {

            responseJson
        }
    }

    private fun scanPermissions(): List<String> = CollectionPermissions.scan(Build.VERSION.SDK_INT)

    private fun hasPermission(permission: String): Boolean =
        ActivityCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun hasScanPermission(): Boolean = scanPermissions().all(::hasPermission)

    private fun requestPermissions() {
        val scanPermissions = scanPermissions()
        val permissions = (scanPermissions + CollectionPermissions.location).distinct()
        val prefs = getPreferences(MODE_PRIVATE)
        val deniedWithoutRationale = scanPermissions.any {
            !hasPermission(it) && prefs.getBoolean(it, false) &&
                !ActivityCompat.shouldShowRequestPermissionRationale(this, it)
        }
        if (deniedWithoutRationale) {
            AlertDialog.Builder(this)
                .setMessage(R.string.scan_permission_required)
                .setPositiveButton(R.string.permission_settings) { _, _ ->
                    val uri = Uri.fromParts("package", packageName, null)
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri))
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }

        val launch = {
            prefs.edit { permissions.forEach { putBoolean(it, true) } }
            permissionLauncher.launch(permissions.toTypedArray())
        }
        if (permissions.any { ActivityCompat.shouldShowRequestPermissionRationale(this, it) }) {
            AlertDialog.Builder(this)
                .setMessage(R.string.collection_permission_rationale)
                .setPositiveButton(android.R.string.ok) { _, _ -> launch() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        } else {
            launch()
        }
    }

    private fun isBluetoothEnabled(): Boolean {

        val bluetoothManager =
            getSystemService(
                BLUETOOTH_SERVICE
            ) as BluetoothManager

        return bluetoothManager
            .adapter
            ?.isEnabled == true
    }

    override fun onStop() {
        distancePreviewGeneration++
        distancePreviewCall?.cancel()
        distancePreviewCall = null
        distancePreviewButton.isEnabled = true
        val wasScanning = sensorBleClient.isScanning
        stopCollection()
        if (wasScanning) statusText.setText(R.string.scan_ready)
        super.onStop()
    }

    override fun onDestroy() {
        sensorBleClient.listener = null
        sensorBleClient.onObservation = null
        sensorBleClient.onScanFailed = null
        super.onDestroy()
    }

    companion object {
        private val visitRepository = InMemoryVisitRepository()
    }
}
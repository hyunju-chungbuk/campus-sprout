package com.example.blescanner.data.api

import com.example.blescanner.SensorReading
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

internal const val PUBLIC_UPLOAD_INTERVAL_MILLIS = 2_000L

/** 공용 API 2 (명세 5.2절). 자체 서버 배치와 독립적으로 광고의 실제 측정값을 보낸다. */
internal class PublicSensorUploader(
    private val elapsedMillis: () -> Long,
    private val logFailure: (String) -> Unit,
    private val endpoint: HttpUrl = checkNotNull(HttpUrl.parse("http://203.255.81.72:10021/sensor/sensing/")),
    dispatcher: Dispatcher = Dispatcher()
) {
    private data class Observation(val sensorId: String, val timestamp: Long)

    private val http = OkHttpClient.Builder()
        .dispatcher(dispatcher)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        // GET 이 측정값을 저장하므로 서버가 받았는지 모르는 경우에도 자동 재전송하지 않는다.
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            // OkHttp 는 503 + Retry-After: 0을 별도로 재시도한다.
            if (response.code() == 503) response.newBuilder().removeHeader("Retry-After").build() else response
        }
        .build()

    private val lock = Any()
    private val recent = LinkedHashSet<Observation>()
    private val lastAttemptByMac = mutableMapOf<String, Long>()
    private val inFlightSensors = mutableSetOf<String>()

    fun send(reading: SensorReading, sender: String?) {
        val mac = reading.macAddress?.uppercase(Locale.ROOT) ?: return
        if (sender.isNullOrBlank() || !MAC.matches(mac) || mac == "00:00:00:00:00:00") return
        if (reading.temperatureFault || reading.temperatureC !in -327.68..327.67 ||
            reading.co2Ppm !in 0..65535 || reading.deviceTimestamp !in 1L..0xFFFF_FFFFL
        ) return

        val observation = Observation(reading.sensorId, reading.deviceTimestamp)
        if (!reserve(mac, observation)) return

        val url = endpoint.newBuilder()
            .addQueryParameter("mac", mac)
            .addQueryParameter("sensor", reading.sensorId)
            .addQueryParameter("sender", sender)
            .addQueryParameter("mode", "mobile")
            .addQueryParameter("temp", reading.temperatureC.toString())
            .addQueryParameter("co2", reading.co2Ppm.toString())
            .addQueryParameter("time", reading.deviceTimestamp.toString())
            .apply { reading.rssi?.let { addQueryParameter("rssi", it.toString()) } }
            .build()
        http.newCall(Request.Builder().url(url).get().build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                finish(observation, "공용 센서 GET 연결 실패")
            }

            override fun onResponse(call: Call, response: Response) {
                val error = try {
                    response.use {
                        when {
                            it.code() != 200 -> "공용 센서 GET 오류 (HTTP ${it.code()})"
                            JSONObject(it.body()?.string().orEmpty()).optString("status") != "success" ->
                                "공용 센서 GET 응답이 성공을 확인하지 못함"
                            else -> null
                        }
                    }
                } catch (_: IOException) {
                    "공용 센서 GET 응답을 읽지 못함"
                } catch (_: JSONException) {
                    "공용 센서 GET 응답 형식 오류"
                }
                finish(observation, error)
            }
        })
    }

    private fun reserve(mac: String, observation: Observation): Boolean = synchronized(lock) {
        if (observation in recent || observation.sensorId in inFlightSensors) return@synchronized false
        val now = elapsedMillis()
        lastAttemptByMac.entries.removeAll { now - it.value >= PUBLIC_UPLOAD_INTERVAL_MILLIS }
        if (mac in lastAttemptByMac) return@synchronized false

        lastAttemptByMac[mac] = now
        inFlightSensors += observation.sensorId
        recent += observation
        if (recent.size > RECENT_OBSERVATION_LIMIT) recent.remove(recent.first())
        true
    }

    private fun finish(observation: Observation, error: String?) {
        synchronized(lock) { inFlightSensors.remove(observation.sensorId) }
        if (error != null) logFailure(error)
    }

    private companion object {
        const val RECENT_OBSERVATION_LIMIT = 1_024
        val MAC = Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}")
    }
}

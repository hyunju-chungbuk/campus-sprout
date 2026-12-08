package com.example.blescanner

import android.util.Log
import com.example.blescanner.bluetooth.SensorNameNormalizer
import java.nio.ByteBuffer
import java.nio.ByteOrder

object SensorDataParser {

    /** 연구실 "sensor NN" 페이로드: co2 uint16, 온도×100 int16, timestamp uint32. */
    const val LAB_PAYLOAD_BYTES = 8

    /** opensrc1~5 페이로드: 앞 13바이트만 읽는다. */
    const val OPEN_SOURCE_PAYLOAD_BYTES = 13

    /**
     * 공용 BLE 포맷(Service UUID 0x181A)의 광고 하나를 파싱한다 (FR-02, FR-03). little-endian.
     *
     * - "sensor NN": 정확히 8바이트 — co2 uint16, 온도×100 int16, timestamp uint32
     * - opensrc1~5: 13바이트 이상, 앞 13바이트 — 온도×100 int16, 습도×100 uint16, AQI uint8,
     *   TVOC uint16, eCO2 uint16, timestamp uint32
     *
     * 이름을 알 수 없거나 길이가 포맷과 다르면 버린다. opensrc3·4 의 온도 0 은 알려진 오류이므로
     * 버리지 않고 [SensorReading.temperatureFault] 로 표시한다 (CO₂ 는 서버로 보냄). 잘못된 패킷이면 null.
     */
    fun parseAdvertisement(
        localName: String?,
        payload: ByteArray?,
        rssi: Int? = null,
        macAddress: String? = null
    ): SensorReading? {
        val sensorId = SensorNameNormalizer.normalize(localName) ?: return null
        val bytes = payload ?: return null
        return if (SensorNameNormalizer.isOpenSource(localName)) {
            if (bytes.size < OPEN_SOURCE_PAYLOAD_BYTES) return null
            val buffer = ByteBuffer.wrap(bytes, 0, OPEN_SOURCE_PAYLOAD_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            val rawTemp = buffer.short.toInt()
            val humidity = (buffer.short.toInt() and 0xFFFF) / 100.0
            buffer.get() // AQI
            buffer.short // TVOC
            val eco2 = buffer.short.toInt() and 0xFFFF
            val timestamp = buffer.int.toLong() and 0xFFFFFFFFL
            val temperatureFault = rawTemp == 0 && SensorNameNormalizer.hasZeroTemperatureFault(localName)
            SensorReading(sensorId, rawTemp / 100.0, eco2, timestamp, humidity, rssi, macAddress, temperatureFault)
        } else {
            if (bytes.size != LAB_PAYLOAD_BYTES) return null
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val co2 = buffer.short.toInt() and 0xFFFF
            val rawTemp = buffer.short.toInt()
            val timestamp = buffer.int.toLong() and 0xFFFFFFFFL
            SensorReading(sensorId, rawTemp / 100.0, co2, timestamp, null, rssi, macAddress)
        }
    }

    /**
     * 기존 공용 서버 업로드 경로(HttpApiClient)용 파서. 동작은 그대로 유지한다.
     */
    fun parse(
        bytes: ByteArray,
        sender: String,
        sensorName: String,
        macAddress: String,
        teamKey: String
    ): SensorData? {

        // 5주차 BLE ServiceData는 정확히 13 bytes
        if (bytes.size != 13) {
            Log.w(
                "SensorDataParser",
                "Ignored packet: ${bytes.size} bytes (expected 13 bytes)"
            )
            return null
        }

        val buffer = ByteBuffer
            .wrap(bytes)
            .order(ByteOrder.LITTLE_ENDIAN)

        // 0~1 : Temp (signed int16, ×100)
        val rawTemp = buffer.short
        val temp = rawTemp / 100.0

        // 2~3 : Humidity (uint16, ×100)
        val rawHumidity =
            buffer.short.toInt() and 0xFFFF
        val humidity = rawHumidity / 100.0

        // 4 : AQI (uint8)
        val aqi =
            buffer.get().toInt() and 0xFF

        // 5~6 : TVOC (uint16, ppb)
        val tvoc =
            buffer.short.toInt() and 0xFFFF

        // 7~8 : eCO2 (uint16, ppm)
        val eco2 =
            buffer.short.toInt() and 0xFFFF

        // 9~12 : Unix Timestamp (uint32)
        val timestamp =
            buffer.int.toLong() and 0xFFFFFFFFL

        Log.d(
            "SensorDataParser",
            """
            Parsed 13-byte BLE packet
            Temp: $temp °C
            Humidity: $humidity %
            AQI: $aqi
            TVOC: $tvoc ppb
            eCO2: $eco2 ppm
            Timestamp: $timestamp
            """.trimIndent()
        )

        return SensorData(
            key = teamKey,
            sender = sender,
            sensor = sensorName,
            mac = macAddress,
            temp = temp,
            humidity = humidity,
            aqi = aqi,
            tvoc = tvoc,
            eco2 = eco2,
            lat = 0.0,
            lon = 0.0,
            timestamp = timestamp
        )
    }

    fun bytesToHex(bytes: ByteArray): String {
        return bytes.joinToString("") {
            "%02x".format(it.toInt() and 0xFF)
        }
    }
}

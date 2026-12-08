package com.example.blescanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 공용 BLE 포맷 파싱: "sensor NN" 8바이트, opensrc1~5 13바이트 이상 (little-endian). */
class SensorDataParserTest {

    @Test fun labSensorEightBytes() {
        val reading = SensorDataParser.parseAdvertisement("sensor 18", lab(co2 = 710, temp100 = 2510, ts = 1_764_000_000L), -65, "AA:BB")!!
        assertEquals(SensorReading("sensor 18", 25.1, 710, 1_764_000_000L, null, -65, "AA:BB"), reading)
    }

    @Test fun labSensorUnsignedAndNegativeValues() {
        val reading = SensorDataParser.parseAdvertisement("sensor 3", lab(co2 = 65535, temp100 = -512, ts = 0xFFFFFFFFL))!!
        assertEquals("sensor 03", reading.sensorId)
        assertEquals(65535, reading.co2Ppm)
        assertEquals(-5.12, reading.temperatureC, 1e-9)
        assertEquals(0xFFFFFFFFL, reading.deviceTimestamp)
    }

    @Test fun openSourceThirteenBytesMapsEco2ToCo2() {
        val reading = SensorDataParser.parseAdvertisement("opensrc1", open(temp100 = 2345, hum100 = 4567, eco2 = 812, ts = 1_764_000_123L))!!
        assertEquals("sensor 07", reading.sensorId)
        assertEquals(23.45, reading.temperatureC, 1e-9)
        assertEquals(45.67, reading.humidity!!, 1e-9)
        assertEquals(812, reading.co2Ppm)
        assertEquals(1_764_000_123L, reading.deviceTimestamp)
    }

    @Test fun openSourceLongerPayloadUsesFirstThirteenBytes() {
        val payload = open(temp100 = 2000, hum100 = 5000, eco2 = 400, ts = 1L) + byteArrayOf(9, 9, 9, 9)
        val reading = SensorDataParser.parseAdvertisement("opensrc5", payload)!!
        assertEquals("sensor 33", reading.sensorId)
        assertEquals(20.0, reading.temperatureC, 1e-9)
        assertEquals(400, reading.co2Ppm)
        assertEquals(1L, reading.deviceTimestamp)
    }

    @Test fun wrongLengthIsDropped() {
        assertNull(SensorDataParser.parseAdvertisement("sensor 18", ByteArray(7)))
        assertNull(SensorDataParser.parseAdvertisement("sensor 18", ByteArray(9)))
        assertNull(SensorDataParser.parseAdvertisement("sensor 18", ByteArray(13)))
        assertNull(SensorDataParser.parseAdvertisement("opensrc2", ByteArray(12)))
        assertNull(SensorDataParser.parseAdvertisement("opensrc2", ByteArray(8)))
        assertNull(SensorDataParser.parseAdvertisement("sensor 18", ByteArray(0)))
        assertNull(SensorDataParser.parseAdvertisement("sensor 18", null))
    }

    @Test fun unknownNameIsDropped() {
        assertNull(SensorDataParser.parseAdvertisement(null, lab(400, 2000, 1)))
        assertNull(SensorDataParser.parseAdvertisement("Opensrc_team7", open(2000, 5000, 400, 1)))
        assertNull(SensorDataParser.parseAdvertisement("sensor 99", lab(400, 2000, 1)))
    }

    @Test fun opensrc3And4ZeroTemperatureIsKeptWithFaultFlag() {
        val three = SensorDataParser.parseAdvertisement("opensrc3", open(temp100 = 0, hum100 = 0, eco2 = 700, ts = 1))!!
        assertEquals("sensor 31", three.sensorId)
        assertEquals(0.0, three.temperatureC, 0.0)
        assertEquals(700, three.co2Ppm)
        assertTrue(three.temperatureFault)
        val four = SensorDataParser.parseAdvertisement("opensrc4", open(temp100 = 0, hum100 = 4000, eco2 = 650, ts = 1))!!
        assertEquals("sensor 32", four.sensorId)
        assertTrue(four.temperatureFault)
        // 정상 온도이거나 다른 센서의 0 은 오류가 아니다.
        assertFalse(SensorDataParser.parseAdvertisement("opensrc3", open(2100, 0, 700, 1))!!.temperatureFault)
        assertFalse(SensorDataParser.parseAdvertisement("opensrc1", open(0, 0, 700, 1))!!.temperatureFault)
        assertFalse(SensorDataParser.parseAdvertisement("sensor 31", lab(700, 0, 1))!!.temperatureFault)
        // 0 이 아닌 온도는 정상, 다른 센서의 0℃ 는 오류로 보지 않는다.
        assertEquals("sensor 31", SensorDataParser.parseAdvertisement("opensrc3", open(2100, 0, 700, 1))!!.sensorId)
        assertEquals(0.0, SensorDataParser.parseAdvertisement("opensrc1", open(0, 0, 700, 1))!!.temperatureC, 0.0)
        assertEquals(0.0, SensorDataParser.parseAdvertisement("sensor 31", lab(700, 0, 1))!!.temperatureC, 0.0)
    }

    private fun lab(co2: Int, temp100: Int, ts: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(co2.toShort()).putShort(temp100.toShort()).putInt(ts.toInt()).array()

    private fun open(temp100: Int, hum100: Int, eco2: Int, ts: Long): ByteArray =
        ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(temp100.toShort()).putShort(hum100.toShort()).put(42)
            .putShort(120).putShort(eco2.toShort()).putInt(ts.toInt()).array()
}

package com.example.blescanner.collection

import com.example.blescanner.SensorDataParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleDiagnosticHistoryTest {
    private val history = BleDiagnosticHistory()
    private val details = BleAdvertisementDetails(BleCachedName(null, "missing"), emptyList(), emptyList())

    @Test fun unidentified181aDataIsIncludedEvenWithoutAnyName() {
        history.record(ad(1).copy(serviceData181aLength = 0)) { details }
        history.record(ad(2).copy(advertises181a = true, failure = "unknown_name")) { details }
        history.record(ad(3)) { details }

        val snapshot = history.snapshot()
        assertEquals(3L, snapshot.all.received)
        assertEquals(2L, snapshot.campus.received)
        assertEquals(0L, snapshot.campus.parsed)
        assertEquals(1L, snapshot.campus.advertises181a)
        assertEquals(1L, snapshot.campus.has181aData)
        assertEquals(mapOf("missing_name" to 1L, "unknown_name" to 1L), snapshot.campus.failures)
        assertEquals(1, snapshot.otherDevices.size)
        assertEquals(0, snapshot.campusDevices.last().sample.serviceData181aLength)
    }

    @Test fun generalFloodDoesNotEvictCampusDevicesAndBothHistoriesAreBounded() {
        history.record(ad(1).copy(sensorId = "sensor 01", failure = "missing_181a")) { details }
        repeat(500) { history.record(ad(it + 2)) { details } }
        repeat(50) { history.record(ad(it + 602).copy(advertises181a = true)) { details } }

        val snapshot = history.snapshot()
        assertEquals(551L, snapshot.all.received)
        assertEquals(51L, snapshot.campus.received)
        assertEquals(40, snapshot.campusDevices.size)
        assertEquals(8, snapshot.otherDevices.size)
        assertTrue(snapshot.campusDevices.any { it.sample.sensorId == "sensor 01" })
    }

    @Test fun aDeviceMovesFromGeneralToCampusWithoutDuplicateRows() {
        history.record(ad(1)) { details }
        history.record(ad(1).copy(sensorId = "sensor 01", serviceData181aLength = 8, failure = null)) { details }
        history.record(ad(1).copy(receivedAtMillis = 5_000, elapsedMillis = 4_000)) {
            error("An unrelated frame must not displace the campus sample")
        }

        val snapshot = history.snapshot()
        assertTrue(snapshot.otherDevices.isEmpty())
        assertEquals(2L, snapshot.campus.received)
        assertEquals(1L, snapshot.campus.parsed)
        val row = snapshot.campusDevices.single()
        assertEquals(3L, row.received)
        assertEquals("sensor 01", row.sample.sensorId)
        assertEquals(5_000L, row.lastSeenMillis)
    }

    @Test fun repeatedAdvertisementsUpdateCountersAndLastSeenWithoutSamplingEveryFrame() {
        var samples = 0
        val first = ad(1).copy(sensorId = "sensor 01")
        fun receive(advertisement: BleAdvertisementDiagnostic) = history.record(advertisement) {
            samples++
            details
        }

        receive(first)
        repeat(999) { index ->
            receive(first.copy(elapsedMillis = index + 1L, receivedAtMillis = index + 1001L, rssi = -63))
        }
        val early = history.snapshot().campusDevices.single()
        assertEquals(1, samples)
        assertEquals(1_000L, early.received)
        assertEquals(1_999L, early.lastSeenMillis)
        assertEquals(-63, early.lastRssi)

        receive(first.copy(elapsedMillis = 1_000L, receivedAtMillis = 2_000L))
        assertEquals(2, samples)
        assertEquals(1_001L, history.snapshot().campusDevices.single().received)
    }

    @Test fun blankNameUsesCacheButDoesNotExpandNamesOrPacketLengths() {
        val validBytes = ByteArray(8)
        assertNotNull(SensorDataParser.parseAdvertisement(bleParsingName("", "sensor 01"), validBytes))
        assertEquals("sensor 01", bleParsingName(" \t", "sensor 01"))
        assertEquals("another device", bleParsingName("another device", "sensor 01"))
        assertNull(SensorDataParser.parseAdvertisement(bleParsingName("sensor_01", "sensor 01"), validBytes))
        assertNull(SensorDataParser.parseAdvertisement(bleParsingName("", "sensor 01"), ByteArray(13)))
        assertNull(SensorDataParser.parseAdvertisement(bleParsingName("", "Opensrc_team7"), ByteArray(13)))
        assertNull(bleParsingName(null, " "))
    }

    @Test fun hexSamplesAreUnsignedAndBounded() {
        assertEquals("00 1A FF", bleSampleHex(byteArrayOf(0, 0x1A, 0xFF.toByte())))
        assertEquals("", bleSampleHex(byteArrayOf()))
        assertEquals((List(16) { "AA" }).joinToString(" ") + " …", bleSampleHex(ByteArray(30) { 0xAA.toByte() }))
    }

    private fun ad(id: Int) = BleAdvertisementDiagnostic(
        macAddress = "address-$id",
        localName = null,
        parsingName = null,
        sensorId = null,
        rssi = -70,
        receivedAtMillis = 1_000L,
        elapsedMillis = 0L,
        advertises181a = false,
        serviceData181aLength = null,
        failure = "missing_name"
    )
}

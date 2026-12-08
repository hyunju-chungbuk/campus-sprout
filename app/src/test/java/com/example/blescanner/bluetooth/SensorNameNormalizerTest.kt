package com.example.blescanner.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SensorNameNormalizerTest {

    @Test fun everyOpenSourceNameMapsToOfficialName() {
        val expected = mapOf(
            "opensrc1" to "sensor 07",
            "opensrc2" to "sensor 15",
            "opensrc3" to "sensor 31",
            "opensrc4" to "sensor 32",
            "opensrc5" to "sensor 33"
        )
        for ((local, official) in expected) {
            assertEquals(official, SensorNameNormalizer.normalize(local))
            assertEquals(official, SensorNameNormalizer.normalize(" ${local.uppercase()} "))
            assertTrue(SensorNameNormalizer.isOpenSource(local))
        }
    }

    @Test fun labNamesUseTwoDigits() {
        assertEquals("sensor 07", SensorNameNormalizer.normalize("sensor 7"))
        assertEquals("sensor 07", SensorNameNormalizer.normalize("sensor 07"))
        assertEquals("sensor 18", SensorNameNormalizer.normalize("Sensor 18"))
        assertEquals("sensor 01", SensorNameNormalizer.normalize("sensor  1"))
        assertEquals("sensor 34", SensorNameNormalizer.normalize("sensor 34"))
        assertFalse(SensorNameNormalizer.isOpenSource("sensor 18"))
    }

    @Test fun unknownNamesAreRejected() {
        for (name in listOf(null, "", "  ", "sensor 0", "sensor 35", "sensor 100", "sensor18",
            "opensrc6", "Opensrc_team7", "sensor 1a")) {
            assertNull(name, SensorNameNormalizer.normalize(name))
        }
    }

    @Test fun onlyOpensrc3And4HaveZeroTemperatureFault() {
        assertTrue(SensorNameNormalizer.hasZeroTemperatureFault("opensrc3"))
        assertTrue(SensorNameNormalizer.hasZeroTemperatureFault("OPENSRC4"))
        for (name in listOf("opensrc1", "opensrc2", "opensrc5", "sensor 31", "sensor 32", null)) {
            assertFalse(name, SensorNameNormalizer.hasZeroTemperatureFault(name))
        }
    }
}

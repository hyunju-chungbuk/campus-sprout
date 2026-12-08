package com.example.blescanner.collection

import com.example.blescanner.collection.MeasuredAtPolicy.Source
import com.example.blescanner.data.api.BatchJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class MeasuredAtPolicyTest {
    private val sessionStart = 1_764_000_000_000L // 2025-11-24T16:00:00Z
    private val received = sessionStart + 120_000

    @Test fun sensorTimeWithinSixtySecondsAfterSessionStartIsUsed() {
        for (offset in listOf(-60L, -1L, 0L, 1L, 60L)) {
            val sensorSeconds = received / 1000 + offset
            val choice = MeasuredAtPolicy.choose(sensorSeconds, received, sessionStart)
            assertEquals(Source.SENSOR, choice.source)
            assertEquals(sensorSeconds * 1000, choice.millis)
        }
    }

    @Test fun phoneTimeWhenSensorClockIsOffOrZero() {
        for (sensorSeconds in listOf(received / 1000 - 61, received / 1000 + 61, 0L, 12_345L)) {
            val choice = MeasuredAtPolicy.choose(sensorSeconds, received, sessionStart)
            assertEquals(Source.PHONE, choice.source)
            assertEquals(received, choice.millis)
        }
    }

    @Test fun phoneTimeWhenSensorTimeIsBeforeSessionStartOrSessionUnknown() {
        val early = MeasuredAtPolicy.choose(sessionStart / 1000 - 1, sessionStart + 10_000, sessionStart)
        assertEquals(Source.PHONE, early.source)
        val unknown = MeasuredAtPolicy.choose(received / 1000, received, null)
        assertEquals(Source.PHONE, unknown.source)
    }

    /**
     * server/measurement_batches.py `_measurement` 의 시각 검사와 같은 규칙:
     * UTC_TIMESTAMP 정규식, measured_at >= max(세션 시작, 미션 시작), measured_at <= 서버 현재 + 60초.
     * 서버 세션 시작은 API-02 응답 전(휴대전화 sessionStart 이하), 서버 현재는 휴대전화가 받은 뒤
     * (receivedAt 이상)이므로 가장 엄격한 경우(서버 시작 = sessionStart, 서버 현재 = receivedAt)로 확인한다.
     */
    @Test fun chosenMeasuredAtAlwaysPassesServerTimeChecks() {
        val utc = Regex("""[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]{1,6})?(?:Z|\+00:00)""")
        for (receivedOffset in 0L..180_000L step 7_919L) {
            val receivedAt = sessionStart + receivedOffset
            for (skewSeconds in -300L..300L) {
                val choice = MeasuredAtPolicy.choose(receivedAt / 1000 + skewSeconds, receivedAt, sessionStart)
                val text = BatchJson.utcTimestamp(choice.millis)
                assertTrue(text, utc.matches(text))
                val measuredAt = Instant.parse(text).toEpochMilli()
                assertTrue("before_collection_start: $text", measuredAt >= sessionStart)
                assertTrue("future_measured_at: $text", measuredAt <= receivedAt + 60_000)
            }
        }
    }
}

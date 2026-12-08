package com.example.blescanner.data.api

import com.example.blescanner.SensorDataParser
import com.example.blescanner.SensorReading
import okhttp3.Dispatcher
import okhttp3.HttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class PublicSensorUploaderTest {
    private val server = MockWebServer()
    private val dispatcher = Dispatcher()
    private val failures = LinkedBlockingQueue<String>()
    private var now = 10_000L
    private lateinit var uploader: PublicSensorUploader

    @Before fun setUp() {
        server.start()
        uploader = PublicSensorUploader({ now }, { failures.add(it) }, server.url("/sensor/sensing/"), dispatcher)
    }

    @After fun tearDown() = server.shutdown()

    @Test fun labAdvertisementUsesExactGetQueryAndOriginalUnixSeconds() {
        val bytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(710).putShort(-512).putInt(TIMESTAMP.toInt()).array()
        val reading = checkNotNull(SensorDataParser.parseAdvertisement(" Sensor 3 ", bytes, -65, MAC.lowercase()))

        sendAndWait(reading, sender = "phone +/ 7")

        val request = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS))
        val url = checkNotNull(request.requestUrl)
        assertEquals("GET", request.method)
        assertEquals("/sensor/sensing/", url.encodedPath())
        assertEquals(0L, request.bodySize)
        assertNull(request.getHeader("X-Client-Id"))
        assertEquals(
            mapOf(
                "mac" to MAC, "sensor" to "sensor 03", "sender" to "phone +/ 7",
                "mode" to "mobile", "temp" to "-5.12", "co2" to "710", "time" to TIMESTAMP.toString(),
                "rssi" to "-65"
            ),
            url.queryParameterNames().associateWith { url.queryParameter(it) }
        )
        assertTrue(failures.isEmpty())
    }

    @Test fun openSourceUsesOfficialNameAndOmitsAbsentRssi() {
        val reading = openSource("opensrc1", temp100 = 2345)

        sendAndWait(reading)

        val url = requestUrl()
        assertEquals("sensor 07", url.queryParameter("sensor"))
        assertEquals("23.45", url.queryParameter("temp"))
        assertEquals("812", url.queryParameter("co2"))
        assertEquals(TIMESTAMP.toString(), url.queryParameter("time"))
        assertTrue("rssi" !in url.queryParameterNames())
    }

    @Test fun ignoresKnownFaultAndMissingRequiredDataButAcceptsNormalZeroTemperature() {
        uploader.send(openSource("opensrc3", 0), "phone")
        uploader.send(openSource("opensrc4", 0), "phone")
        uploader.send(reading().copy(macAddress = null), "phone")
        uploader.send(reading().copy(macAddress = "00:00:00:00:00:00"), "phone")
        uploader.send(reading(), null)
        uploader.send(reading().copy(deviceTimestamp = 0L), "phone")
        uploader.send(reading().copy(temperatureC = Double.NaN), "phone")
        assertEquals(0, dispatcher.runningCallsCount() + dispatcher.queuedCallsCount())

        sendAndWait(reading().copy(temperatureC = 0.0))
        assertEquals("0.0", requestUrl().queryParameter("temp"))
        assertEquals(1, server.requestCount)
    }

    @Test fun rateLimitsByMacAndSuppressesDuplicateObservationsAcrossMacChanges() {
        sendAndWait(reading())
        assertEquals(TIMESTAMP.toString(), requestUrl().queryParameter("time"))

        now += 1_999
        uploader.send(reading().copy(sensorId = "sensor 04", deviceTimestamp = TIMESTAMP + 1), "phone")
        assertEquals(0, dispatcher.runningCallsCount() + dispatcher.queuedCallsCount())

        now += 1
        sendAndWait(reading().copy(deviceTimestamp = TIMESTAMP + 1))
        assertEquals((TIMESTAMP + 1).toString(), requestUrl().queryParameter("time"))

        now += 2_000
        uploader.send(reading().copy(macAddress = "AA:BB:CC:DD:EE:02"), "phone")
        assertEquals(0, dispatcher.runningCallsCount() + dispatcher.queuedCallsCount())
        assertEquals(2, server.requestCount)
    }

    @Test fun publicUploadInFlightDoesNotBlockGameApiOrQueueAnotherReadingForThatSensor() {
        val releaseResponse = CountDownLatch(1)
        server.setDispatcher(object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                if (request.requestUrl?.queryParameter("time") == TIMESTAMP.toString()) {
                    releaseResponse.await(5, TimeUnit.SECONDS)
                }
                return success()
            }
        })
        val firstDone = waitForIdle()
        try {
            uploader.send(reading(), "phone")
            assertNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals(1, dispatcher.runningCallsCount())

            now += 2_000
            uploader.send(reading(TIMESTAMP + 1), "phone")
            assertEquals(1, dispatcher.runningCallsCount() + dispatcher.queuedCallsCount())

            MockWebServer().use { gameServer ->
                gameServer.start()
                gameServer.enqueue(MockResponse().setBody(
                    """{"status":"OK","message":"성공","data":{"accepted":1,"rejected":0,"distinctCount":1}}"""
                ))
                val api = OkHttpCampusApi(gameServer.url("/api/v1").toString(), { "client-123" })
                val batch = BatchJson.measurements("b001", listOf(TimedReading(reading(), TIMESTAMP * 1_000)))
                assertEquals(ApiResult.Success(BatchResponse(1, 0, 1, false)), api.sendBatch("cs001", batch))
                assertEquals("POST", gameServer.takeRequest(1, TimeUnit.SECONDS)?.method)
                assertEquals(1, dispatcher.runningCallsCount())
            }
        } finally {
            releaseResponse.countDown()
        }
        assertTrue(firstDone.await(3, TimeUnit.SECONDS))
        assertEquals(1, server.requestCount)

        val nextDone = waitForIdle()
        uploader.send(reading(TIMESTAMP + 1), "phone")
        assertTrue(nextDone.await(3, TimeUnit.SECONDS))
        assertEquals((TIMESTAMP + 1).toString(), requestUrl().queryParameter("time"))
    }

    @Test fun droppedResponseDoesNotResendObservationAndNewReadingCanStillBeSent() {
        sendAndWait(reading(), response = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertEquals("공용 센서 GET 연결 실패", failures.poll(1, TimeUnit.SECONDS))
        assertNotNull(server.takeRequest(1, TimeUnit.SECONDS))

        now += 2_000
        uploader.send(reading(), "phone")
        assertEquals(0, dispatcher.runningCallsCount() + dispatcher.queuedCallsCount())
        sendAndWait(reading().copy(deviceTimestamp = TIMESTAMP + 1))
        assertEquals((TIMESTAMP + 1).toString(), requestUrl().queryParameter("time"))
        assertEquals(2, server.requestCount)
    }

    @Test fun reportsHttpAndResponseErrorsWithoutFollowingRetryOrRedirect() {
        sendAndWait(reading(), response = MockResponse().setResponseCode(400))
        assertEquals("공용 센서 GET 오류 (HTTP 400)", failures.poll(1, TimeUnit.SECONDS))

        now += 2_000
        sendAndWait(reading(TIMESTAMP + 1), response = MockResponse().setResponseCode(503).setHeader("Retry-After", 0))
        assertEquals("공용 센서 GET 오류 (HTTP 503)", failures.poll(1, TimeUnit.SECONDS))

        now += 2_000
        sendAndWait(reading(TIMESTAMP + 2), response = MockResponse().setResponseCode(302).setHeader("Location", "/redirect"))
        assertEquals("공용 센서 GET 오류 (HTTP 302)", failures.poll(1, TimeUnit.SECONDS))

        now += 2_000
        sendAndWait(reading(TIMESTAMP + 3), response = MockResponse().setBody("invalid json"))
        assertEquals("공용 센서 GET 응답 형식 오류", failures.poll(1, TimeUnit.SECONDS))
        assertEquals(4, server.requestCount)
    }

    private fun waitForIdle(): CountDownLatch = CountDownLatch(1).also { latch ->
        dispatcher.setIdleCallback { latch.countDown() }
    }

    private fun sendAndWait(reading: SensorReading, sender: String = "phone", response: MockResponse = success()) {
        val done = waitForIdle()
        server.enqueue(response)
        uploader.send(reading, sender)
        assertTrue("공용 GET 요청이 끝나지 않았습니다.", done.await(4, TimeUnit.SECONDS))
    }

    private fun requestUrl(): HttpUrl = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS)?.requestUrl)

    private fun success() = MockResponse().setBody("""{"status":"success","message":"Data received","id":123}""")

    private fun reading(timestamp: Long = TIMESTAMP) = SensorReading("sensor 03", 21.0, 700, timestamp, macAddress = MAC)

    private fun openSource(name: String, temp100: Short): SensorReading {
        val bytes = ByteBuffer.allocate(15).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(temp100).putShort(0).put(0)
            .putShort(0).putShort(812).putInt(TIMESTAMP.toInt()).array()
        return checkNotNull(SensorDataParser.parseAdvertisement(name, bytes, macAddress = MAC))
    }

    private companion object {
        const val MAC = "AA:BB:CC:DD:EE:01"
        const val TIMESTAMP = 1_764_000_123L
    }
}

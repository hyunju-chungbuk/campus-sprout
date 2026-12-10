package com.example.blescanner.bridge

import com.example.blescanner.location.VisitStatus
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 함수 이름과 JSON 형태가 JS 브리지 계약과 정확히 일치해야 한다. */
class JsCallbacksTest {

    @Test fun callbackNamesMatchContract() {
        assertEquals("onCollectionState", JsCallbacks.ON_COLLECTION_STATE)
        assertEquals("onSensorReading", JsCallbacks.ON_SENSOR_READING)
        assertEquals("onVisitState", JsCallbacks.ON_VISIT_STATE)
        assertEquals("onMissionCompleted", JsCallbacks.ON_MISSION_COMPLETED)
        assertEquals("setCollecting", JsCallbacks.SET_COLLECTING)
        assertEquals("setNotice", JsCallbacks.SET_NOTICE)
        assertEquals("refreshAll", JsCallbacks.REFRESH_ALL)
    }

    @Test fun collectionStateShape() {
        val text = JsCallbacks.collectionStateJson(CollectionState(CollectionPhase.COLLECTING))
        assertSameJson("""{"state":"collecting","error":null}""", text)
        val json = JSONObject(text)
        assertEquals(setOf("state", "error"), json.keyNames())
        assertTrue(json.isNull("error"))
        assertSameJson("""{"state":"idle","error":null}""", JsCallbacks.collectionStateJson(CollectionState.IDLE))
    }

    @Test fun collectionErrorValues() {
        val expected = listOf("PERMISSION_DENIED", "BLUETOOTH_OFF", "NO_SENSOR", "SERVER_ERROR")
        assertEquals(expected, CollectionError.entries.map { it.name })
        for (error in CollectionError.entries) {
            val json = JSONObject(JsCallbacks.collectionStateJson(CollectionState(CollectionPhase.IDLE, error)))
            assertEquals("idle", json.getString("state"))
            assertEquals(error.name, json.getString("error"))
        }
    }

    @Test fun sensorReadingShape() {
        assertSameJson(
            """{"sensorId":"sensor 18","temperatureC":25.1,"co2Ppm":710,"rssi":-65}""",
            JsCallbacks.sensorReadingJson("sensor 18", 25.1, 710, -65)
        )
        val json = JSONObject(JsCallbacks.sensorReadingJson("sensor 31", 24.0, 800, null))
        assertEquals(setOf("sensorId", "temperatureC", "co2Ppm", "rssi"), json.keyNames())
        assertTrue(json.isNull("rssi"))
    }

    @Test fun visitStateShapeAndMapping() {
        assertEquals("""{"status":"ok"}""", JsCallbacks.visitStateJson(VisitWireStatus.OK))
        assertEquals(VisitWireStatus.OK, VisitWireStatus.from(VisitStatus.RECORDED))
        assertEquals(VisitWireStatus.OK, VisitWireStatus.from(VisitStatus.WAITING))
        assertEquals(VisitWireStatus.PERMISSION_DENIED, VisitWireStatus.from(VisitStatus.PERMISSION))
        assertEquals(VisitWireStatus.LOW_ACCURACY, VisitWireStatus.from(VisitStatus.LOW_ACCURACY))
        assertEquals(VisitWireStatus.NO_FIX, VisitWireStatus.from(VisitStatus.NO_FIX))
        assertEquals(VisitWireStatus.NO_FIX, VisitWireStatus.from(VisitStatus.DISABLED))
        assertEquals(VisitWireStatus.NO_FIX, VisitWireStatus.from(VisitStatus.UNAVAILABLE))
        assertEquals(listOf("ok", "permission_denied", "low_accuracy", "no_fix"),
            VisitWireStatus.entries.map { it.wire })
    }

    @Test fun everyCallIsGuardedWithTypeof() {
        val scripts = mapOf(
            "onCollectionState" to JsCallbacks.collectionStateScript(CollectionState.IDLE),
            "onSensorReading" to JsCallbacks.sensorReadingScript("sensor 01", 20.0, 500, -60),
            "onVisitState" to JsCallbacks.visitStateScript(VisitWireStatus.OK),
            "onMissionCompleted" to JsCallbacks.missionCompletedScript(),
            "setCollecting" to JsCallbacks.setCollectingScript(true),
            "setNotice" to JsCallbacks.setNoticeScript("미션 완료!"),
            "refreshAll" to JsCallbacks.refreshAllScript()
        )
        for ((name, script) in scripts) {
            assertTrue(script, script.startsWith("if (typeof window.$name === 'function') window.$name("))
            assertTrue(script, script.endsWith(");"))
        }
    }

    @Test fun jsonCallbacksReceiveQuotedJsonString() {
        val script = JsCallbacks.collectionStateScript(CollectionState.IDLE)
        assertTrue(script.startsWith("if (typeof window.onCollectionState === 'function') window.onCollectionState(\""))
        assertSameJson("""{"state":"idle","error":null}""", decodeJsString(argumentOf(script)))
        val argument = argumentOf(JsCallbacks.visitStateScript(VisitWireStatus.LOW_ACCURACY))
        assertEquals("low_accuracy", JSONObject(decodeJsString(argument)).getString("status"))
    }

    @Test fun argumentlessAndBooleanCallbacks() {
        assertEquals(
            "if (typeof window.onMissionCompleted === 'function') window.onMissionCompleted();",
            JsCallbacks.missionCompletedScript()
        )
        assertEquals(
            "if (typeof window.refreshAll === 'function') window.refreshAll();",
            JsCallbacks.refreshAllScript()
        )
        assertEquals("true", argumentOf(JsCallbacks.setCollectingScript(true)))
        assertEquals("false", argumentOf(JsCallbacks.setCollectingScript(false)))
    }

    @Test fun noticeIsEscapedJsString() {
        val text = "서버 \"연결\"\n</script>'); alert(1); //"
        val argument = argumentOf(JsCallbacks.setNoticeScript(text))
        assertTrue(argument.startsWith("\"") && argument.endsWith("\""))
        assertTrue('\n' !in argument)
        assertTrue("</script>" !in argument)
        assertEquals(text, decodeJsString(argument))
    }

    @Test fun hostileSensorTextIsEscaped() {
        val id = "x\"</script>\n'); alert(1); //"
        val argument = argumentOf(JsCallbacks.sensorReadingScript(id, 1.0, 1, 1))
        // 인자는 하나의 JS 문자열 리터럴이어야 하고, 풀면 같은 JSON 이 나와야 한다.
        assertTrue(argument.startsWith("\"") && argument.endsWith("\""))
        assertTrue('\n' !in argument)
        assertEquals(id, JSONObject(decodeJsString(argument)).getString("sensorId"))
    }

    @Test fun noticesAreKorean() {
        assertEquals("블루투스를 켜 주세요", Notices.forError(CollectionError.BLUETOOTH_OFF))
        assertEquals("센서를 찾지 못했어요", Notices.forError(CollectionError.NO_SENSOR))
        assertEquals("서버 연결에 실패했어요", Notices.forError(CollectionError.SERVER_ERROR))
        assertEquals("미션 완료!", Notices.MISSION_COMPLETED)
        assertEquals("준비 중이에요", Notices.NOT_READY)
    }

    private fun argumentOf(script: String): String =
        script.substringAfter(") window.").substringAfter('(').removeSuffix(");")

    /** JS 문자열 리터럴(JSON 문자열과 같은 규칙)을 원래 문자열로 되돌린다. */
    private fun decodeJsString(literal: String): String = JSONObject("{\"v\":$literal}").getString("v")
}

/** 키 순서와 상관없이 같은 JSON 인지 비교한다 (JVM 의 org.json 은 순서를 보장하지 않음). */
private fun assertSameJson(expected: String, actual: String) {
    val e = JSONObject(expected)
    val a = JSONObject(actual)
    assertEquals(e.keyNames(), a.keyNames())
    for (key in e.keyNames()) assertEquals("$key: $actual", e.get(key), a.get(key))
}

private fun JSONObject.keyNames(): Set<String> = keys().asSequence().toSet()

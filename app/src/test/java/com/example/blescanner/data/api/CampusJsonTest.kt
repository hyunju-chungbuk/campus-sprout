package com.example.blescanner.data.api

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class CampusJsonTest {
    @Test fun parsesApi01SensorsWithMissingCoordinates() {
        val data = JSONObject(
            """{"sensors":[{"sensorId":"sensor 18","lat":36.6275,"lon":127.4532,"enabled":true},
               {"sensorId":"sensor 20","lat":null,"lon":null,"enabled":true}]}"""
        )
        assertEquals(
            listOf(
                SensorInfo("sensor 18", 36.6275, 127.4532, true),
                SensorInfo("sensor 20", null, null, true)
            ),
            CampusJson.parseSensors(data)
        )
    }

    @Test fun parsesApi05Mission() {
        val data = JSONObject(
            """{"missionId":"m001","sensorIds":["sensor 18","sensor 19"],"distinctCount":2,"goal":5,
               "state":"collecting","averageDistanceMeters":null,"reward":null}"""
        )
        assertEquals(
            MissionSnapshot("m001", listOf("sensor 18", "sensor 19"), 2, 5, "collecting"),
            CampusJson.parseMission(data)
        )
    }

    @Test fun errorMessageFromCommonResponse() {
        assertEquals("이미 수집 중인 세션이 있습니다.",
            CampusJson.message("""{"status":"ERROR","message":"이미 수집 중인 세션이 있습니다.","data":null}"""))
        assertEquals("", CampusJson.message("<html>"))
    }
}

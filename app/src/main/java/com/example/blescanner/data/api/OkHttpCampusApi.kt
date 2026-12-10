package com.example.blescanner.data.api

import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** [CampusApi]·[CollectionApi] 의 OkHttp 구현. 모든 요청에 X-Client-Id 헤더를 붙인다. */
open class OkHttpCampusApi(
    private val baseUrl: String,
    private val clientId: () -> String,
    protected val client: OkHttpClient = defaultClient()
) : CampusApi, CollectionApi {

    override fun fetchSensors(): ApiResult<List<SensorInfo>> =
        execute(get("/sensors"), CampusJson::parseSensors)

    override fun fetchCurrentMission(): ApiResult<MissionSnapshot> =
        execute(get("/mission/current"), CampusJson::parseMission)

    override fun startSession(): ApiResult<String> =
        execute(post("/collection/sessions", EMPTY_BODY), CampusJson::parseSessionId)

    override fun sendBatch(sessionId: String, body: String): ApiResult<BatchResponse> =
        execute(post("/collection/sessions/${encode(sessionId)}/measurements", body), CampusJson::parseBatch)

    override fun closeSession(sessionId: String): ApiResult<Unit> =
        execute(post("/collection/sessions/${encode(sessionId)}/close", EMPTY_BODY)) { data ->
            if (data.getString("state") != "closed" || data.getString("sessionId") != sessionId) {
                throw JSONException("API-04 did not confirm the requested session was closed")
            }
        }

    private fun encode(segment: String): String =
        java.net.URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    protected fun get(path: String): Request = request(path).get().build()

    protected fun post(path: String, json: String): Request =
        request(path).post(RequestBody.create(JSON, json)).build()

    private fun request(path: String): Request.Builder =
        Request.Builder()
            .url(baseUrl.trimEnd('/') + path)
            .header("X-Client-Id", clientId())
            .header("Accept", "application/json")

    protected fun <T> execute(request: Request, parse: (JSONObject) -> T): ApiResult<T> =
        try {
            client.newCall(request).execute().use { response ->
                val body = response.body()?.string().orEmpty()
                if (!response.isSuccessful) {
                    ApiResult.HttpError(response.code(), CampusJson.message(body), CampusJson.errorRejections(body))
                } else {
                    ApiResult.Success(parse(JSONObject(body).getJSONObject("data")))
                }
            }
        } catch (error: IOException) {
            ApiResult.NetworkError(error)
        } catch (error: JSONException) {
            ApiResult.NetworkError(error)
        }

    companion object {
        val JSON: MediaType = MediaType.get("application/json; charset=utf-8")
        private const val EMPTY_BODY = "{}"

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }
}

/** 자체 서버 응답의 JSON 변환. 단위 테스트할 수 있도록 분리했다. */
object CampusJson {
    fun parseSensors(data: JSONObject): List<SensorInfo> {
        val array = data.getJSONArray("sensors")
        return List(array.length()) { index ->
            val item = array.getJSONObject(index)
            SensorInfo(
                sensorId = item.getString("sensorId"),
                lat = item.optDoubleOrNull("lat"),
                lon = item.optDoubleOrNull("lon"),
                enabled = item.optBoolean("enabled", false)
            )
        }
    }

    fun parseMission(data: JSONObject): MissionSnapshot {
        val ids = data.optJSONArray("sensorIds")
        val sensorIds = if (ids == null) emptyList() else List(ids.length()) { ids.getString(it) }
        return MissionSnapshot(
            missionId = data.getString("missionId"),
            sensorIds = sensorIds,
            distinctCount = data.optInt("distinctCount", sensorIds.size),
            goal = data.optInt("goal", 5),
            state = data.getString("state")
        )
    }

    /** API-02 응답 data → sessionId */
    fun parseSessionId(data: JSONObject): String = data.getString("sessionId")

    /** API-03 응답 data. 측정값 응답과 완료 승인 응답 모두 처리한다. */
    fun parseBatch(data: JSONObject): BatchResponse = BatchResponse(
        accepted = data.optInt("accepted", 0),
        rejected = data.optInt("rejected", 0),
        distinctCount = data.getInt("distinctCount"),
        missionCompleted = data.optString("state") == MissionSnapshot.STATE_COMPLETED,
        rejectedMeasurements = parseRejections(data)
    )

    /** data.rejectedMeasurements → 목록. 없으면 빈 목록. */
    fun parseRejections(data: JSONObject?): List<RejectedMeasurement> {
        val array = data?.optJSONArray("rejectedMeasurements") ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val item = array.optJSONObject(index) ?: return@mapNotNull null
            val measurement = item.optJSONObject("measurement")
            RejectedMeasurement(
                index = item.optInt("index", -1),
                sensorId = measurement?.optString("sensorId")?.takeIf { it.isNotEmpty() },
                reason = item.optString("reason", "")
            )
        }
    }

    /** 오류 응답 {status:"ERROR", message, data:{rejectedMeasurements:[..]}} 의 거부 목록. */
    fun errorRejections(body: String): List<RejectedMeasurement> = try {
        parseRejections(JSONObject(body).optJSONObject("data"))
    } catch (_: JSONException) {
        emptyList()
    }

    fun message(body: String): String = try {
        JSONObject(body).optString("message", "")
    } catch (_: JSONException) {
        ""
    }

    private fun JSONObject.optDoubleOrNull(key: String): Double? =
        if (!has(key) || isNull(key)) null else optDouble(key).takeIf { it.isFinite() }
}

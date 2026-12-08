package com.example.blescanner.data.api

import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** [CampusApi] 의 OkHttp 구현. 모든 요청에 X-Client-Id 헤더를 붙인다. */
open class OkHttpCampusApi(
    private val baseUrl: String,
    private val clientId: () -> String,
    protected val client: OkHttpClient = defaultClient()
) : CampusApi {

    override fun fetchSensors(): ApiResult<List<SensorInfo>> =
        execute(get("/sensors"), CampusJson::parseSensors)

    override fun fetchCurrentMission(): ApiResult<MissionSnapshot> =
        execute(get("/mission/current"), CampusJson::parseMission)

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
                    ApiResult.HttpError(response.code(), CampusJson.message(body))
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

    fun message(body: String): String = try {
        JSONObject(body).optString("message", "")
    } catch (_: JSONException) {
        ""
    }

    private fun JSONObject.optDoubleOrNull(key: String): Double? =
        if (!has(key) || isNull(key)) null else optDouble(key).takeIf { it.isFinite() }
}

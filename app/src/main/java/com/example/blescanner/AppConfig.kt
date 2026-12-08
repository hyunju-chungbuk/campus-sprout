package com.example.blescanner

/**
 * 서버 주소와 WebView 시작 주소를 읽는 유일한 곳.
 * 값은 BuildConfig 에서 오며 `-Pcampus.serverBaseUrl=...` / `-Pcampus.webStartUrl=...` 로 바꿀 수 있다.
 */
object AppConfig {
    /** 자체 Flask API 주소 (`/api/v1` 포함, 끝의 `/` 없음). */
    val serverBaseUrl: String = BuildConfig.SERVER_BASE_URL.trimEnd('/')

    /** WebView 게임의 시작 페이지. */
    val webStartUrl: String = BuildConfig.WEB_START_URL

    /** 번들된 web/ 파일을 WebViewAssetLoader 로 제공하는 호스트. */
    const val ASSET_HOST = "appassets.androidplatform.net"
    const val ASSET_PATH = "/assets/"

    /** 네이티브 브리지가 이동할 수 있는 페이지 (web/ 아래 파일). */
    const val HOME_PAGE = "home.html"
    const val COLLECTION_PAGE = "collection.html"
    const val MISSION_PAGE = "mission.html"
    const val SENSOR_MAP_PAGE = "sensor-map.html"
}

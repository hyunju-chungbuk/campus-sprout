package com.example.blescanner.location

import com.example.blescanner.bluetooth.SensorNameNormalizer

/**
 * BLE 광고에서 캠퍼스 센서를 식별한다 (api-spec 5.2 공용 BLE 포맷):
 * Service UUID 0x181A, "sensor NN" 은 8바이트, opensrc1~5 는 13바이트 이상.
 * 이름 정규화는 [SensorNameNormalizer] 를 그대로 쓴다.
 */
object VisitSensorProtocol {
    const val SERVICE_UUID = "0000181a-0000-1000-8000-00805f9b34fb"

    const val LAB_PAYLOAD_BYTES = 8
    const val OPEN_SOURCE_MIN_PAYLOAD_BYTES = 13

    /** 공식 "sensor NN" 이름. 알 수 없는 이름이면 null. */
    fun officialName(localName: String?): String? = SensorNameNormalizer.normalize(localName)

    fun isOpenSource(localName: String?): Boolean = SensorNameNormalizer.isOpenSource(localName)

    /** Local name 과 0x181A 페이로드 길이가 모두 포맷에 맞을 때의 공식 이름. */
    fun officialNameForVisit(localName: String?, payload: ByteArray?): String? {
        val official = officialName(localName) ?: return null
        val size = payload?.size ?: return null
        val validLength = if (isOpenSource(localName)) {
            size >= OPEN_SOURCE_MIN_PAYLOAD_BYTES
        } else {
            size == LAB_PAYLOAD_BYTES
        }
        return official.takeIf { validLength }
    }
}

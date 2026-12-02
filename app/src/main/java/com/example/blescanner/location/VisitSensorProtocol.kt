package com.example.blescanner.location

import java.util.Locale

/**
 * BLE 광고에서 캠퍼스 센서를 식별한다 (api-spec 5.2 공용 BLE 포맷):
 * Service UUID 0x181A, "sensor NN" 은 8바이트, opensrc1~5 는 13바이트 이상.
 *
 * feature/location 에서 누락되어 MainActivity/SensorBleClient 가 참조하던 클래스를 복구했다.
 * 패킷 전체 파싱은 BLE 모듈이 담당한다.
 */
object VisitSensorProtocol {
    const val SERVICE_UUID = "0000181a-0000-1000-8000-00805f9b34fb"

    const val LAB_PAYLOAD_BYTES = 8
    const val OPEN_SOURCE_MIN_PAYLOAD_BYTES = 13

    private val OPEN_SOURCE_NAMES = mapOf(
        "opensrc1" to "sensor 07",
        "opensrc2" to "sensor 15",
        "opensrc3" to "sensor 31",
        "opensrc4" to "sensor 32",
        "opensrc5" to "sensor 33"
    )
    private val LAB_NAME = Regex("""sensor\s+([0-9]{1,2})""")

    /** 공식 "sensor NN" 이름. 알 수 없는 이름이면 null. */
    fun officialName(localName: String?): String? {
        val name = localName?.trim()?.lowercase(Locale.ROOT) ?: return null
        OPEN_SOURCE_NAMES[name]?.let { return it }
        val number = LAB_NAME.matchEntire(name)?.groupValues?.get(1)?.toInt() ?: return null
        return if (number in 1..34) String.format(Locale.ROOT, "sensor %02d", number) else null
    }

    fun isOpenSource(localName: String?): Boolean =
        localName?.trim()?.lowercase(Locale.ROOT) in OPEN_SOURCE_NAMES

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

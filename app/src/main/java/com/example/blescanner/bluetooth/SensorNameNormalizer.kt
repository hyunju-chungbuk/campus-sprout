package com.example.blescanner.bluetooth

import java.util.Locale

/**
 * BLE 광고 이름을 공식 "sensor NN" 이름으로 정규화한다 (FR-03, api-spec 부록 B).
 * opensrc1~5 는 정해진 번호로 바꾸고, 나머지 "sensor N" 은 두 자리 번호로 맞춘다.
 * MAC 주소는 보조 정보일 뿐 이름을 정하는 데 쓰지 않는다.
 */
object SensorNameNormalizer {
    private val OPEN_SOURCE_NAMES = mapOf(
        "opensrc1" to "sensor 07",
        "opensrc2" to "sensor 15",
        "opensrc3" to "sensor 31",
        "opensrc4" to "sensor 32",
        "opensrc5" to "sensor 33"
    )

    /** 온도·습도가 0 으로 잘못 나오는 알려진 오류가 있는 센서. */
    private val ZERO_TEMPERATURE_FAULT = setOf("opensrc3", "opensrc4")

    private val LAB_NAME = Regex("""sensor\s+([0-9]{1,2})""")
    private const val MIN_NUMBER = 1
    private const val MAX_NUMBER = 34

    /** 공식 이름. 알 수 없는 이름이면 null. */
    fun normalize(localName: String?): String? {
        val name = key(localName) ?: return null
        OPEN_SOURCE_NAMES[name]?.let { return it }
        val number = LAB_NAME.matchEntire(name)?.groupValues?.get(1)?.toInt() ?: return null
        return if (number in MIN_NUMBER..MAX_NUMBER) String.format(Locale.ROOT, "sensor %02d", number) else null
    }

    /** opensrc1~5 (13바이트 포맷) 인지. */
    fun isOpenSource(localName: String?): Boolean = key(localName) in OPEN_SOURCE_NAMES

    /** opensrc3·4 처럼 온도 0 오류가 알려진 센서인지. */
    fun hasZeroTemperatureFault(localName: String?): Boolean = key(localName) in ZERO_TEMPERATURE_FAULT

    private fun key(localName: String?): String? =
        localName?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
}

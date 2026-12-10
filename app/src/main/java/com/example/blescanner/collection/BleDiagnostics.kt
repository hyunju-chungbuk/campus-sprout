package com.example.blescanner.collection

data class BleAdvertisementDiagnostic(
    val macAddress: String?,
    val localName: String?,
    val parsingName: String?,
    val sensorId: String?,
    val rssi: Int,
    val receivedAtMillis: Long,
    val elapsedMillis: Long,
    val advertises181a: Boolean,
    val serviceData181aLength: Int?,
    val failure: String?
) {
    // For diagnostics only. This is not an input to the parser or visit validation.
    val isCampusCandidate: Boolean get() = sensorId != null || advertises181a || serviceData181aLength != null
}

data class BleCachedName(val name: String?, val status: String)

data class BleServiceDataSample(val uuid: String, val length: Int, val sampleHex: String)

data class BleAdvertisementDetails(
    val cachedName: BleCachedName,
    val serviceUuids: List<String>,
    val serviceData: List<BleServiceDataSample>
)

data class BleDeviceDiagnostic(
    val sample: BleAdvertisementDiagnostic,
    val details: BleAdvertisementDetails,
    val received: Long,
    val lastSeenMillis: Long,
    val lastRssi: Int
)

data class BleDiagnosticCounts(
    val received: Long,
    val parsed: Long,
    val advertises181a: Long,
    val has181aData: Long,
    val failures: Map<String, Long>
)

data class BleDiagnostics(
    val all: BleDiagnosticCounts,
    val campus: BleDiagnosticCounts,
    val campusDevices: List<BleDeviceDiagnostic>,
    val otherDevices: List<BleDeviceDiagnostic>
)

internal fun bleParsingName(localName: String?, cachedName: String?): String? =
    localName?.takeUnless { it.isBlank() } ?: cachedName?.takeUnless { it.isBlank() }

internal fun bleSampleHex(bytes: ByteArray): String = buildString {
    val digits = "0123456789ABCDEF"
    for (index in 0 until minOf(bytes.size, 16)) {
        if (index > 0) append(' ')
        val byte = bytes[index].toInt() and 0xFF
        append(digits[byte ushr 4])
        append(digits[byte and 0x0F])
    }
    if (bytes.size > 16) append(" …")
}

/** Session-local counters and bounded histories keyed by the address reported by Android. */
internal class BleDiagnosticHistory {
    private class Counts {
        var received = 0L
        var parsed = 0L
        var advertises181a = 0L
        var has181aData = 0L
        private val failures = linkedMapOf<String, Long>()

        fun record(ad: BleAdvertisementDiagnostic) {
            received++
            if (ad.failure == null) parsed++
            else failures[ad.failure] = (failures[ad.failure] ?: 0L) + 1
            if (ad.advertises181a) advertises181a++
            if (ad.serviceData181aLength != null) has181aData++
        }

        fun snapshot() = BleDiagnosticCounts(received, parsed, advertises181a, has181aData, failures.toMap())
    }

    private class Device(
        var sample: BleAdvertisementDiagnostic,
        var details: BleAdvertisementDetails,
        var received: Long
    ) {
        var lastSeenMillis = sample.receivedAtMillis
        var lastRssi = sample.rssi
        var identified = sample.sensorId != null

        fun snapshot() = BleDeviceDiagnostic(sample, details, received, lastSeenMillis, lastRssi)
    }

    private val all = Counts()
    private val campus = Counts()
    private val campusDevices = linkedMapOf<String?, Device>()
    private val otherDevices = linkedMapOf<String?, Device>()

    fun record(ad: BleAdvertisementDiagnostic, details: () -> BleAdvertisementDetails) {
        val key = ad.macAddress
        val isCampusDevice = ad.isCampusCandidate || (key != null && key in campusDevices)
        all.record(ad)
        if (isCampusDevice) campus.record(ad)

        val devices = if (isCampusDevice) campusDevices else otherDevices
        // A later frame can identify a device already seen in the general history.
        val initialCount = if (isCampusDevice && key != null) otherDevices.remove(key)?.received ?: 0L else 0L
        val current = devices.remove(key)
        val device = current ?: Device(ad, details(), initialCount)
        if (current != null && (ad.isCampusCandidate || !isCampusDevice) &&
            ad.elapsedMillis - device.sample.elapsedMillis >= SAMPLE_INTERVAL_MILLIS
        ) {
            device.sample = ad
            device.details = details()
        }
        device.received++
        device.lastSeenMillis = ad.receivedAtMillis
        device.lastRssi = ad.rssi
        device.identified = device.identified || ad.sensorId != null
        devices[key] = device
        val limit = if (isCampusDevice) CAMPUS_LIMIT else OTHER_LIMIT
        if (devices.size > limit) {
            val oldest = devices.entries.firstOrNull { !it.value.identified } ?: devices.entries.first()
            devices.remove(oldest.key)
        }
    }

    fun snapshot() = BleDiagnostics(
        all.snapshot(), campus.snapshot(),
        campusDevices.values.map { it.snapshot() }.asReversed(),
        otherDevices.values.map { it.snapshot() }.asReversed()
    )

    private companion object {
        const val CAMPUS_LIMIT = 40
        const val OTHER_LIMIT = 8
        const val SAMPLE_INTERVAL_MILLIS = 1_000L
    }
}

package com.example.blescanner.collection

import com.example.blescanner.data.api.SensorInfo

enum class BatchDeliveryStatus(val wire: String) {
    SENT("sent"), RETRY("retry"), REJECTED("rejected"), FAILED("failed")
}

data class BatchDelivery(
    val batchId: String,
    val status: BatchDeliveryStatus,
    val accepted: Int? = null,
    val rejected: Int? = null,
    val detail: String? = null
)

enum class CloseStage(val wire: String) {
    MEASUREMENTS("measurements"), MISSION_LOOKUP("mission_lookup"), REWARD("reward"), SESSION_CLOSE("session_close")
}

data class CloseProgress(val stage: CloseStage, val error: String? = null, val retryInSeconds: Long? = null)

data class CollectionReport(
    val sensors: List<SensorInfo>? = null,
    val sensorLookupFailed: Boolean = false,
    val batches: List<BatchDelivery> = emptyList(),
    val ble: BleDiagnostics? = null,
    val close: CloseProgress? = null
)

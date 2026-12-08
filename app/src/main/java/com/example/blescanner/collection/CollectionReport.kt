package com.example.blescanner.collection

import com.example.blescanner.data.api.SensorInfo

enum class BatchDeliveryStatus(val wire: String) {
    SENT("sent"), RETRY("retry"), REJECTED("rejected"), FAILED("failed")
}

data class BatchDelivery(
    val batchId: String,
    val status: BatchDeliveryStatus,
    val accepted: Int? = null,
    val rejected: Int? = null
)

data class CollectionReport(
    val sensors: List<SensorInfo>? = null,
    val sensorLookupFailed: Boolean = false,
    val batches: List<BatchDelivery> = emptyList()
)

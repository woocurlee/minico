package com.minico.domain

data class RequestMetric(
    val id: Long = 0,
    val serviceName: String,
    val bucketTime: String,
    val totalCount: Long = 0,
    val successCount: Long = 0,
    val clientErrorCount: Long = 0,
    val serverErrorCount: Long = 0,
    val totalLatencyMs: Long = 0,
) {
    val avgLatencyMs: Double
        get() = if (totalCount > 0) totalLatencyMs.toDouble() / totalCount else 0.0
}

data class MetricsSummary(
    val serviceName: String,
    val period: String,
    val totalRequests: Long,
    val successRequests: Long,
    val clientErrors: Long,
    val serverErrors: Long,
    val avgLatencyMs: Double,
    val dataPoints: List<RequestMetric>,
)

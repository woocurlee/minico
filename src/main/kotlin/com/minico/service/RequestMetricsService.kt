package com.minico.service

import com.minico.domain.MetricsSummary
import com.minico.domain.RequestMetric
import com.minico.repository.RequestMetricRepository
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

data class RequestRecord(
    val statusCode: Int,
    val latencyMs: Long,
    val timestamp: LocalDateTime = LocalDateTime.now(),
)

@Service
class RequestMetricsService(
    private val metricsRepo: RequestMetricRepository,
) {
    private val pendingRecords = ConcurrentHashMap<String, MutableList<RequestRecord>>()
    private val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:00")

    fun record(
        serviceName: String,
        statusCode: Int,
        latencyMs: Long,
        timestamp: LocalDateTime = LocalDateTime.now(),
    ) {
        pendingRecords
            .getOrPut(serviceName) { mutableListOf() }
            .add(RequestRecord(statusCode, latencyMs, timestamp))
    }

    @Scheduled(fixedDelay = 60_000)
    fun flush() {
        pendingRecords.forEach { (serviceName, records) ->
            if (records.isEmpty()) return@forEach
            val snapshot =
                synchronized(records) {
                    val copy = records.toList()
                    records.clear()
                    copy
                }
            snapshot
                .groupBy { fmt.format(it.timestamp) }
                .forEach { (bucketTime, bucketRecords) ->
                    val metric =
                        RequestMetric(
                            serviceName = serviceName,
                            bucketTime = bucketTime,
                            totalCount = bucketRecords.size.toLong(),
                            successCount = bucketRecords.count { it.statusCode in 200..299 }.toLong(),
                            clientErrorCount = bucketRecords.count { it.statusCode in 400..499 }.toLong(),
                            serverErrorCount = bucketRecords.count { it.statusCode in 500..599 }.toLong(),
                            totalLatencyMs = bucketRecords.sumOf { it.latencyMs },
                        )
                    metricsRepo.upsert(metric)
                }
        }
    }

    fun getSummary(
        serviceName: String,
        period: String,
    ): MetricsSummary {
        val since =
            when (period) {
                "1h" -> LocalDateTime.now().minusHours(1)
                "24h" -> LocalDateTime.now().minusHours(24)
                "7d" -> LocalDateTime.now().minusDays(7)
                else -> LocalDateTime.now().minusHours(1)
            }
        val sinceStr = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:00").format(since)
        val data = metricsRepo.findByServiceAndPeriod(serviceName, sinceStr)

        return MetricsSummary(
            serviceName = serviceName,
            period = period,
            totalRequests = data.sumOf { it.totalCount },
            successRequests = data.sumOf { it.successCount },
            clientErrors = data.sumOf { it.clientErrorCount },
            serverErrors = data.sumOf { it.serverErrorCount },
            avgLatencyMs =
                data.takeIf { it.isNotEmpty() }?.let { list ->
                    list.sumOf { it.totalLatencyMs }.toDouble() / list.sumOf { it.totalCount }.coerceAtLeast(1)
                } ?: 0.0,
            dataPoints = data,
        )
    }
}

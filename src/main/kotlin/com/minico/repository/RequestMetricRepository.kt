package com.minico.repository

import com.minico.domain.RequestMetric
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Repository

@Repository
class RequestMetricRepository(
    private val jdbc: JdbcTemplate,
) {
    private val rowMapper =
        RowMapper { rs, _ ->
            RequestMetric(
                id = rs.getLong("id"),
                serviceName = rs.getString("service_name"),
                bucketTime = rs.getString("bucket_time"),
                totalCount = rs.getLong("total_count"),
                successCount = rs.getLong("success_count"),
                clientErrorCount = rs.getLong("client_error_count"),
                serverErrorCount = rs.getLong("server_error_count"),
                totalLatencyMs = rs.getLong("total_latency_ms"),
            )
        }

    fun findByServiceAndPeriod(
        serviceName: String,
        since: String,
    ): List<RequestMetric> =
        jdbc.query(
            "SELECT * FROM request_metrics WHERE service_name=? AND bucket_time>=? ORDER BY bucket_time",
            rowMapper,
            serviceName,
            since,
        )

    fun upsert(metric: RequestMetric) {
        jdbc.update(
            """INSERT INTO request_metrics
               (service_name, bucket_time, total_count, success_count, client_error_count, server_error_count, total_latency_ms)
               VALUES (?,?,?,?,?,?,?)
               ON CONFLICT(service_name, bucket_time) DO UPDATE SET
               total_count        = total_count + excluded.total_count,
               success_count      = success_count + excluded.success_count,
               client_error_count = client_error_count + excluded.client_error_count,
               server_error_count = server_error_count + excluded.server_error_count,
               total_latency_ms   = total_latency_ms + excluded.total_latency_ms""",
            metric.serviceName,
            metric.bucketTime,
            metric.totalCount,
            metric.successCount,
            metric.clientErrorCount,
            metric.serverErrorCount,
            metric.totalLatencyMs,
        )
    }

    fun deleteOlderThan(cutoffTime: String) {
        jdbc.update("DELETE FROM request_metrics WHERE bucket_time < ?", cutoffTime)
    }
}

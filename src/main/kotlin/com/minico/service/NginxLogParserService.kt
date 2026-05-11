package com.minico.service

import com.minico.config.MinicoProperties
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.io.File
import java.util.concurrent.ConcurrentHashMap

@Service
class NginxLogParserService(
    private val props: MinicoProperties,
    private val metricsService: RequestMetricsService,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val offsets = ConcurrentHashMap<String, Long>()

    @Scheduled(fixedDelay = 60_000)
    fun parseAll() {
        props.nginxLogs.forEach { (serviceName, logPath) ->
            try {
                parse(serviceName, File(logPath))
            } catch (e: Exception) {
                log.warn("Failed to parse nginx log for $serviceName: ${e.message}")
            }
        }
    }

    private fun parse(serviceName: String, file: File) {
        if (!file.exists()) return

        val fileSize = file.length()
        val lastOffset = offsets[serviceName] ?: 0L

        // 로그 로테이션 감지
        if (fileSize < lastOffset) {
            offsets[serviceName] = 0L
        }

        val currentOffset = offsets[serviceName] ?: 0L
        if (fileSize <= currentOffset) return

        file.inputStream().use { stream ->
            stream.skip(currentOffset)
            stream.bufferedReader().forEachLine { line ->
                parseLine(serviceName, line)
            }
        }
        offsets[serviceName] = fileSize
    }

    // 포맷: $time_iso8601|$server_name|$status|$request_time|$body_bytes_sent|$request_method|$uri
    private fun parseLine(serviceName: String, line: String) {
        val parts = line.split("|")
        if (parts.size < 7) return
        val status = parts[2].trim().toIntOrNull() ?: return
        val latencyMs = (parts[3].trim().toDoubleOrNull() ?: return).let { (it * 1000).toLong() }
        metricsService.record(serviceName, status, latencyMs)
    }
}

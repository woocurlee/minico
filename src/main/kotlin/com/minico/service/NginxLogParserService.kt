package com.minico.service

import com.minico.config.MinicoProperties
import jakarta.annotation.PostConstruct
import java.io.File
import java.time.OffsetDateTime
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

@Service
class NginxLogParserService(
    private val props: MinicoProperties,
    private val metricsService: RequestMetricsService,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val offsets = ConcurrentHashMap<String, Long>()
    private val offsetsFile by lazy { File(props.dataDir, "nginx-log-offsets.properties") }
    private val ignoredStatuses = setOf(444)
    private val scannerPathPatterns =
        listOf(
            Regex("""(^|/)\.env($|[./_~-])""", RegexOption.IGNORE_CASE),
            Regex("""(^|/)\.(git|svn|hg)(/|$)""", RegexOption.IGNORE_CASE),
            Regex("""(^|/)(xmlrpc\.php|phpinfo|wp-|wordpress)(/|$|[.?_-])""", RegexOption.IGNORE_CASE),
            Regex("""(^|/)(vendor|composer\.(json|lock))(/|$)""", RegexOption.IGNORE_CASE),
            Regex(""".*\.(php|asp|aspx|jsp|cgi)$""", RegexOption.IGNORE_CASE),
        )

    @PostConstruct
    fun loadOffsets() {
        if (!offsetsFile.exists()) return
        val stored = Properties()
        offsetsFile.inputStream().use { stored.load(it) }
        stored.forEach { key, value ->
            val offset = value.toString().toLongOrNull() ?: return@forEach
            offsets[key.toString()] = offset
        }
    }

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

    private fun parse(
        serviceName: String,
        file: File,
    ) {
        if (!file.exists()) return

        val fileSize = file.length()
        val lastOffset =
            offsets[serviceName] ?: fileSize.also {
                offsets[serviceName] = it
                saveOffsets()
            }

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
        saveOffsets()
    }

    // 포맷: $time_iso8601|$server_name|$status|$request_time|$body_bytes_sent|$request_method|$uri(|...)
    private fun parseLine(
        serviceName: String,
        line: String,
    ) {
        val parts = line.split("|")
        if (parts.size < 7) return
        val timestamp = OffsetDateTime.parse(parts[0].trim()).toLocalDateTime()
        val status = parts[2].trim().toIntOrNull() ?: return
        val uri = parts[6].trim()
        if (shouldIgnore(status, uri)) return

        val latencyMs = (parts[3].trim().toDoubleOrNull() ?: return).let { (it * 1000).toLong() }
        metricsService.record(serviceName, status, latencyMs, timestamp)
    }

    private fun shouldIgnore(
        status: Int,
        uri: String,
    ): Boolean {
        if (status in ignoredStatuses) return true
        return scannerPathPatterns.any { it.containsMatchIn(uri) }
    }

    private fun saveOffsets() {
        offsetsFile.parentFile.mkdirs()
        val stored = Properties()
        offsets.forEach { (serviceName, offset) ->
            stored[serviceName] = offset.toString()
        }
        offsetsFile.outputStream().use { stored.store(it, "minico nginx log parser offsets") }
    }
}

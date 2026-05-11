package com.minico.service

import com.minico.config.MinicoProperties
import com.minico.domain.ServiceStatus
import com.minico.repository.ManagedServiceRepository
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.net.HttpURLConnection
import java.net.URL

@Service
class HealthCheckService(
    private val serviceRepo: ManagedServiceRepository,
    private val props: MinicoProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val previousStatuses = mutableMapOf<Long, ServiceStatus>()

    @Scheduled(fixedDelayString = "\${minico.health-check.interval-seconds:30}000")
    fun checkAll() {
        serviceRepo.findAll()
            .filter { it.enabled }
            .forEach { svc ->
                val status = check(svc.id)
                val previous = previousStatuses[svc.id]
                if (previous != null && previous == ServiceStatus.RUNNING && status != ServiceStatus.RUNNING) {
                    log.warn("Service '${svc.name}' is DOWN (was RUNNING)")
                    notifySlack(svc.name, status)
                }
                previousStatuses[svc.id] = status
            }
    }

    fun check(serviceId: Long): ServiceStatus {
        val svc = serviceRepo.findById(serviceId) ?: return ServiceStatus.UNKNOWN
        val status = when {
            svc.healthCheckUrl != null -> httpCheck(svc.healthCheckUrl)
            svc.pid != null -> pidCheck(svc.pid)
            else -> ServiceStatus.UNKNOWN
        }
        serviceRepo.updateStatus(serviceId, status, svc.pid)
        return status
    }

    private fun httpCheck(url: String): ServiceStatus {
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 3000
            conn.readTimeout = 3000
            conn.requestMethod = "GET"
            val code = conn.responseCode
            conn.disconnect()
            if (code in 200..399) ServiceStatus.RUNNING else ServiceStatus.ERROR
        } catch (_: Exception) {
            ServiceStatus.STOPPED
        }
    }

    private fun pidCheck(pid: Long): ServiceStatus {
        return try {
            ProcessHandle.of(pid).map { if (it.isAlive) ServiceStatus.RUNNING else ServiceStatus.STOPPED }
                .orElse(ServiceStatus.STOPPED)
        } catch (_: Exception) {
            ServiceStatus.UNKNOWN
        }
    }

    private fun notifySlack(serviceName: String, status: ServiceStatus) {
        if (!props.slack.enabled || props.slack.webhookUrl.isBlank()) return
        try {
            val payload = """{"text":"⚠️ minico: service *$serviceName* is now *${status.name}*"}"""
            val conn = URL(props.slack.webhookUrl).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(payload.toByteArray()) }
            conn.responseCode
            conn.disconnect()
        } catch (e: Exception) {
            log.error("Failed to send Slack notification", e)
        }
    }
}

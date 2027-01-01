package com.minico.service

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.minico.config.MinicoProperties
import com.minico.domain.ManagedService
import com.minico.domain.ProcessManager
import com.minico.domain.ServiceStatus
import com.minico.repository.ManagedServiceRepository
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.TaskScheduler
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

data class HealthResult(
    val serviceId: Long,
    val scope: String,
    val endpoint: String,
    val state: String,
    val checkedAt: Long,
    val reason: String,
    val failedAt: Long? = null,
)

@Service
class HealthCheckService(
    private val serviceRepo: ManagedServiceRepository,
    private val props: MinicoProperties,
    private val jdbc: JdbcTemplate,
    private val json: ObjectMapper,
    private val scheduler: TaskScheduler,
    private val alerts: MonitoringAlerts,
    private val services: ServiceManagementService? = null,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val client =
        HttpClient
            .newBuilder()
            .version(
                HttpClient.Version.HTTP_1_1,
            ).connectTimeout(Duration.ofSeconds(3))
            .build()

    fun results(): List<HealthResult> =
        jdbc.query("SELECT result FROM health_results") { rs, _ ->
            json.readValue<HealthResult>(rs.getString(1))
        }

    init {
        log.info("Monitoring sweep every {} seconds", props.healthCheck.intervalSeconds)
    }

    /** A fixed delay, so that slow sweeps neither overlap nor pile up. */
    @Scheduled(fixedDelayString = "\${minico.health-check.interval-seconds:60}", timeUnit = TimeUnit.SECONDS)
    fun checkAll() {
        serviceRepo.findAll().filter { it.enabled && it.hold == null }.forEach { svc ->
            runCatching { check(svc.id) }.onFailure { log.error("Monitor failed for {}", svc.name, it) }
        }
    }

    @Synchronized
    fun check(serviceId: Long): ServiceStatus {
        val svc = serviceRepo.findById(serviceId) ?: return ServiceStatus.UNKNOWN
        // Stopped on purpose, or stopped and reported by CrashLoopMonitor.
        if (svc.hold != null) return services?.getById(serviceId)?.status ?: svc.status
        val local = observe(svc, "Local", svc.healthUrl())
        val publicUrl = props.healthCheck.publicUrls[svc.name]
        if (publicUrl != null) {
            observe(svc, "Public", publicUrl)
        } else {
            jdbc.update("DELETE FROM health_results WHERE service_id=? AND scope='Public'", svc.id)
        }
        return local
    }

    @Synchronized
    fun confirm(first: HealthResult) {
        val svc = serviceRepo.findById(first.serviceId)?.takeIf { it.enabled && it.hold == null } ?: return
        val url = if (first.scope == "Local") svc.healthUrl() else props.healthCheck.publicUrls[svc.name] ?: return
        if (first in results() && first.endpoint == (url ?: "PID")) observe(svc, first.scope, url)
    }

    private fun observe(
        svc: ManagedService,
        scope: String,
        url: String?,
    ): ServiceStatus {
        val endpoint = url ?: "PID"
        val old = results().firstOrNull { it.serviceId == svc.id && it.scope == scope && it.endpoint == endpoint }
        val (status, reason) = probe(svc, url)
        val now = System.currentTimeMillis()
        // Failing is expected during a deliberate restart, so the clock towards an alert starts after it.
        val quiet = old?.state != "DOWN" && services?.isQuiet(svc.id) == true
        val confirmAfter = if (scope == "Public") publicConfirmAfter else localConfirmAfter
        // An unconfirmed failure that nobody followed up, because minico or the Mac was off, is no evidence today.
        val stale =
            old?.state == "PENDING" &&
                now - old.checkedAt > 2 * maxOf(props.healthCheck.intervalSeconds * 1000, localConfirmAfter)
        val since = old?.failedAt?.takeUnless { quiet || stale } ?: now
        val state =
            when {
                status == ServiceStatus.RUNNING -> "UP"
                // A reported outage stays open until the service answers.
                old?.state == "DOWN" -> "DOWN"
                status == ServiceStatus.UNKNOWN -> "UNKNOWN"
                now - since < confirmAfter -> "PENDING"
                else -> "DOWN"
            }
        val result =
            HealthResult(
                svc.id,
                scope,
                endpoint,
                state,
                now,
                reason,
                since.takeIf { state == "PENDING" || state == "DOWN" },
            )
        store(result)
        if (scope ==
            "Local"
        ) {
            jdbc.update("UPDATE managed_services SET status=? WHERE id=? AND hold IS NULL", status.name, svc.id)
        }
        // Changes only: a line per probe would be thousands a day.
        if (state != old?.state) log.info("{} [{}] {} -> {} ({})", svc.name, scope, old?.state ?: "new", state, reason)
        val label = "minico: ${svc.name} [$scope]"
        when {
            state == "PENDING" -> scheduler.schedule({ confirm(result) }, Instant.ofEpochMilli(since + confirmAfter))
            state == "DOWN" && old?.state != "DOWN" -> alerts.send("$label DOWN — $reason")
            state == "UP" && old?.state == "DOWN" -> alerts.send("$label RECOVERED after ${(now - since) / 1000}s")
        }
        return status
    }

    /**
     * Opens an outage that a release has already established, with its own message. The probes then do not
     * alert again and report the recovery. Says nothing new if the owner already knows the service is down.
     */
    @Synchronized
    fun reportDown(
        svc: ManagedService,
        reason: String,
    ) {
        val endpoint = svc.healthUrl() ?: "PID"
        val old = results().firstOrNull { it.serviceId == svc.id && it.scope == "Local" && it.endpoint == endpoint }
        val now = System.currentTimeMillis()
        store(
            HealthResult(
                svc.id,
                "Local",
                endpoint,
                "DOWN",
                now,
                reason,
                old?.failedAt?.takeIf { old.state == "DOWN" } ?: now,
            ),
        )
        jdbc.update(
            "UPDATE managed_services SET status=? WHERE id=? AND hold IS NULL",
            ServiceStatus.ERROR.name,
            svc.id,
        )
        if (old?.state != "DOWN") alerts.send("minico: ${svc.name} [Deploy] DOWN — $reason")
    }

    private fun store(result: HealthResult) =
        jdbc.update(
            "INSERT OR REPLACE INTO health_results(service_id,scope,result) VALUES(?,?,?)",
            result.serviceId,
            result.scope,
            json.writeValueAsString(result),
        )

    private val localConfirmAfter get() = props.healthCheck.confirmAfter.toMillis()

    private val publicConfirmAfter get() = props.healthCheck.publicConfirmAfter.toMillis()

    fun isHealthy(svc: ManagedService) = probe(svc).first == ServiceStatus.RUNNING

    internal fun probe(svc: ManagedService) = probe(svc, svc.healthUrl())

    private fun probe(
        svc: ManagedService,
        url: String?,
    ): Pair<ServiceStatus, String> {
        if (url == null) {
            val pid =
                (services?.getById(svc.id) ?: svc).pid ?: return if (svc.processManager == ProcessManager.LAUNCHD) {
                    ServiceStatus.STOPPED to "No process"
                } else {
                    ServiceStatus.UNKNOWN to "No endpoint or PID"
                }
            return if (ProcessHandle.of(pid).isPresent) {
                ServiceStatus.RUNNING to "PID alive"
            } else {
                ServiceStatus.STOPPED to "PID absent"
            }
        }
        return try {
            val request =
                HttpRequest
                    .newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofString())
            val code = response.statusCode()
            when {
                code !in 200..299 -> ServiceStatus.ERROR to "HTTP $code"
                request.uri().path.endsWith("/health") &&
                    (code != 200 || json.readTree(response.body())?.path("status")?.asText() != "UP") ->
                    ServiceStatus.ERROR to "HTTP $code without UP status"
                else -> ServiceStatus.RUNNING to "HTTP $code"
            }
        } catch (e: Exception) {
            ServiceStatus.ERROR to e.javaClass.simpleName
        }
    }
}

/** The form stores an empty field as an empty string. */
internal fun ManagedService.healthUrl() = healthCheckUrl?.takeIf { it.isNotBlank() }

@Service
class MonitoringSlack(
    private val props: MinicoProperties,
    private val json: ObjectMapper,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val client = HttpClient.newHttpClient()

    init {
        if (props.slack.enabled && props.slack.webhookFile.isNotBlank()) {
            val readable = File(props.slack.webhookFile).canRead()
            log.info("Slack monitoring enabled, webhook file readable={}", readable)
        }
    }

    fun send(message: String): Boolean {
        if (!props.slack.enabled) {
            log.warn("Slack disabled: {}", message)
            return false
        }
        val accepted =
            try {
                val webhook =
                    props.slack.webhookFile
                        .takeIf { it.isNotBlank() }
                        ?.let { File(it).readText().trim() } ?: props.slack.webhookUrl
                val request =
                    HttpRequest
                        .newBuilder(URI.create(webhook))
                        .timeout(Duration.ofSeconds(5))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(mapOf("text" to message))))
                        .build()
                val response = client.send(request, HttpResponse.BodyHandlers.ofString())
                response.statusCode() == 200 && response.body().trim() == "ok"
            } catch (_: Exception) {
                false
            }
        if (!accepted) log.error("Slack acceptance unconfirmed")
        return accepted
    }
}

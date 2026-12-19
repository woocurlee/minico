package com.minico.service

import com.minico.config.MinicoProperties
import com.minico.domain.ManagedService
import com.minico.domain.ProcessManager
import com.minico.repository.ManagedServiceRepository
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Service

/**
 * Moves one service between the two process managers, in either direction.
 *
 * The target is recorded before anything stops, and while it is recorded no other operation runs. A repeat
 * or resume first stops the service under both managers, so there are never two copies.
 */
@Service
class ServiceSwitch(
    private val serviceRepo: ManagedServiceRepository,
    private val services: ServiceManagementService,
    private val health: HealthCheckService,
    private val jobs: ServiceJobs,
    private val props: MinicoProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @EventListener(ApplicationReadyEvent::class)
    @Order(2)
    fun resume() {
        serviceRepo.findAll().forEach { svc ->
            val target = svc.switchingTo ?: return@forEach
            log.warn("Resuming the interrupted switch of '{}' to {}", svc.name, target)
            runCatching { switch(svc.id, target) }.onFailure { log.error("Switch of '{}' failed", svc.name, it) }
        }
    }

    fun switch(id: Long, target: ProcessManager): ManagedService = services.exclusively(id) {
        val svc = serviceRepo.findById(id) ?: throw NoSuchElementException("Service $id not found")
        val origin = svc.processManager
        if (svc.switchingTo == null) {
            if (origin == target) return@exclusively services.getById(id)
            check(svc.enabled || !services.isProcessAlive(id)) { "Stop the disabled service '${svc.name}' first" }
            if (svc.enabled) services.requireNoForeignListener(svc)
        }
        // A service that is stopped or disabled only changes its setting.
        val run = svc.enabled && svc.hold == null
        if (target == ProcessManager.LAUNCHD) jobs.validate(svc)

        log.info("Switching '{}' from {} to {}", svc.name, origin, target)
        serviceRepo.beginSwitch(id, target)
        stopBoth(svc)
        if (!run) {
            serviceRepo.finishSwitch(id, target)
            return@exclusively services.getById(id)
        }
        try {
            startVerified(svc, target)
        } catch (failure: Exception) {
            log.error("Switching '{}' to {} failed", svc.name, target, failure)
            if (target == origin) {
                // Cancelling an interrupted switch: whatever runs now does so under its recorded manager.
                serviceRepo.finishSwitch(id, origin)
                throw IllegalStateException("'${svc.name}' is not healthy with $origin: ${failure.message}", failure)
            }
            fallBack(svc, origin, failure)
        }
        services.getById(id)
    }

    private fun startVerified(svc: ManagedService, manager: ProcessManager) {
        val started = svc.copy(processManager = manager)
        val pid = services.startProcess(started)
        fun running() = if (manager == ProcessManager.LAUNCHD) jobs.find(svc).let { it?.pid == pid && it.runs == 1 }
            else Processes.isAlive(pid)
        val since = System.nanoTime()
        val healthy = waitUntil(props.launchd.switchTimeout.toMillis()) {
            check(running()) { "The process ended during the health check — check logs" }
            // Without a health URL, staying up for ten seconds is all there is to verify.
            if (svc.healthCheckUrl.isNullOrBlank()) System.nanoTime() - since > 10_000_000_000 else health.isHealthy(svc)
        }
        check(healthy) { "Not healthy within ${props.launchd.switchTimeout.seconds} seconds" }
        serviceRepo.finishSwitch(svc.id, manager)
    }

    private fun fallBack(svc: ManagedService, origin: ProcessManager, failure: Exception): Nothing {
        // If this throws, something still runs. The switch then stays open and blocks every start.
        stopBoth(svc)
        serviceRepo.finishSwitch(svc.id, origin)
        try {
            services.startProcess(svc.copy(processManager = origin))
        } catch (e: Exception) {
            failure.addSuppressed(e)
            throw IllegalStateException("Switch failed (${failure.message}) and '${svc.name}' did not start " +
                "with $origin either (${e.message}). It is down", failure)
        }
        throw IllegalStateException("Switch failed, '${svc.name}' runs with $origin again: ${failure.message}", failure)
    }

    private fun stopBoth(svc: ManagedService) {
        services.stopProcess(svc.copy(processManager = ProcessManager.LAUNCHD))
        // Re-read: an interrupted start may have stored a newer PID.
        val stored = serviceRepo.findById(svc.id) ?: svc
        services.stopProcess(stored.copy(processManager = ProcessManager.NOHUP))
    }
}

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
    private val verification: StartVerification,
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

    fun switch(
        id: Long,
        target: ProcessManager,
    ): ManagedService =
        services.exclusively(id) {
            val svc = serviceRepo.findById(id) ?: throw NoSuchElementException("Service $id not found")
            val origin = svc.processManager
            if (svc.switchingTo == null) {
                if (origin == target) return@exclusively services.getById(id)
                check(svc.enabled || !services.isProcessAlive(id)) { "비활성화된 '${svc.name}' 서비스를 먼저 중지하세요" }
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
                    throw IllegalStateException(
                        "$origin 방식으로 시작한 '${svc.name}'이(가) 정상이 아닙니다: ${failure.message}",
                        failure,
                    )
                }
                fallBack(svc, origin, failure)
            }
            services.getById(id)
        }

    private fun startVerified(
        svc: ManagedService,
        manager: ProcessManager,
    ) {
        val started = svc.copy(processManager = manager)
        val pid = services.startProcess(started)
        verification.await(started, pid, props.launchd.switchTimeout)
        serviceRepo.finishSwitch(svc.id, manager)
    }

    private fun fallBack(
        svc: ManagedService,
        origin: ProcessManager,
        failure: Exception,
    ): Nothing {
        // If this throws, something still runs. The switch then stays open and blocks every start.
        stopBoth(svc)
        serviceRepo.finishSwitch(svc.id, origin)
        try {
            services.startProcess(svc.copy(processManager = origin))
        } catch (e: Exception) {
            failure.addSuppressed(e)
            throw IllegalStateException(
                "전환에 실패했고(${failure.message}) 기존 방식 $origin(으)로도 시작하지 못했습니다(${e.message}). " +
                    "'${svc.name}' 서비스가 중단된 상태입니다",
                failure,
            )
        }
        throw IllegalStateException(
            "전환에 실패해 '${svc.name}'을(를) 기존 방식 $origin(으)로 다시 시작했습니다: ${failure.message}",
            failure,
        )
    }

    private fun stopBoth(svc: ManagedService) {
        services.stopProcess(svc.copy(processManager = ProcessManager.LAUNCHD))
        // Re-read: an interrupted start may have stored a newer PID.
        val stored = serviceRepo.findById(svc.id) ?: svc
        services.stopProcess(stored.copy(processManager = ProcessManager.NOHUP))
    }
}

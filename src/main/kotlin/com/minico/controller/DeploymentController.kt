package com.minico.controller

import com.minico.repository.DeploymentRepository
import com.minico.service.DeploymentService
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

@RestController
@RequestMapping("/api/deployments")
class DeploymentController(
    private val deploymentService: DeploymentService,
    private val deploymentRepo: DeploymentRepository,
) {
    @GetMapping("/{serviceId}/history")
    fun history(
        @PathVariable serviceId: Long,
        @RequestParam(defaultValue = "20") limit: Int,
    ) = deploymentRepo.findByServiceId(serviceId, limit)

    @PostMapping("/{serviceId}/trigger")
    fun trigger(
        @PathVariable serviceId: Long,
        @RequestParam(defaultValue = "manual") triggeredBy: String,
    ): Map<String, Any> {
        val deploymentId = deploymentService.deploy(serviceId, triggeredBy)
        return mapOf("deploymentId" to deploymentId)
    }

    @GetMapping("/{serviceId}/stream/{deploymentId}", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun stream(
        @PathVariable serviceId: Long,
        @PathVariable deploymentId: Long,
    ): SseEmitter {
        requireOwnedBy(serviceId, deploymentId)
        val emitter = SseEmitter(0L)
        deploymentService.streamDeployment(deploymentId, emitter)
        return emitter
    }

    @PostMapping("/{serviceId}/rollout")
    fun rollout(
        @PathVariable serviceId: Long,
    ): Map<String, Any> {
        val deploymentId = deploymentService.rollout(serviceId)
        return mapOf("deploymentId" to deploymentId)
    }

    @GetMapping("/{serviceId}/rollout-stream/{deploymentId}", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun rolloutStream(
        @PathVariable serviceId: Long,
        @PathVariable deploymentId: Long,
    ): SseEmitter {
        requireOwnedBy(serviceId, deploymentId)
        val emitter = SseEmitter(0L)
        deploymentService.streamRollout(deploymentId, emitter)
        return emitter
    }

    @PostMapping("/{serviceId}/rollback")
    fun rollback(
        @PathVariable serviceId: Long,
    ): Map<String, Any> {
        val rollbackId = deploymentService.rollback(serviceId)
        return mapOf("deploymentId" to rollbackId)
    }

    @GetMapping("/{serviceId}/rollback-stream/{deploymentId}", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun rollbackStream(
        @PathVariable serviceId: Long,
        @PathVariable deploymentId: Long,
    ): SseEmitter {
        requireOwnedBy(serviceId, deploymentId)
        val emitter = SseEmitter(0L)
        deploymentService.streamRollback(deploymentId, emitter)
        return emitter
    }

    /** For example no previous version to roll back to. */
    @ExceptionHandler(IllegalStateException::class, IllegalArgumentException::class)
    fun refused(e: RuntimeException): ResponseEntity<Map<String, String?>> =
        ResponseEntity.status(HttpStatus.CONFLICT).body(mapOf("message" to e.message))

    /** Access is granted per service ID in the path, so the deployment has to match it. */
    private fun requireOwnedBy(
        serviceId: Long,
        deploymentId: Long,
    ) {
        if (deploymentRepo.findById(deploymentId)?.serviceId != serviceId) {
            throw ResponseStatusException(HttpStatus.NOT_FOUND)
        }
    }
}

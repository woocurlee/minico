package com.minico.controller

import com.minico.domain.ManagedService
import com.minico.domain.ProcessManager
import com.minico.domain.ServiceStatus
import com.minico.service.HealthCheckService
import com.minico.service.ServiceManagementService
import com.minico.service.ServiceSwitch
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/services")
class ServiceController(
    private val svcService: ServiceManagementService,
    private val healthCheckService: HealthCheckService,
    private val serviceSwitch: ServiceSwitch,
) {
    @GetMapping
    fun list() = svcService.listAll()

    @GetMapping("/monitoring")
    fun monitoring() = healthCheckService.results()

    @GetMapping("/{id}")
    fun get(
        @PathVariable id: Long,
    ) = svcService.getById(id)

    @PostMapping
    fun create(
        @RequestBody body: ManagedService,
    ) = svcService.create(body)

    @PutMapping("/{id}")
    fun update(
        @PathVariable id: Long,
        @RequestBody body: ManagedService,
    ) = svcService.update(id, body)

    @DeleteMapping("/{id}")
    fun delete(
        @PathVariable id: Long,
    ): ResponseEntity<Void> {
        svcService.delete(id)
        return ResponseEntity.noContent().build()
    }

    @PostMapping("/{id}/start")
    fun start(
        @PathVariable id: Long,
    ) = svcService.start(id)

    @PostMapping("/{id}/stop")
    fun stop(
        @PathVariable id: Long,
    ) = svcService.stop(id)

    /** Answers after the service is healthy under the new process manager, or back under the old one. */
    @PostMapping("/{id}/process-manager")
    fun switch(
        @PathVariable id: Long,
        @RequestParam target: ProcessManager,
    ) = serviceSwitch.switch(id, target)

    /** The reason belongs in the response: a port in use, a failed start, another operation running. */
    @ExceptionHandler(IllegalStateException::class, IllegalArgumentException::class)
    fun refused(e: RuntimeException): ResponseEntity<Map<String, String?>> =
        ResponseEntity.status(HttpStatus.CONFLICT).body(mapOf("message" to e.message))

    @GetMapping("/{id}/health")
    fun health(
        @PathVariable id: Long,
    ): Map<String, Any> {
        val status = healthCheckService.check(id)
        return mapOf("serviceId" to id, "status" to status)
    }

    data class StatusResponse(
        val status: ServiceStatus,
        val alive: Boolean,
    )

    @GetMapping("/{id}/status")
    fun status(
        @PathVariable id: Long,
    ): StatusResponse {
        val svc = svcService.getById(id)
        return StatusResponse(svc.status, svcService.isProcessAlive(id))
    }
}

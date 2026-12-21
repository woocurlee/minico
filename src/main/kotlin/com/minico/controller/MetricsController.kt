package com.minico.controller

import com.minico.service.RequestMetricsService
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/metrics")
class MetricsController(
    private val metricsService: RequestMetricsService,
) {
    @GetMapping("/{serviceName}")
    fun summary(
        @PathVariable serviceName: String,
        @RequestParam(defaultValue = "1h") period: String,
    ) = metricsService.getSummary(serviceName, period)

    @PostMapping("/ingest")
    fun ingest(
        @RequestParam service: String,
        @RequestParam status: Int,
        @RequestParam latency: Long,
    ) {
        metricsService.record(service, status, latency)
    }
}

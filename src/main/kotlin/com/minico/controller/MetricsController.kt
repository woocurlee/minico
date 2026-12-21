package com.minico.controller

import com.minico.service.RequestMetricsService
import org.springframework.web.bind.annotation.*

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

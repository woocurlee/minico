package com.minico.filter

import com.minico.service.RequestMetricsService
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.web.filter.OncePerRequestFilter

@Component
class RequestMetricsFilter(
    private val metricsService: RequestMetricsService,
    @Value("\${spring.application.name:minico}") private val serviceName: String,
) : OncePerRequestFilter() {

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        if (!request.requestURI.startsWith("/api/") ||
            request.requestURI.startsWith("/api/metrics") ||
            request.requestURI.startsWith("/actuator")
        ) {
            filterChain.doFilter(request, response)
            return
        }

        val start = System.currentTimeMillis()
        try {
            filterChain.doFilter(request, response)
        } finally {
            val latency = System.currentTimeMillis() - start
            metricsService.record(serviceName, response.status, latency)
        }
    }
}

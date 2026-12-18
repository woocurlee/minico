package com.minico

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.minico.config.MinicoProperties
import com.minico.repository.ManagedServiceRepository
import com.minico.service.HealthCheckService
import com.minico.service.MonitoringAlerts
import com.minico.service.MonitoringEmail
import com.minico.service.MonitoringSlack
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MonitoringTest {
    @Test
    fun independentProbesAndNotifications() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val messages = LinkedBlockingQueue<String>()
        val code = AtomicInteger(503)
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            if (path == "/hook") messages.add(exchange.requestBody.bufferedReader().readText())
            val body = if (path == "/hook") "ok" else """{"status":"UP"}"""
            exchange.sendResponseHeaders(if (path == "/public/health") code.get() else 200, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        val timer = ThreadPoolTaskScheduler()
        val db = SingleConnectionDataSource("jdbc:sqlite::memory:", true)
        try {
            timer.initialize()
            server.start()
            ResourceDatabasePopulator(ClassPathResource("schema.sql")).execute(db)
            val jdbc = JdbcTemplate(db)
            val base = "http://127.0.0.1:${server.address.port}"
            jdbc.update("""INSERT INTO managed_services(name,display_name,working_dir,start_command,health_check_url)
                VALUES('demo','Demo','.','unused',?)""", "$base/health")
            val config = MinicoProperties().apply {
                healthCheck.publicUrls = mapOf("demo" to "$base/public/health")
                slack.enabled = true
                slack.webhookUrl = "$base/hook"
            }
            val mapper = jacksonObjectMapper()
            val monitor = HealthCheckService(ManagedServiceRepository(jdbc), config, jdbc, mapper,
                timer, MonitoringAlerts(MonitoringSlack(config, mapper), MonitoringEmail(config)))
            monitor.checkAll()
            assertEquals("UP", monitor.results().single { it.scope == "Local" }.state)
            assertEquals("PENDING", monitor.results().single { it.scope == "Public" }.state)
            assertTrue(messages.isEmpty())
            assertTrue(messages.poll(40, TimeUnit.SECONDS)?.contains("Public] DOWN") == true)
            monitor.checkAll()
            code.set(200)
            monitor.checkAll()
            monitor.checkAll()
            assertTrue(messages.poll(5, TimeUnit.SECONDS)?.contains("RECOVERED after 3") == true)
            assertNull(messages.poll(500, TimeUnit.MILLISECONDS))
        } finally {
            timer.shutdown()
            server.stop(0)
            db.destroy()
        }
    }
}

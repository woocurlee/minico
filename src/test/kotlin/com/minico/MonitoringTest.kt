package com.minico

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.minico.config.MinicoProperties
import com.minico.repository.ManagedServiceRepository
import com.minico.service.HealthCheckService
import com.minico.service.MonitoringAlerts
import com.minico.service.MonitoringEmail
import com.minico.service.MonitoringSlack
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.ConfigurationPropertySource
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler

class MonitoringTest {
    /** A local endpoint and optionally a public one, with adjustable status codes, without Slack or email. */
    private fun withMonitor(
        publicCode: AtomicInteger? = null,
        block: (HealthCheckService, AtomicInteger, List<String>, JdbcTemplate) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val code = AtomicInteger(503)
        server.createContext("/") {
            val status = if (it.requestURI.path == "/public") publicCode!! else code
            it.sendResponseHeaders(status.get(), -1)
            it.close()
        }
        val timer = ThreadPoolTaskScheduler().apply { initialize() }
        val db = SingleConnectionDataSource("jdbc:sqlite::memory:", true)
        try {
            server.start()
            ResourceDatabasePopulator(ClassPathResource("schema.sql")).execute(db)
            val jdbc = JdbcTemplate(db)
            jdbc.update(
                """INSERT INTO managed_services(name,display_name,working_dir,start_command,health_check_url)
                VALUES('demo','Demo','.','unused',?)""",
                "http://127.0.0.1:${server.address.port}/",
            )
            val config =
                MinicoProperties().apply {
                    healthCheck.confirmAfter = Duration.ofMillis(500)
                    if (publicCode != null) {
                        healthCheck.publicUrls = mapOf("demo" to "http://127.0.0.1:${server.address.port}/public")
                    }
                }
            val mapper = jacksonObjectMapper()
            val messages = CopyOnWriteArrayList<String>()
            val alerts =
                object : MonitoringAlerts(MonitoringSlack(config, mapper), MonitoringEmail(config)) {
                    override fun send(message: String) {
                        messages += message
                    }
                }
            block(
                HealthCheckService(ManagedServiceRepository(jdbc), config, jdbc, mapper, timer, alerts),
                code,
                messages,
                jdbc,
            )
        } finally {
            timer.shutdown()
            server.stop(0)
            db.destroy()
        }
    }

    private fun HealthCheckService.state() = results().single().state

    private fun HealthCheckService.state(scope: String) = results().single { it.scope == scope }.state

    /** Makes the recorded public failure look older, instead of waiting for minutes. */
    private fun JdbcTemplate.agePublicFailure(
        failedSecondsAgo: Long,
        checkedSecondsAgo: Long = 60,
    ) {
        val now = System.currentTimeMillis()
        update(
            """UPDATE health_results SET result=json_set(result, '$.failedAt', ?, '$.checkedAt', ?)
            WHERE scope='Public'""",
            now - failedSecondsAgo * 1000,
            now - checkedSecondsAgo * 1000,
        )
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(20)
        assertTrue(condition())
    }

    @Test
    fun oneBlipIsSilentAndAnOutageAlertsOnceAndRecoversOnce() =
        withMonitor { monitor, code, messages, jdbc ->
            // A blip: the confirmation finds the service healthy again.
            monitor.checkAll()
            assertEquals("PENDING", monitor.state())
            code.set(200)
            await { monitor.state() == "UP" }
            assertTrue(messages.isEmpty())

            // An outage is confirmed without waiting for the next sweep. Later sweeps stay silent.
            code.set(500)
            monitor.checkAll()
            await { messages.size == 1 }
            repeat(3) { monitor.checkAll() }
            assertTrue("[Local] DOWN — HTTP 500" in messages.single(), messages.single())
            code.set(200)
            repeat(3) { monitor.checkAll() }
            assertEquals(2, messages.size)
            assertTrue("[Local] RECOVERED" in messages.last())

            // A failure nobody followed up, because minico was off for an hour, does not confirm a new one.
            code.set(500)
            monitor.checkAll()
            jdbc.update(
                "UPDATE health_results SET result=json_set(result, '$.failedAt', ?, '$.checkedAt', ?)",
                System.currentTimeMillis() - 3_600_000,
                System.currentTimeMillis() - 3_600_000,
            )
            monitor.checkAll()
            assertEquals("PENDING", monitor.state())
            assertEquals(2, messages.size)
        }

    @Test
    fun aShortPublicDropIsSilent() {
        val public = AtomicInteger(503)
        withMonitor(public) { monitor, code, messages, jdbc ->
            code.set(200)
            monitor.checkAll()
            jdbc.agePublicFailure(170)
            monitor.checkAll()
            assertEquals("PENDING", monitor.state("Public"))
            public.set(200)
            monitor.checkAll()
            assertEquals("UP", monitor.state("Public"))

            // The next drop starts counting from zero.
            public.set(503)
            monitor.checkAll()
            assertEquals("PENDING", monitor.state("Public"))

            // So does a failure after a gap in the checks, such as the Mac sleeping.
            jdbc.agePublicFailure(200, checkedSecondsAgo = 130)
            monitor.checkAll()
            assertEquals("PENDING", monitor.state("Public"))
            assertEquals("UP", monitor.state("Local"))
            assertTrue(messages.isEmpty(), messages.toString())
        }
    }

    @Test
    fun aLongPublicOutageAlertsOnceAndRecoversOnce() {
        val public = AtomicInteger(503)
        withMonitor(public) { monitor, code, messages, jdbc ->
            code.set(200)
            monitor.checkAll()
            jdbc.agePublicFailure(180)
            repeat(3) { monitor.checkAll() }
            assertEquals("DOWN", monitor.state("Public"))
            assertTrue("[Public] DOWN — HTTP 503" in messages.single(), messages.single())
            public.set(200)
            repeat(3) { monitor.checkAll() }
            assertEquals(2, messages.size)
            assertTrue("[Public] RECOVERED" in messages.last(), messages.last())
        }
    }

    @Test
    fun aLocalOutageDoesNotWaitForThePublicThreshold() =
        withMonitor(AtomicInteger(503)) { monitor, _, messages, _ ->
            monitor.checkAll()
            await { messages.size == 1 }
            assertTrue("[Local] DOWN" in messages.single(), messages.single())
            assertEquals("DOWN", monitor.state("Local"))
            assertEquals("PENDING", monitor.state("Public"))
        }

    @Test
    fun confirmationTimesComeFromTheConfiguration() {
        val sources = YamlPropertySourceLoader().load("application", ClassPathResource("application.yml"))

        fun bind(vararg overrides: Pair<String, String>) =
            Binder(
                listOf(MapConfigurationPropertySource(mapOf(*overrides))) +
                    ConfigurationPropertySource.from(sources.first())!!,
            ).bind("minico.health-check", MinicoProperties.HealthCheckProps::class.java).get()

        assertEquals(Duration.ofSeconds(30), bind().confirmAfter)
        assertEquals(Duration.ofSeconds(180), bind().publicConfirmAfter)
        val changed = bind("minico.health-check.public-confirm-after" to "5m")
        assertEquals(Duration.ofMinutes(5), changed.publicConfirmAfter)
        assertEquals(Duration.ofSeconds(30), changed.confirmAfter)
    }

    @Test
    fun anOutageReportedByAReleaseIsNotReportedAgain() =
        withMonitor { monitor, code, messages, jdbc ->
            val svc = ManagedServiceRepository(jdbc).findAll().single()
            repeat(2) { monitor.reportDown(svc, "복원 실패") }
            monitor.checkAll()
            assertEquals(listOf("minico: demo [Deploy] DOWN — 복원 실패"), messages.toList())
            code.set(200)
            monitor.checkAll()
            assertEquals(2, messages.size)
            assertTrue("RECOVERED" in messages.last())
        }

    @Test
    fun emptyHealthUrlMeansNone() =
        withMonitor { monitor, _, messages, jdbc ->
            jdbc.update("UPDATE managed_services SET health_check_url='', pid=?", ProcessHandle.current().pid())
            monitor.checkAll()
            assertEquals("UP" to "PID", monitor.results().single().let { it.state to it.endpoint })
            assertTrue(messages.isEmpty())
        }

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
            jdbc.update(
                """INSERT INTO managed_services(name,display_name,working_dir,start_command,health_check_url)
                VALUES('demo','Demo','.','unused',?)""",
                "$base/health",
            )
            val config =
                MinicoProperties().apply {
                    healthCheck.publicUrls = mapOf("demo" to "$base/public/health")
                    healthCheck.publicConfirmAfter = Duration.ofSeconds(3)
                    slack.enabled = true
                    slack.webhookUrl = "$base/hook"
                }
            val mapper = jacksonObjectMapper()
            val monitor =
                HealthCheckService(
                    ManagedServiceRepository(jdbc),
                    config,
                    jdbc,
                    mapper,
                    timer,
                    MonitoringAlerts(MonitoringSlack(config, mapper), MonitoringEmail(config)),
                )
            monitor.checkAll()
            assertEquals("UP", monitor.results().single { it.scope == "Local" }.state)
            assertEquals("PENDING", monitor.results().single { it.scope == "Public" }.state)
            assertTrue(messages.isEmpty())
            assertTrue(messages.poll(10, TimeUnit.SECONDS)?.contains("Public] DOWN") == true)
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

package com.minico.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.minico.domain.BuildTool
import com.minico.domain.DeploymentStatus
import com.minico.domain.Hold
import com.minico.domain.ManagedService
import com.minico.domain.ProcessManager
import com.minico.domain.ServiceStatus
import com.minico.repository.DeploymentRepository
import com.minico.repository.ManagedServiceRepository
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

/** The service classes against the real launchd, see [LaunchdFixture]. */
class LaunchdIntegrationTest {
    private val fixture = LaunchdFixture()
    private val props = fixture.props()
    private val messages = LinkedBlockingQueue<String>()
    private val hook = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val timer = ThreadPoolTaskScheduler()
    private val json = jacksonObjectMapper()
    private lateinit var repo: ManagedServiceRepository
    private lateinit var history: DeploymentRepository
    private lateinit var jobs: ServiceJobs
    private lateinit var services: ServiceManagementService
    private lateinit var switcher: ServiceSwitch
    private lateinit var deployer: DeploymentService
    private lateinit var monitor: CrashLoopMonitor
    private lateinit var alerts: MonitoringAlerts

    @BeforeEach
    fun setUp() {
        hook.createContext("/") { exchange ->
            messages.add(exchange.requestBody.bufferedReader().readText())
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("ok".toByteArray()) }
        }
        hook.start()
        timer.initialize()
        props.slack.enabled = true
        props.slack.webhookUrl = "http://127.0.0.1:${hook.address.port}/"
        val source = DriverManagerDataSource("jdbc:sqlite:${fixture.root.resolve("db")}")
        ResourceDatabasePopulator(ClassPathResource("schema.sql")).execute(source)
        val jdbc = JdbcTemplate(source)
        repo = ManagedServiceRepository(jdbc)
        history = DeploymentRepository(jdbc)
        jobs = ServiceJobs(props)
        services = ServiceManagementService(repo, props, jobs)
        alerts = MonitoringAlerts(MonitoringSlack(props, json), MonitoringEmail(props))
        val health = HealthCheckService(repo, props, jdbc, json, timer, alerts, services)
        val verification = StartVerification(health, jobs, props)
        switcher = ServiceSwitch(repo, services, verification, jobs, props)
        deployer = DeploymentService(repo, history, services, verification, health, props)
        monitor = CrashLoopMonitor(repo, services, jobs, alerts, props)
    }

    @AfterEach
    fun tearDown() {
        timer.shutdown()
        hook.stop(0)
        fixture.close()
    }

    private fun launchd(app: LaunchdFixture.App): ManagedService {
        val id = services.create(app.service()).id
        repo.finishSwitch(id, ProcessManager.LAUNCHD)
        return services.start(id)
    }

    private fun kill(pid: Long) = assertTrue(ProcessHandle.of(pid).get().destroyForcibly())

    @ParameterizedTest
    @EnumSource(BuildTool::class)
    fun lifecycle(tool: BuildTool) {
        val app = fixture.App(tool)
        val svc = launchd(app)
        val first = svc.pid!!
        app.awaitVersion("A", first)
        assertEquals(listOf(first), app.copies())

        // The environment arrives unchanged, and shows up nowhere else.
        assertEquals(
            parseEnv(app.env).filterKeys { it.lowercase().startsWith("fx") },
            app.work
                .resolve("env.out")
                .readLines()
                .associate { it.substringBefore('=') to it.substringAfter('=') },
        )
        val shown =
            jobs.plist(svc).readText() +
                LaunchdFixture.command("/bin/launchctl", "print", "gui/${LaunchdFixture.uid()}/${jobs.label(svc)}") +
                LaunchdFixture.command("/bin/ps", "-ww", "-o", "command", "-p", "$first") +
                fixture.root
                    .resolve("logs")
                    .walk()
                    .filter { it.isFile }
                    .joinToString { it.readText() }
        assertFalse("dotted secret" in shown || "two  words" in shown)
        assertTrue("started A" in fixture.root.resolve("logs/fixture/fixture.log").readText())

        // Killed: launchd brings it back by itself, and one death is no alert.
        monitor.check()
        kill(first)
        assertTrue(waitUntil(15_000) { services.getById(svc.id).pid.let { it != null && it != first } })
        val second = services.getById(svc.id).pid!!
        app.awaitVersion("A", second)
        monitor.check()
        assertNull(services.getById(svc.id).hold)

        // A duplicate start leaves one copy, also if it goes around minico's own checks.
        assertThrows<IllegalStateException> { SystemLaunchctl().bootstrap(jobs.plist(svc)) }
        val third = services.start(svc.id).pid!!
        app.awaitVersion("A", third)
        assertEquals(listOf(third), app.copies())
        assertTrue(second in app.graceful(), "start must end the old process gracefully")

        // A client of the port survives a stop. It used to be killed with the service.
        Socket("127.0.0.1", app.port).use { services.stop(svc.id) }
        assertTrue(third in app.graceful())
        assertEquals(ServiceStatus.STOPPED, services.getById(svc.id).status)
        assertFalse(jobs.plist(svc).exists())
        val starts = app.work.resolve("starts").readText()
        assertFalse(waitUntil(3_000) { app.copies().isNotEmpty() || fixture.labels().isNotEmpty() }, "must not respawn")
        services.startEnabledServices()
        assertEquals(starts, app.work.resolve("starts").readText())

        // A foreign process on the port is reported, not killed.
        val foreign = ProcessBuilder("/usr/bin/nc", "-lk", "127.0.0.1", "${app.port}").start()
        try {
            assertTrue(waitUntil(5_000) { Processes.listeners(app.port).isNotEmpty() })
            val error = assertThrows<IllegalStateException> { services.start(svc.id) }
            assertTrue("PID ${foreign.pid()} (nc)" in error.message!!, error.message)
            assertTrue(foreign.isAlive && app.copies().isEmpty() && fixture.labels().isEmpty())
        } finally {
            foreign.destroyForcibly().waitFor()
        }

        services.update(svc.id, repo.findById(svc.id)!!.copy(enabled = false))
        assertThrows<IllegalStateException> { services.start(svc.id) }
        services.update(svc.id, repo.findById(svc.id)!!.copy(enabled = true))
        services.start(svc.id)
        services.delete(svc.id)
        assertTrue(app.copies().isEmpty() && fixture.labels().isEmpty() && !jobs.plist(svc).exists())
        assertTrue(messages.isEmpty())
    }

    @ParameterizedTest
    @EnumSource(BuildTool::class)
    fun releases(tool: BuildTool) {
        val app = fixture.App(tool)
        val svc = launchd(app)
        val files = ReleaseFiles(svc, props.releasesDir)

        fun bytes(file: File) = (if (app.npm) file.resolve("BUILD_ID") else file).readBytes()

        fun stream(
            id: Long,
            open: (Long, SseEmitter) -> Unit,
        ): CountDownLatch {
            val done = CountDownLatch(1)
            open(
                id,
                object : SseEmitter() {
                    override fun complete() = done.countDown()

                    override fun completeWithError(e: Throwable) = done.countDown()
                },
            )
            return done
        }

        fun await(
            done: CountDownLatch,
            id: Long,
            status: DeploymentStatus,
        ) {
            assertTrue(done.await(60, TimeUnit.SECONDS))
            assertEquals(status, history.findById(id)!!.status, history.findById(id)!!.errorMessage)
        }

        fun deploy(
            version: String,
            status: DeploymentStatus,
        ) {
            app.version(version)
            val id = deployer.deploy(svc.id)
            await(stream(id, deployer::streamDeployment), id, status)
        }

        fun running(version: String): Long {
            val pid = services.getById(svc.id).pid!!
            app.awaitVersion(version, pid)
            assertEquals(listOf(pid), app.copies())
            monitor.check()
            return pid
        }
        val a = bytes(files.live!!)
        monitor.check()
        val old = running("A")
        deploy("B", DeploymentStatus.SUCCESS)
        val b = running("B")
        assertTrue(old in app.graceful())
        assertArrayEquals(a, bytes(files.previous))
        val liveB = bytes(files.live)

        deploy("fail", DeploymentStatus.FAILED)
        assertEquals(b, running("B"), "a failed build must not interrupt the service")
        deploy("bad", DeploymentStatus.FAILED)
        val recovered = running("B")
        assertArrayEquals(liveB, bytes(files.live))
        assertArrayEquals(a, bytes(files.previous))

        // While a deployment builds, everything else is refused and the service keeps running.
        val gate = app.work.resolve("gate").apply { createNewFile() }
        app.version("C")
        val deployment = deployer.deploy(svc.id)
        val done = stream(deployment, deployer::streamDeployment)
        assertTrue(waitUntil(30_000) { app.work.resolve("waiting").exists() })
        val rollout = deployer.rollout(svc.id)
        await(stream(rollout, deployer::streamRollout), rollout, DeploymentStatus.FAILED)
        assertThrows<IllegalStateException> { services.stop(svc.id) }
        assertEquals(recovered, services.getById(svc.id).pid)
        gate.delete()
        await(done, deployment, DeploymentStatus.SUCCESS)
        val c = running("C")

        val restart = deployer.rollout(svc.id)
        await(stream(restart, deployer::streamRollout), restart, DeploymentStatus.SUCCESS)
        assertNotEquals(c, running("C"))
        // Opening the stream again must not run the release again.
        val pid = running("C")
        await(stream(restart, deployer::streamRollout), restart, DeploymentStatus.SUCCESS)
        assertEquals(pid, running("C"))

        val rollback = deployer.rollback(svc.id)
        await(stream(rollback, deployer::streamRollback), rollback, DeploymentStatus.ROLLED_BACK)
        running("B")

        // A failed deployment of a stopped service leaves it stopped.
        services.stop(svc.id)
        deploy("bad", DeploymentStatus.FAILED)
        assertEquals(Hold.STOPPED, services.getById(svc.id).hold)
        assertTrue(app.copies().isEmpty())
        assertTrue(messages.isEmpty())
    }

    @ParameterizedTest
    @EnumSource(BuildTool::class)
    fun crashLoop(tool: BuildTool) {
        val app = fixture.App(tool)
        val svc = launchd(app)
        monitor.check()
        app.mode.writeText("crash")
        kill(svc.pid!!)
        assertTrue(
            waitUntil(60_000) {
                monitor.check()
                services.getById(svc.id).hold == Hold.CRASH_LOOP
            },
        )
        assertTrue(fixture.labels().isEmpty() && !jobs.plist(svc).exists())
        repeat(3) { monitor.check() }
        services.startEnabledServices()
        alerts.close()
        assertTrue(app.copies().isEmpty())
        assertEquals(1, messages.size)
        assertTrue("[Crash loop] STOPPED" in messages.single() && "exit code 3" in messages.single(), messages.single())
        app.mode.writeText("ok")
        app.awaitVersion("A", services.start(svc.id).pid!!)
        assertNull(services.getById(svc.id).hold)
    }

    @ParameterizedTest
    @EnumSource(BuildTool::class)
    fun switching(tool: BuildTool) {
        val app = fixture.App(tool)
        val id = services.create(app.service()).id
        assertEquals(ProcessManager.NOHUP, repo.findById(id)!!.processManager)
        val old = services.start(id).pid!!
        app.awaitVersion("A", old)

        fun assertRuns(manager: ProcessManager): Long {
            val svc = services.getById(id)
            assertEquals(manager, svc.processManager)
            assertNull(svc.switchingTo)
            app.awaitVersion("A", svc.pid!!)
            assertEquals(listOf(svc.pid), app.copies())
            assertEquals(
                if (manager ==
                    ProcessManager.LAUNCHD
                ) {
                    listOf(jobs.label(svc))
                } else {
                    emptyList()
                },
                fixture.labels(),
            )
            assertEquals(manager == ProcessManager.LAUNCHD, jobs.plist(svc).exists())
            return svc.pid!!
        }

        // Refused before anything stops.
        val env = app.env.readText()
        app.env.delete()
        assertThrows<IllegalArgumentException> { switcher.switch(id, ProcessManager.LAUNCHD) }
        app.env.writeText(env)
        assertEquals(old, assertRuns(ProcessManager.NOHUP))

        // Never healthy, and exiting at once: both return to the old method.
        app.mode.writeText("sick")
        props.launchd.switchTimeout = java.time.Duration.ofSeconds(3)
        var error = assertThrows<IllegalStateException> { switcher.switch(id, ProcessManager.LAUNCHD) }
        assertTrue(
            "기존 방식 NOHUP(으)로 다시 시작했습니다: 3초 안에 정상 응답을 확인하지 못했습니다 (마지막 결과: HTTP 503)" in error.message!!,
            error.message,
        )
        app.mode.writeText("ok")
        assertRuns(ProcessManager.NOHUP)
        app.mode.writeText("crash")
        error = assertThrows<IllegalStateException> { switcher.switch(id, ProcessManager.LAUNCHD) }
        assertTrue("서비스가 중단된 상태입니다" in error.message!!, error.message)
        assertTrue(app.copies().isEmpty() && fixture.labels().isEmpty())
        app.mode.writeText("ok")
        services.start(id)
        assertRuns(ProcessManager.NOHUP)
        props.launchd.switchTimeout = java.time.Duration.ofSeconds(20)

        switcher.switch(id, ProcessManager.LAUNCHD)
        val separate = assertRuns(ProcessManager.LAUNCHD)
        switcher.switch(id, ProcessManager.LAUNCHD)
        assertEquals(separate, assertRuns(ProcessManager.LAUNCHD), "a repeat must not restart the service")

        // Interrupted at any point: the next start of minico, or a repeat, finishes the change.
        repo.beginSwitch(id, ProcessManager.NOHUP)
        services.startEnabledServices()
        switcher.resume()
        assertRuns(ProcessManager.NOHUP)
        repo.beginSwitch(id, ProcessManager.LAUNCHD)
        services.stopProcess(repo.findById(id)!!)
        jobs.start(repo.findById(id)!!)
        switcher.resume()
        assertRuns(ProcessManager.LAUNCHD)
        repo.beginSwitch(id, ProcessManager.NOHUP)
        switcher.switch(id, ProcessManager.LAUNCHD) // cancelled
        assertRuns(ProcessManager.LAUNCHD)

        // The way back fails the same way.
        app.mode.writeText("sick")
        props.launchd.switchTimeout = java.time.Duration.ofSeconds(3)
        assertThrows<IllegalStateException> { switcher.switch(id, ProcessManager.NOHUP) }
        app.mode.writeText("ok")
        assertRuns(ProcessManager.LAUNCHD)
        switcher.switch(id, ProcessManager.NOHUP)
        assertRuns(ProcessManager.NOHUP)

        // A stopped service changes its setting only.
        services.stop(id)
        switcher.switch(id, ProcessManager.LAUNCHD)
        assertEquals(Hold.STOPPED, services.getById(id).hold)
        assertTrue(app.copies().isEmpty() && fixture.labels().isEmpty())
        assertTrue(messages.isEmpty())
    }
}

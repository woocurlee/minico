package com.minico.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.minico.domain.BuildTool
import com.minico.domain.DeploymentHistory
import com.minico.domain.DeploymentStatus
import com.minico.domain.Hold
import com.minico.domain.ManagedService
import com.minico.domain.ProcessManager
import com.minico.domain.ReleaseStage
import com.minico.domain.ServiceStatus
import com.minico.repository.DeploymentRepository
import com.minico.repository.ManagedServiceRepository
import java.io.File
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.measureTimeMillis
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

/** What counts as a successful release, and what happens to one that fails. Real processes, see [LaunchdFixture]. */
class ReleaseTest {
    private val fixture = LaunchdFixture()
    private val props = fixture.props()
    private val json = jacksonObjectMapper()
    private val messages = CopyOnWriteArrayList<String>()
    private val alerts =
        object : MonitoringAlerts(MonitoringSlack(props, json), MonitoringEmail(props)) {
            override fun send(message: String) {
                messages += message
            }
        }
    private lateinit var jdbc: JdbcTemplate
    private lateinit var repo: ManagedServiceRepository
    private lateinit var history: DeploymentRepository
    private lateinit var services: ServiceManagementService
    private lateinit var health: HealthCheckService
    private lateinit var verification: StartVerification
    private lateinit var deployer: DeploymentService
    private lateinit var monitor: CrashLoopMonitor

    @BeforeEach
    fun setUp() {
        val source = DriverManagerDataSource("jdbc:sqlite:${fixture.root.resolve("db")}?busy_timeout=10000")
        ResourceDatabasePopulator(ClassPathResource("schema.sql")).execute(source)
        jdbc = JdbcTemplate(source)
        repo = ManagedServiceRepository(jdbc)
        history = DeploymentRepository(jdbc)
        restartMinico()
    }

    private fun restartMinico() {
        val jobs = ServiceJobs(props)
        services = ServiceManagementService(repo, props, jobs)
        health = HealthCheckService(repo, props, jdbc, json, ThreadPoolTaskScheduler(), alerts, services)
        verification = StartVerification(health, jobs, props)
        deployer = DeploymentService(repo, history, services, verification, health, props)
        monitor = CrashLoopMonitor(repo, services, jobs, alerts, props)
    }

    @AfterEach
    fun tearDown() = fixture.close()

    private fun start(
        app: LaunchdFixture.App,
        manager: ProcessManager,
    ): Long {
        val id = services.create(app.service()).id
        repo.finishSwitch(id, manager)
        services.start(id)
        return id
    }

    private fun await(
        id: Long,
        open: (Long, SseEmitter) -> Unit,
    ): DeploymentHistory {
        val done = CountDownLatch(1)
        open(
            id,
            object : SseEmitter() {
                override fun complete() = done.countDown()
            },
        )
        assertTrue(done.await(90, TimeUnit.SECONDS))
        return history.findById(id)!!
    }

    private fun DeploymentHistory.expect(
        status: DeploymentStatus,
        stage: ReleaseStage?,
        vararg text: String,
    ): DeploymentHistory {
        assertEquals(status to stage, this.status to this.stage, errorMessage)
        for (part in text) assertTrue(part in errorMessage!!, errorMessage)
        return this
    }

    private fun LaunchdFixture.App.assertRuns(
        id: Long,
        version: String,
    ): Long {
        val svc = services.getById(id)
        awaitVersion(version, svc.pid!!)
        assertEquals(listOf(svc.pid), copies())
        assertFalse(fixture.root.resolve("releases/$name/.current").exists())
        return svc.pid!!
    }

    @ParameterizedTest
    @CsvSource("GRADLE,NOHUP", "NPM,LAUNCHD")
    fun outcomes(
        tool: BuildTool,
        manager: ProcessManager,
    ) {
        props.launchd.crashLimit = 1 // a single exit counted during a release would stop the service
        val app = fixture.App(tool)
        val id = start(app, manager)

        fun deploy(version: String): DeploymentHistory {
            app.version(version)
            return await(deployer.deploy(id), deployer::streamDeployment)
        }

        fun rollout() = await(deployer.rollout(id), deployer::streamRollout)

        fun rollback() = await(deployer.rollback(id), deployer::streamRollback)
        val watching =
            thread {
                runCatching {
                    while (true) {
                        monitor.check()
                        Thread.sleep(200)
                    }
                }
            }
        try {
            app.assertRuns(id, "A")
            val slow = deploy("slow").expect(DeploymentStatus.SUCCESS, null)
            assertNotNull(slow.commitHash)
            assertNull(slow.errorMessage)
            val slowPid = app.assertRuns(id, "slow")

            deploy("fail").expect(DeploymentStatus.FAILED, ReleaseStage.KEPT, "빌드에 실패했습니다", "중단되지 않았고")
            assertEquals(slowPid, app.assertRuns(id, "slow"))

            deploy("bad").expect(DeploymentStatus.FAILED, ReleaseStage.RESTORED, "시작 직후 종료", "복원했고 정상 실행을 확인")
            app.assertRuns(id, "slow")
            val elapsed =
                measureTimeMillis {
                    deploy(
                        "dies",
                    ).expect(DeploymentStatus.FAILED, ReleaseStage.RESTORED, "정상 확인 전에 종료")
                }
            assertTrue(elapsed < 20_000, "an exit must end the wait at once, took $elapsed ms")
            app.assertRuns(id, "slow")

            props.deployment.healthTimeout = Duration.ofSeconds(6)
            deploy("sick").expect(DeploymentStatus.FAILED, ReleaseStage.RESTORED, "6초 안에", "HTTP 503", "복원했고")
            app.assertRuns(id, "slow")
            rollout().expect(DeploymentStatus.SUCCESS, null)

            deploy("B").expect(DeploymentStatus.SUCCESS, null)
            app.mode.writeText("sick:slow")
            rollback().expect(DeploymentStatus.FAILED, ReleaseStage.RESTORED, "이전 버전을 실행하지 못했습니다", "롤백 전 버전으로 복원했고")
            app.assertRuns(id, "B")
            assertTrue(messages.isEmpty(), "$messages")

            // Nothing is healthy any more: one alert, then one recovery, and probes add nothing.
            app.mode.writeText("sick")
            deploy("C").expect(DeploymentStatus.FAILED, ReleaseStage.DOWN, "복원도 실패했습니다", "HTTP 503", "프로세스는 실행 중이지만")
            assertEquals(ServiceStatus.ERROR, services.getById(id).status)
            repeat(2) { health.checkAll() }
            assertEquals(1, messages.size, "$messages")
            assertTrue("fixture [Deploy] DOWN — " in messages.single())
            rollout().expect(DeploymentStatus.FAILED, ReleaseStage.DOWN, "같은 버전의 재시작이라")
            assertEquals(1, messages.size, "still the same outage")
            app.mode.writeText("ok")
            repeat(2) { health.checkAll() }
            assertEquals(2, messages.size, "$messages")
            assertTrue("RECOVERED" in messages.last())
            app.assertRuns(id, "B")
            rollback().expect(DeploymentStatus.ROLLED_BACK, null)
            app.assertRuns(id, "slow")

            // Without a health URL, staying up and listening on the port has to do.
            repo.update(repo.findById(id)!!.copy(healthCheckUrl = ""))
            props.deployment.minUptime = Duration.ofSeconds(5)
            deploy("dies").expect(DeploymentStatus.FAILED, ReleaseStage.RESTORED)
            assertTrue(measureTimeMillis { deploy("sick").expect(DeploymentStatus.SUCCESS, null) } > 5_000)
            repo.update(repo.findById(id)!!.copy(healthCheckUrl = app.service().healthCheckUrl))
            rollback().expect(DeploymentStatus.ROLLED_BACK, null)

            // A service the owner stopped stays stopped after a failed release.
            services.stop(id)
            deploy("sick").expect(DeploymentStatus.FAILED, ReleaseStage.STOPPED, "시작하지 않았습니다")
            assertEquals(Hold.STOPPED, repo.findById(id)!!.hold)
            assertTrue(app.copies().isEmpty())
            assertEquals(2, messages.size, "$messages")
        } finally {
            watching.interrupt()
            watching.join()
        }
    }

    @Test
    fun anAnswerFromAnotherProcessDoesNotCount() {
        val app = fixture.App(BuildTool.NPM)
        val id = start(app, ProcessManager.NOHUP)
        app.assertRuns(id, "A")
        val other = ProcessBuilder("/bin/sleep", "60").start()
        try {
            assertTrue(health.isHealthy(services.getById(id)))
            val error =
                assertThrows<IllegalStateException> {
                    verification.await(services.getById(id), other.pid(), Duration.ofSeconds(2))
                }
            assertTrue("다른 프로세스가 사용 중: PID ${services.getById(id).pid}" in error.message!!, error.message)
        } finally {
            other.destroyForcibly().waitFor()
        }
    }

    /** Every point at which minico can die. [MinicoRestartTest] kills a real one. */
    @Test
    fun interruptedReleases() {
        val app = fixture.App(BuildTool.NPM)
        val id = start(app, ProcessManager.LAUNCHD)
        val first = app.assertRuns(id, "A")

        fun interrupted(
            stage: ReleaseStage?,
            change: (ReleaseFiles) -> Unit,
        ): Long {
            val release = deployer.deploy(id)
            if (stage != null) history.updateStage(release, stage)
            change(ReleaseFiles(repo.findById(id)!!, props.releasesDir))
            return release
        }

        fun resume(release: Long): DeploymentHistory {
            restartMinico()
            deployer.restoreInterrupted()
            services.startEnabledServices()
            deployer.concludeInterrupted()
            assertTrue(waitUntil(30_000) { history.findById(release)!!.status != DeploymentStatus.RUNNING })
            // The files go after the result is recorded.
            assertTrue(waitUntil(5_000) { !fixture.root.resolve("releases/fixture/.current").exists() })
            return history.findById(release)!!
        }

        fun build(version: String) {
            app.version(version)
            LaunchdFixture.command("sh", "build.sh", dir = app.work)
        }

        resume(interrupted(null) {}).expect(DeploymentStatus.FAILED, null, "시작되기 전에")
        resume(
            interrupted(ReleaseStage.PREPARING) {
                it.capture()
                build("B")
            },
        ).expect(DeploymentStatus.FAILED, ReleaseStage.KEPT)
        assertEquals(first, app.assertRuns(id, "A"))
        assertEquals("A", app.work.resolve(".next/BUILD_ID").readText())

        // The unchecked new version runs already.
        resume(
            interrupted(ReleaseStage.REPLACING) {
                it.capture()
                build("B")
                services.start(id)
            },
        ).expect(DeploymentStatus.FAILED, ReleaseStage.RESTORED)
        app.assertRuns(id, "A")

        // Filed as the previous version, so the new one had passed its check.
        resume(
            interrupted(ReleaseStage.REPLACING) {
                it.capture()
                build("B")
                it.commit(it.live!!) {}
            },
        ).expect(DeploymentStatus.SUCCESS, null)
        app.assertRuns(id, "B")
        assertTrue(messages.isEmpty())

        app.mode.writeText("crash")
        resume(
            interrupted(ReleaseStage.REPLACING) {
                it.capture()
                services.stopForRelease(id)
            },
        ).expect(DeploymentStatus.FAILED, ReleaseStage.DOWN, "서비스가 중단된 상태")
        assertEquals(1, messages.size)
    }

    /** `next start` needs more than `.next`, see [ReleaseFiles]. */
    @Test
    fun npmVersionsIncludeDependenciesAndSource() {
        val upstream = fixture.root.resolve("upstream").apply { mkdir() }
        val work = fixture.root.resolve("clone")

        fun git(
            dir: File,
            vararg args: String,
        ) = LaunchdFixture
            .command(
                "git",
                "-c",
                "user.name=Test",
                "-c",
                "user.email=test@example.org",
                "-c",
                "commit.gpgsign=false",
                *args,
                dir = dir,
            ).let { (exit, output) ->
                assertEquals(0, exit, output)
                output.trim()
            }

        fun publish(version: String) {
            upstream.resolve("next.config.js").writeText(version)
            upstream.resolve("package-lock.json").writeText(version)
            upstream.resolve("only-$version").writeText(version)
            git(upstream, "add", "-A")
            git(upstream, "commit", "-q", "-m", version)
        }

        fun build(version: String) {
            work.resolve("node_modules/dep").mkdirs()
            work.resolve("node_modules/dep/index.js").writeText(version)
            work.resolve(".next").mkdirs()
            work.resolve(".next/BUILD_ID").writeText(version)
        }
        upstream.resolve(".gitignore").writeText(".next\nnode_modules\n")
        git(upstream.apply { git(this, "init", "-q", "-b", "main") }, "status")
        publish("A")
        git(fixture.root, "clone", "-q", upstream.path, work.path)
        build("A")
        val outside =
            fixture.root.resolve("linked").apply {
                mkdir()
                resolve("keep").writeText("x")
            }
        Files.createSymbolicLink(work.resolve("node_modules/linked").toPath(), outside.toPath())
        work.resolve("local.txt").writeText("untracked")

        val files =
            ReleaseFiles(
                ManagedService(
                    name = "app",
                    displayName = "App",
                    workingDir = work.path,
                    startCommand = "x",
                    buildTool = BuildTool.NPM,
                ),
                props.releasesDir,
            )

        fun assertVersion(version: String) {
            for (file in listOf(
                "next.config.js",
                "package-lock.json",
                "only-$version",
                "node_modules/dep/index.js",
                ".next/BUILD_ID",
            )) {
                assertEquals(version, work.resolve(file).readText(), file)
            }
            assertTrue(Files.isSymbolicLink(work.resolve("node_modules/linked").toPath()))
            assertFalse(work.resolve(".next/.minico-runtime").exists())
            assertEquals("main", git(work, "branch", "--show-current"))
            assertTrue(work.list()!!.none { it.startsWith(".release-") })
            assertTrue(outside.resolve("keep").exists() && work.resolve("local.txt").exists())
        }

        fun update() {
            git(work, "pull", "-q", "origin", "main")
            build("B")
            work.resolve("package-lock.json").appendText(" changed by npm install")
        }
        files.capture()
        publish("B")
        update()
        files.restore()
        files.discard()
        assertNull(files.warning)
        assertVersion("A")
        assertFalse(work.resolve("only-B").exists())

        // The same deployment succeeds later, and a rollback brings everything back, too.
        files.capture()
        update()
        files.commit(files.live!!) {}
        files.capture()
        files.install(files.previous)
        files.discard()
        assertVersion("A")

        // Local changes are never overwritten. The rest is still restored.
        files.capture()
        git(work, "pull", "-q", "origin", "main")
        build("B")
        work.resolve("next.config.js").writeText("mine")
        files.restore()
        assertNotNull(files.warning)
        assertEquals("mine", work.resolve("next.config.js").readText())
        assertEquals("A", work.resolve("node_modules/dep/index.js").readText())
        files.discard()

        // Copies made before this feature hold only .next.
        files.previous.resolve(".minico-runtime").deleteRecursively()
        assertFalse(files.isComplete(files.previous))
        files.install(files.previous)
        assertEquals("A", work.resolve(".next/BUILD_ID").readText())
    }
}

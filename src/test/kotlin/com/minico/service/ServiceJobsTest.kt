package com.minico.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.minico.config.MinicoProperties
import com.minico.config.SchemaMigrationRunner
import com.minico.domain.Hold
import com.minico.domain.ManagedService
import com.minico.domain.ProcessManager
import com.minico.domain.ServiceStatus
import com.minico.repository.DeploymentRepository
import com.minico.repository.ManagedServiceRepository
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler

/** Records calls instead of touching launchd. The PIDs do not exist, so nothing can be signalled. */
class FakeLaunchctl : Launchctl {
    val jobs = HashMap<String, JobState>()
    val calls = mutableListOf<String>()
    var failure: String? = null
    private var nextPid = 900_000_000L

    override fun find(label: String): JobState? {
        failure?.let { error(it) }
        return jobs[label]
    }

    override fun bootstrap(plist: File) {
        val label = plist.name.removeSuffix(".plist")
        assertTrue(plist.isFile)
        check(label !in jobs) { "Bootstrap failed: 5" }
        calls += "bootstrap"
        jobs[label] = JobState(nextPid++, 1, null)
    }

    override fun bootout(label: String) {
        calls += "bootout"
        jobs.remove(label)
    }

    fun exits(
        label: String,
        times: Int = 1,
    ) {
        jobs.computeIfPresent(label) { _, job -> JobState(nextPid++, job.runs + times, "exit code 3") }
    }
}

class ServiceJobsTest {
    @TempDir lateinit var root: File
    private val launchctl = FakeLaunchctl()
    private val props = MinicoProperties()
    private val messages = mutableListOf<String>()
    private lateinit var jdbc: JdbcTemplate
    private lateinit var repo: ManagedServiceRepository
    private lateinit var jobs: ServiceJobs
    private lateinit var services: ServiceManagementService
    private lateinit var monitor: CrashLoopMonitor
    private val alerts by lazy {
        object : MonitoringAlerts(MonitoringSlack(props, jacksonObjectMapper()), MonitoringEmail(props)) {
            override fun send(message: String) {
                messages += message
            }
        }
    }

    @BeforeEach
    fun setUp() {
        props.logDir = root.resolve("logs").path
        props.launchd.labelPrefix = "fake."
        props.launchd.agentsDir = root.resolve("agents").path
        val source = DriverManagerDataSource("jdbc:sqlite:${root.resolve("db")}")
        ResourceDatabasePopulator(ClassPathResource("schema.sql")).execute(source)
        jdbc = JdbcTemplate(source)
        repo = ManagedServiceRepository(jdbc)
        jobs = ServiceJobs(props, launchctl)
        restartMinico()
    }

    private fun restartMinico() {
        services = ServiceManagementService(repo, props, jobs)
        monitor = CrashLoopMonitor(repo, services, jobs, alerts, props)
    }

    private fun service(
        name: String = "demo",
        launchd: Boolean = true,
        enabled: Boolean = true,
        port: Int? = null,
    ): ManagedService {
        val svc =
            repo.save(
                ManagedService(
                    name = name,
                    displayName = name,
                    workingDir = root.path,
                    startCommand = "true",
                    enabled = enabled,
                    port = port,
                ),
            )
        if (launchd) repo.finishSwitch(svc.id, ProcessManager.LAUNCHD)
        return repo.findById(svc.id)!!
    }

    @Test
    fun plistIsEscapedPrivateAndWithoutEnvValues() {
        val dir = root.resolve("a <b> & \"c\" 'd' 한글").apply { mkdir() }
        val env = dir.resolve("my.env").apply { writeText("TOKEN=topsecret\n") }
        val svc =
            service().copy(
                workingDir = dir.path,
                envFile = env.path,
                startCommand = "run \"x y\" '<&>' {jar_path}",
                jarPath = "/j.jar",
            )
        jobs.write(svc)
        val file = jobs.plist(svc)
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())))
        assertEquals(listOf(file.name), file.parentFile.list()!!.toList())
        assertFalse("topsecret" in file.readText())
        val process =
            ProcessBuilder(
                "/usr/bin/plutil",
                "-convert",
                "json",
                "-o",
                "-",
                file.path,
            ).redirectErrorStream(true).start()
        val plist = jacksonObjectMapper().readTree(process.inputStream)
        assertEquals(0, process.waitFor())
        assertEquals("fake.demo", plist["Label"].asText())
        assertEquals(dir.path, plist["WorkingDirectory"].asText())
        assertEquals(env.path, plist["ProgramArguments"][3].asText())
        assertEquals("run \"x y\" '<&>' /j.jar", plist["ProgramArguments"][4].asText())
        assertEquals(System.getenv("PATH"), plist["EnvironmentVariables"]["PATH"].asText())
        assertEquals(root.resolve("logs/demo/demo.log").path, plist["StandardOutPath"].asText())
        assertTrue(plist["KeepAlive"].asBoolean() && plist["RunAtLoad"].asBoolean())
        assertThrows<IllegalArgumentException> { jobs.render(svc.copy(startCommand = "a\u0001b")) }
        for (name in listOf("../x", "a b", "", "a/b")) {
            assertThrows<IllegalArgumentException> {
                jobs.validate(svc.copy(name = name))
            }
        }
    }

    /** The launchd loader and the old method must hand over the same environment. */
    @Test
    fun loaderFollowsTheExistingEnvRules() {
        val env = root.resolve("x.env")
        env.writeBytes(
            (
                "\uFEFFFX_BOM=1\nFX_PLAIN=1\r\nFX_SPACES =  a  b  \rFX_DOUBLE=\"a b \"\n" +
                    "FX_SINGLE='it's'\nFX_NESTED=\"'x'\"\n" +
                    "FX_HALF=\"x\nFX_ONE=\"\nFX_EMPTY=\nFX_EMPTYQ=\"\"\nFX_EQ=a=b==c\n" +
                    "#FX_COMMENT=1\n #FX_INDENTED=1\nno equals\n" +
                    "FX_SHELL=\$HOME`id`\$(id)\\n;|&<>*?!~ # not a comment\n" +
                    "FX_HANGUL=비밀 번호\u00A0\u3000\nFX_TWICE=1\nFX_TWICE=2\n" +
                    "fx.dotted-name=1\nexport FX_EXPORT=1\n\u2003FX_WIDE\u2003=\u2003w\u2003\nFX_LAST='no newline'"
            ).toByteArray(),
        )
        val svc =
            service().copy(
                envFile = env.path,
                startCommand = "exec perl -e 'print map { \"\$_=\$ENV{\$_}\\0\" } grep { /fx/i } keys %ENV'",
            )
        val args =
            jacksonObjectMapper()
                .readTree(
                    ProcessBuilder(
                        "/usr/bin/plutil",
                        "-convert",
                        "json",
                        "-o",
                        "-",
                        jobs.run {
                            write(svc)
                            plist(svc).path
                        },
                    ).start().inputStream,
                )["ProgramArguments"]
                .map { it.asText() }
        val output =
            ProcessBuilder(args)
                .start()
                .inputStream
                .readBytes()
                .toString(Charsets.UTF_8)
        val actual =
            output.split('\u0000').filter { it.isNotEmpty() }.associate {
                it.substringBefore('=') to
                    it.substringAfter('=')
            }
        assertEquals(parseEnv(env).filterKeys { "fx" in it.lowercase() }, actual)
        assertEquals("비밀 번호", actual["FX_HANGUL"])
        assertEquals("1", actual["fx.dotted-name"])
        assertEquals("w", actual["FX_WIDE"])

        env.delete()
        assertEquals(78, ProcessBuilder(args).start().waitFor())
    }

    @Test
    fun parsesLaunchctlOutput() {
        assertEquals(
            JobState(42, 3, "exit code 1"),
            SystemLaunchctl.parse(
                "gui/501/x = {\n\tstate = running\n\tenv = {\n\t\tpid = 7\n\t\truns = 9\n\t}\n\truns = 3\n\tpid = 42\n\tlast exit code = 1\n}",
            ),
        )
        assertEquals(
            JobState(null, 1, null),
            SystemLaunchctl.parse("x = {\n\truns = 1\n\tlast exit code = (never exited)\n}"),
        )
        assertThrows<IllegalStateException> { SystemLaunchctl.parse("something else") }
    }

    @Test
    fun anUnreadableLaunchdStateNeverStartsASecondCopy() {
        val svc = service()
        launchctl.failure = "boom"
        services.startEnabledServices()
        assertThrows<IllegalStateException> { services.start(svc.id) }
        assertEquals(ServiceStatus.UNKNOWN, services.getById(svc.id).status)
        assertTrue(launchctl.calls.isEmpty())
    }

    @Test
    fun startupStartsOnlyWhatShouldRunAndIsNotLoaded() {
        val running = service("running").also { services.start(it.id) }
        val missing = service("missing")
        val stopped =
            service("stopped").also {
                services.start(it.id)
                services.stop(it.id)
            }
        val disabled = service("disabled", enabled = false).also { jobs.write(it) }
        val pid = services.getById(running.id).pid
        launchctl.calls.clear()
        restartMinico()
        services.startEnabledServices()
        assertEquals(listOf("bootstrap"), launchctl.calls)
        assertEquals(pid, services.getById(running.id).pid)
        assertEquals(ServiceStatus.RUNNING, services.getById(missing.id).status)
        assertEquals(ServiceStatus.STOPPED, services.getById(stopped.id).status)
        // The files decide what a login starts.
        assertEquals(setOf("fake.running.plist", "fake.missing.plist"), root.resolve("agents").list()!!.toSet())
        assertThrows<IllegalStateException> { services.start(disabled.id) }
    }

    @Test
    fun disablingRemovesTheLoginItemAndEnablingRestoresIt() {
        val svc = service().also { services.start(it.id) }
        services.update(svc.id, svc.copy(enabled = false))
        assertFalse(jobs.plist(svc).exists())
        services.update(svc.id, svc.copy(enabled = true, startCommand = "changed"))
        assertTrue("changed" in jobs.plist(svc).readText())
        assertEquals(listOf("bootstrap"), launchctl.calls)
        services.delete(svc.id)
        assertTrue(launchctl.jobs.isEmpty() && !jobs.plist(svc).exists())
    }

    @Test
    fun jobOfARestoredOlderDatabaseIsAdopted() {
        val svc = service().also { services.start(it.id) }
        jdbc.update("UPDATE managed_services SET process_manager='NOHUP'")
        services.startEnabledServices()
        assertEquals(ProcessManager.LAUNCHD, services.getById(svc.id).processManager)
        assertEquals(listOf("bootstrap"), launchctl.calls)
    }

    @Test
    fun crashLoopStopsTheJobAndAlertsOnce() {
        val svc = service().also { services.start(it.id) }
        var now = 0L
        monitor.clock = { now }
        monitor.check()
        // Four exits, then a quiet period longer than the window: not a loop.
        launchctl.exits("fake.demo", 4)
        monitor.check()
        now += Duration.ofMinutes(11).toNanos()
        monitor.check()
        launchctl.exits("fake.demo", 4)
        monitor.check()
        assertTrue(messages.isEmpty())
        launchctl.exits("fake.demo")
        repeat(3) { monitor.check() }
        assertEquals(1, messages.size)
        assertTrue(
            "demo [Crash loop] STOPPED — 5 unexpected exits within 10 min, last: exit code 3" in messages.single(),
        )
        assertTrue(launchctl.jobs.isEmpty() && !jobs.plist(svc).exists())
        assertEquals(Hold.CRASH_LOOP, services.getById(svc.id).hold)
        assertEquals(ServiceStatus.ERROR, services.getById(svc.id).status)
        restartMinico()
        services.startEnabledServices()
        assertTrue(launchctl.jobs.isEmpty(), "a minico restart must not revive it")
        services.start(svc.id)
        assertNull(services.getById(svc.id).hold)
        monitor.check()
        assertEquals(1, messages.size)
    }

    @Test
    fun deliberateRestartsAndEarlierRunsAreNotCrashes() {
        props.launchd.crashLimit = 2 // below the number of deliberate restarts
        val svc = service().also { services.start(it.id) }
        repeat(3) {
            services.start(svc.id)
            monitor.check()
        }
        services.stop(svc.id)
        monitor.check()
        services.start(svc.id)
        launchctl.exits("fake.demo", 50) // while minico was down
        restartMinico()
        repeat(2) { monitor.check() }
        assertTrue(messages.isEmpty())
        // A loop that still goes on is detected by its next exits.
        repeat(2) {
            launchctl.exits("fake.demo")
            monitor.check()
        }
        assertEquals(1, messages.size)
    }

    @Test
    fun interruptedStopIsFinished() {
        val svc = service().also { services.start(it.id) }
        repo.updateHold(svc.id, Hold.STOPPED)
        monitor.check()
        assertTrue(launchctl.jobs.isEmpty() && !jobs.plist(svc).exists())
        assertTrue(messages.isEmpty())
    }

    @Test
    fun foreignListenerIsNamedAndLeftAlone() {
        ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { socket ->
            val svc = service(port = socket.localPort)
            val error = assertThrows<IllegalStateException> { services.requireReleasable(svc.id) }
            assertTrue(
                "포트 ${socket.localPort}을(를) 다른 프로세스가 사용 중입니다: PID ${ProcessHandle.current().pid()}" in error.message!!,
                error.message,
            )
        }
    }

    @Test
    fun oneOperationPerServiceAtATime() {
        val svc = service()
        val other = service("other")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holder =
            CompletableFuture.runAsync {
                services.exclusively(svc.id) {
                    entered.countDown()
                    release.await()
                }
            }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        try {
            assertThrows<IllegalStateException> { services.start(svc.id) }
            assertTrue(launchctl.calls.isEmpty())
            services.start(other.id)
        } finally {
            release.countDown()
        }
        holder.get(5, TimeUnit.SECONDS)
        services.start(svc.id)
    }

    @Test
    fun unfinishedSwitchBlocksOtherOperations() {
        val svc = service().also { services.start(it.id) }
        repo.beginSwitch(svc.id, ProcessManager.NOHUP)
        services.startEnabledServices()
        for (operation in listOf<() -> Unit>(
            { services.start(svc.id) },
            { services.stop(svc.id) },
            { services.delete(svc.id) },
            { services.requireReleasable(svc.id) },
        )) {
            assertThrows<IllegalStateException> { operation() }
        }
        assertEquals(listOf("bootstrap"), launchctl.calls)
    }

    @Test
    fun stoppedAndRestartingServicesDoNotAlert() {
        val port = ServerSocket(0).use { it.localPort }
        val svc = service()
        jdbc.update("UPDATE managed_services SET health_check_url=?", "http://127.0.0.1:$port/health")
        val timer = ThreadPoolTaskScheduler().apply { initialize() }
        try {
            val health = HealthCheckService(repo, props, jdbc, jacksonObjectMapper(), timer, alerts, services)

            fun age() = jdbc.update("UPDATE health_results SET result=json_set(result, '$.failedAt', 1)")
            services.start(svc.id)
            health.check(svc.id)
            age()
            health.check(svc.id)
            assertEquals("PENDING", health.results().single().state)
            services.stop(svc.id)
            age()
            health.checkAll()
            assertEquals(ServiceStatus.STOPPED, health.check(svc.id))
            assertTrue(messages.isEmpty())
            // The same failure alerts once the grace period after the start is over.
            props.launchd.startGrace = Duration.ZERO
            services.start(svc.id)
            age()
            health.check(svc.id)
            assertEquals(1, messages.size)
            assertTrue("DOWN" in messages.single())
        } finally {
            timer.shutdown()
        }
    }

    @Test
    fun olderDatabaseKeepsEveryServiceOnTheOldMethod() {
        val source = DriverManagerDataSource("jdbc:sqlite:${root.resolve("old")}")
        val old = JdbcTemplate(source)
        old.execute(
            "CREATE TABLE managed_services(id INTEGER PRIMARY KEY, name TEXT, display_name TEXT, description TEXT, " +
                "port INTEGER,working_dir TEXT, start_command TEXT, jar_path TEXT, git_repo TEXT, branch TEXT, " +
                "health_check_url TEXT, env_file TEXT,status TEXT, pid INTEGER, enabled INTEGER, " +
                "whitelisted INTEGER, created_at TEXT, updated_at TEXT)",
        )
        old.update(
            "INSERT INTO managed_services(name,display_name,working_dir,start_command,enabled,whitelisted) VALUES('a','A','.','x',1,1)",
        )
        repeat(2) { SchemaMigrationRunner(old).migrate() }
        val svc = ManagedServiceRepository(old).findAll().single()
        assertEquals(ProcessManager.NOHUP, svc.processManager)
        assertNull(svc.hold)
        assertNull(svc.switchingTo)
    }

    @Test
    fun olderDeploymentHistoryStaysReadable() {
        val source = DriverManagerDataSource("jdbc:sqlite:${root.resolve("old")}")
        val old = JdbcTemplate(source)
        ResourceDatabasePopulator(ClassPathResource("schema.sql")).execute(source)
        old.execute("ALTER TABLE deployment_history DROP COLUMN stage")
        old.update("INSERT INTO managed_services(name,display_name,working_dir,start_command) VALUES('a','A','.','x')")
        for (status in listOf("SUCCESS", "FAILED", "ROLLED_BACK")) {
            old.update(
                "INSERT INTO deployment_history(service_id,status,error_message) VALUES(1,?,'old reason')",
                status,
            )
        }
        repeat(2) { SchemaMigrationRunner(old).migrate() }
        val rows = DeploymentRepository(old).findByServiceId(1)
        assertEquals(listOf("ROLLED_BACK", "FAILED", "SUCCESS"), rows.map { it.status.name })
        assertTrue(rows.all { it.stage == null && it.errorMessage == "old reason" })
    }
}

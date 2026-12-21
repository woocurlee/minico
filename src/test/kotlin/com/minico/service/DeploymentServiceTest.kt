package com.minico.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.minico.config.MinicoProperties
import com.minico.domain.BuildTool
import com.minico.domain.DeploymentStatus
import com.minico.domain.ManagedService
import com.minico.repository.DeploymentRepository
import com.minico.repository.ManagedServiceRepository
import java.io.File
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

class DeploymentServiceTest {
    @TempDir lateinit var root: File

    @ParameterizedTest
    @EnumSource(BuildTool::class)
    fun runningVersions(tool: BuildTool) {
        val source = DriverManagerDataSource("jdbc:sqlite:${root.resolve("db")}")
        ResourceDatabasePopulator(ClassPathResource("schema.sql")).execute(source)
        val services = ManagedServiceRepository(JdbcTemplate(source))
        val history = DeploymentRepository(JdbcTemplate(source))
        val props =
            MinicoProperties().apply {
                releasesDir = root.resolve("releases").path
                logDir = root.resolve("logs").path
            }
        props.deployment.minUptime = Duration.ofSeconds(1)
        val json = jacksonObjectMapper()
        val jobs = ServiceJobs(props, FakeLaunchctl())
        val manager = ServiceManagementService(services, props, jobs)
        val health =
            HealthCheckService(
                services,
                props,
                JdbcTemplate(source),
                json,
                ThreadPoolTaskScheduler(),
                MonitoringAlerts(MonitoringSlack(props, json), MonitoringEmail(props)),
                manager,
            )
        val deployer =
            DeploymentService(services, history, manager, StartVerification(health, jobs, props), health, props)
        val work = root.resolve("work").apply { mkdir() }

        fun run(vararg args: String) {
            val process = ProcessBuilder(*args).directory(work).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(0, process.waitFor(), output)
        }
        val npm = tool == BuildTool.NPM
        val jar = "build/libs/bookview-0.0.1.jar"
        if (npm) {
            work
                .resolve(
                    "package.json",
                ).writeText("""{"name":"fixture","version":"1.0.0","scripts":{"build":"sh build.sh"}}""")
            work.resolve("build.sh").writeText(
                """
                mkdir -p .next
                cp version .next/BUILD_ID
                echo "const v='$(cat version)'; if(v==='bad') process.exit(1); require('fs').writeFileSync('running', process.pid+' '+v); setInterval(()=>{},1000)" > .next/app.js
                test "$(cat version)" != fail
                """.trimIndent(),
            )
        } else {
            work.resolve("Main.java").writeText(
                """
                import java.nio.file.*;
                public class Main {
                    public static void main(String[] args) throws Exception {
                        String v = new String(Main.class.getResourceAsStream("/version").readAllBytes());
                        if (v.equals("bad")) System.exit(1);
                        Files.writeString(Path.of("running"), ProcessHandle.current().pid()+" "+v);
                        Thread.sleep(180000);
                    }
                }
                """.trimIndent(),
            )
            run("javac", "--release", "17", "Main.java")
            work.resolve("gradlew").apply {
                writeText(
                    """#!/bin/sh
set -e
mkdir -p build/libs
jar --create --date=2024-01-01T00:00:00Z --file=$jar --main-class=Main Main.class version
test "$(cat version)" != fail
""",
                )
                setExecutable(true)
            }
        }
        run("git", "init", "-b", "main")
        run(
            "git",
            "-c",
            "user.name=Test",
            "-c",
            "user.email=test@example.org",
            "commit",
            "--allow-empty",
            "--no-gpg-sign",
            "-m",
            "fixture",
        )
        run("git", "remote", "add", "origin", ".")
        val version = work.resolve("version")
        version.writeText("A")
        run("sh", if (npm) "build.sh" else "gradlew")
        val svc =
            services.save(
                ManagedService(
                    name = "fixture",
                    displayName = "Fixture",
                    workingDir = work.path,
                    buildTool = tool,
                    startCommand = if (npm) "node .next/app.js" else "java -jar $jar",
                    jarPath = if (npm) null else work.resolve(jar).path,
                ),
            )
        val files = ReleaseFiles(svc, props.releasesDir)

        fun running(expected: String) {
            val pid = manager.getById(svc.id).pid!!
            assertTrue(ProcessHandle.of(pid).get().isAlive)
            assertEquals("$pid $expected", work.resolve("running").readText())
        }

        fun release(
            next: String?,
            status: DeploymentStatus,
        ) {
            val done = CountDownLatch(1)
            val emitter =
                object : SseEmitter() {
                    override fun complete() {
                        done.countDown()
                    }
                }
            val id = if (next == null) deployer.rollback(svc.id) else deployer.deploy(svc.id)
            if (next == null) {
                deployer.streamRollback(id, emitter)
            } else {
                version.writeText(next)
                deployer.streamDeployment(id, emitter)
            }
            assertTrue(done.await(45, TimeUnit.SECONDS))
            assertEquals(status, history.findById(id)!!.status)
        }

        fun bytes(file: File) = (if (npm) file.resolve("app.js") else file).readBytes()
        try {
            manager.start(svc.id)
            running("A")
            val a = bytes(files.live!!)
            release("B", DeploymentStatus.SUCCESS)
            running("B")
            val b = bytes(files.live)
            for (next in listOf("B", "fail", "bad")) {
                release(next, if (next == "B") DeploymentStatus.SUCCESS else DeploymentStatus.FAILED)
                running("B")
                assertArrayEquals(a, bytes(files.previous))
                assertArrayEquals(b, bytes(files.live))
            }
            val jdbc = JdbcTemplate(source)
            jdbc.execute(
                """CREATE TRIGGER reject_success BEFORE UPDATE ON deployment_history
                WHEN NEW.status='SUCCESS' BEGIN SELECT RAISE(FAIL, 'fixture failure'); END""",
            )
            release("C", DeploymentStatus.FAILED)
            running("B")
            assertArrayEquals(a, bytes(files.previous))
            assertArrayEquals(b, bytes(files.live))
            jdbc.execute("DROP TRIGGER reject_success")
            release("C", DeploymentStatus.SUCCESS)
            running("C")
            assertArrayEquals(b, bytes(files.previous))
            release(null, DeploymentStatus.ROLLED_BACK)
            running("B")
        } finally {
            manager.stop(svc.id)
        }
    }
}

package com.minico.service

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.minico.domain.BuildTool
import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder

/** A complete minico as a throwaway launchd job, killed while it manages services, see [LaunchdFixture]. */
class MinicoRestartTest {
    private val fixture = LaunchdFixture()
    private val launchctl = SystemLaunchctl()
    private val json = jacksonObjectMapper()
    private val client = HttpClient.newHttpClient()
    private val port = ServerSocket(0).use { it.localPort }
    private val label = fixture.prefix + "manager"
    private var cookie = ""
    private var csrf = ""

    @AfterEach
    fun tearDown() = fixture.close()

    private fun send(
        method: String,
        path: String,
        body: String = "",
    ): Pair<Int, JsonNode> {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://127.0.0.1:$port$path"))
                .header("Content-Type", "application/json")
                .header(
                    "X-CSRF-TOKEN",
                    csrf,
                ).header("Cookie", cookie)
                .method(method, HttpRequest.BodyPublishers.ofString(body))
                .build()
        val response = client.send(request, BodyHandlers.ofString())
        response.headers().firstValue("Set-Cookie").ifPresent { cookie = it.substringBefore(';') }
        return response.statusCode() to json.readTree(response.body().ifBlank { "null" })
    }

    private fun ok(
        method: String,
        path: String,
        body: String = "",
    ): JsonNode {
        val (code, result) = send(method, path, body)
        assertTrue(code in 200..299, "$method $path $code $result")
        return result
    }

    private fun login() {
        assertTrue(
            waitUntil(60_000) { runCatching { send("GET", "/api/auth/session").first == 200 }.getOrDefault(false) },
        )
        csrf = ok("GET", "/api/auth/session")["csrfToken"].asText()
        csrf = ok("POST", "/api/auth/login", """{"password":"throwaway password"}""")["csrfToken"].asText()
    }

    private fun private(
        name: String,
        text: String,
    ) = fixture.root.resolve(name).apply {
        writeText(text)
        Files.setPosixFilePermissions(toPath(), PosixFilePermissions.fromString("rw-------"))
    }

    private fun startMinico() {
        val root = fixture.root
        val options =
            mapOf(
                "server.port" to port,
                "minico.data-dir" to root.resolve("data"),
                "minico.log-dir" to root.resolve("logs"),
                "minico.releases-dir" to root.resolve("releases"),
                "minico.launchd.label-prefix" to fixture.prefix,
                "minico.launchd.agents-dir" to root.resolve("agents"),
                "minico.launchd.restart-throttle" to "1s",
                "minico.auth.password-file" to
                    private("password", BCryptPasswordEncoder(10).encode("throwaway password")),
                "minico.deployment.health-timeout" to "20s",
                "minico.auth.bot-token-file" to root.resolve("no-token"),
                "minico.slack.enabled" to false,
                "minico.email.enabled" to false,
            )
        val args =
            listOf(
                System.getProperty("java.home") + "/bin/java",
                "-cp",
                System.getProperty("java.class.path"),
                "com.minico.MinicoApplicationKt",
            ) + options.map { "--${it.key}=${it.value}" }
        val plist =
            File(root, "manager.plist").apply {
                writeText(
                    """<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict>
            <key>Label</key><string>$label</string><key>RunAtLoad</key><true/><key>KeepAlive</key><true/><key>ThrottleInterval</key><integer>1</integer>
            <key>WorkingDirectory</key><string>$root</string><key>StandardOutPath</key><string>$root/manager.log</string>
            <key>EnvironmentVariables</key><dict><key>PATH</key><string>${System.getenv("PATH")}</string></dict>
            <key>ProgramArguments</key><array>${args.joinToString(
                        "",
                    ) { "<string>$it</string>" }}</array></dict></plist>""",
                )
            }
        launchctl.bootstrap(plist)
        login()
    }

    private fun killMinico(during: () -> Unit = {}) {
        val pid = launchctl.find(label)!!.pid!!
        assertTrue(ProcessHandle.of(pid).get().destroyForcibly())
        during()
        assertTrue(waitUntil(20_000) { launchctl.find(label)?.pid.let { it != null && it != pid } })
        login()
    }

    @Test
    fun servicesSurviveAndInterruptedSwitchesFinish() {
        startMinico()
        val apps =
            listOf(
                fixture.App(BuildTool.GRADLE, "java"),
                fixture.App(BuildTool.NPM, "node"),
                fixture.App(BuildTool.NPM, "old"),
            )
        val ids = apps.map { ok("POST", "/api/services", json.writeValueAsString(it.service()))["id"].asLong() }

        fun service(i: Int) = ok("GET", "/api/services/${ids[i]}")

        fun awaitRunning(
            i: Int,
            manager: String,
        ): Long {
            // With the old method, the stored PID is that of the dead process until auto-start replaces it.
            assertTrue(
                waitUntil(60_000) {
                    service(i).let {
                        it["switchingTo"].isNull &&
                            it["processManager"].asText() == manager &&
                            it["pid"].isNumber &&
                            apps[i].copies() == listOf(it["pid"].asLong())
                    }
                },
                "${service(i)}",
            )
            val pid = service(i)["pid"].asLong()
            apps[i].awaitVersion("A", pid)
            assertEquals(listOf(pid), apps[i].copies())
            return pid
        }
        for (id in ids) ok("POST", "/api/services/$id/start")
        assertEquals(listOf("NOHUP", "NOHUP", "NOHUP"), ids.indices.map { service(it)["processManager"].asText() })
        for (id in ids.take(2)) ok("POST", "/api/services/$id/process-manager?target=LAUNCHD")
        val java = awaitRunning(0, "LAUNCHD")
        val node = awaitRunning(1, "LAUNCHD")
        val old = awaitRunning(2, "NOHUP")

        // minico dies: the separate services do not notice, the one on the old method dies with it.
        killMinico { assertTrue(waitUntil(5_000) { apps[2].copies().isEmpty() }) }
        assertNotEquals(old, awaitRunning(2, "NOHUP"))
        assertEquals(java, awaitRunning(0, "LAUNCHD"))
        assertEquals(node, awaitRunning(1, "LAUNCHD"))

        // Stopped by the owner: an ordinary restart does not revive it, whatever the method.
        ok("POST", "/api/services/${ids[0]}/stop")
        ok("POST", "/api/services/${ids[2]}/stop")
        val before = launchctl.find(label)!!.pid
        ok("POST", "/api/system/restart")
        assertTrue(waitUntil(20_000) { launchctl.find(label)?.pid.let { it != null && it != before } })
        login()
        assertEquals(node, awaitRunning(1, "LAUNCHD"))
        assertFalse(waitUntil(5_000) { apps[0].copies().isNotEmpty() || apps[2].copies().isNotEmpty() })
        for (i in listOf(0, 2)) assertEquals("STOPPED", service(i)["status"].asText())

        // Killed during the health check of a switch, in both directions. The restarted minico finishes it.
        ok("POST", "/api/services/${ids[2]}/start")
        for ((i, target) in listOf(2 to "LAUNCHD", 1 to "NOHUP")) {
            apps[i].mode.writeText("sick")
            val request =
                CompletableFuture.supplyAsync {
                    runCatching { send("POST", "/api/services/${ids[i]}/process-manager?target=$target") }
                }
            assertTrue(
                waitUntil(30_000) {
                    apps[i].response() == null &&
                        apps[i].copies().size == 1 &&
                        service(i)["switchingTo"].asText() == target &&
                        apps[i]
                            .work
                            .resolve("starts")
                            .readLines()
                            .last()
                            .toLong() == apps[i].copies().single()
                },
            )
            killMinico { apps[i].mode.writeText("ok") }
            request.get()
            awaitRunning(i, target)
        }
        assertEquals(setOf(label, fixture.prefix + "old"), fixture.labels().toSet())
    }

    /** Killed while a release checks the new version, and while one builds. Both run methods. */
    @Test
    fun interruptedReleasesAreRestored() {
        startMinico()
        val apps = listOf(fixture.App(BuildTool.GRADLE, "java"), fixture.App(BuildTool.NPM, "node"))
        val ids = apps.map { ok("POST", "/api/services", json.writeValueAsString(it.service()))["id"].asLong() }
        for (id in ids) ok("POST", "/api/services/$id/start")
        ok("POST", "/api/services/${ids[1]}/process-manager?target=LAUNCHD")

        fun deploy(
            i: Int,
            version: String,
        ): Long {
            apps[i].version(version)
            val release = ok("POST", "/api/deployments/${ids[i]}/trigger")["deploymentId"].asLong()
            val request =
                HttpRequest
                    .newBuilder(
                        URI.create("http://127.0.0.1:$port/api/deployments/${ids[i]}/stream/$release?_csrf=$csrf"),
                    ).header("Cookie", cookie)
                    .build()
            client.sendAsync(request, BodyHandlers.discarding())
            return release
        }

        fun result(
            i: Int,
            release: Long,
        ): JsonNode {
            fun row() = ok("GET", "/api/deployments/${ids[i]}/history").single { it["id"].asLong() == release }
            assertTrue(waitUntil(60_000, every = 500) { row()["status"].asText() != "RUNNING" }, "${row()}")
            return row()
        }

        fun pid(i: Int) = ok("GET", "/api/services/${ids[i]}")["pid"].asLong()

        val sick = apps.indices.map { i -> deploy(i, "sick") }
        assertTrue(
            waitUntil(60_000) {
                apps.all { app ->
                    app.work.resolve("starts").readLines().last().toLong().let {
                        listOf(it) ==
                            app.copies()
                    } &&
                        app.response() == null &&
                        fixture.root
                            .resolve("logs/${app.name}/${app.name}.log")
                            .readText()
                            .trim()
                            .endsWith("started sick")
                }
            },
        )
        killMinico()
        for (i in apps.indices) {
            val row = result(i, sick[i])
            assertEquals("FAILED" to "RESTORED", row["status"].asText() to row["stage"].asText(), "$row")
            assertTrue("minico가 종료되었습니다" in row["errorMessage"].asText())
            apps[i].awaitVersion("A", pid(i))
            assertEquals(listOf(pid(i)), apps[i].copies())
        }

        // Killed during a build, the separate service does not notice.
        val before = pid(1)
        val gate = apps[1].work.resolve("gate").apply { createNewFile() }
        val building = deploy(1, "B")
        assertTrue(waitUntil(30_000) { apps[1].work.resolve("waiting").exists() })
        killMinico()
        assertEquals("KEPT", result(1, building)["stage"].asText())
        assertEquals(before, pid(1))
        gate.delete()

        // Nothing is left that blocks the next release.
        for (i in apps.indices) {
            assertEquals("SUCCESS", result(i, deploy(i, "B"))["status"].asText())
            apps[i].awaitVersion("B", pid(i))
        }
    }
}

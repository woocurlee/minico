package com.minico.security

import com.fasterxml.jackson.databind.ObjectMapper
import com.minico.config.MinicoProperties
import com.minico.service.HealthCheckService
import com.minico.service.ServiceManagementService
import java.io.File
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodyHandlers
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.time.Clock
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.web.servlet.mvc.method.RequestMappingInfoHandlerMapping

/** Runs the real server on a random port with temporary data and throwaway credentials. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AccessTest {
    @LocalServerPort var port = 0

    @Autowired lateinit var context: ApplicationContext

    @Autowired lateinit var props: MinicoProperties

    @Autowired lateinit var ownerAuth: OwnerAuth

    @Autowired lateinit var jdbc: JdbcTemplate

    @Autowired lateinit var json: ObjectMapper

    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    private val bot = arrayOf("Authorization", "Bearer $TOKEN")

    /** A browser: keeps the cookie and the CSRF token. */
    private inner class Browser {
        var cookie: String? = null
        var csrf = ""

        fun <T> send(
            method: String,
            path: String,
            handler: HttpResponse.BodyHandler<T>,
            vararg headers: String,
            body: String = "",
        ): HttpResponse<T> {
            val request =
                HttpRequest
                    .newBuilder(URI.create("http://127.0.0.1:$port$path"))
                    .timeout(Duration.ofSeconds(20))
                    .method(method, HttpRequest.BodyPublishers.ofString(body))
                    .header("Content-Type", "application/json")
            cookie?.let { request.header("Cookie", it) }
            if (headers.isNotEmpty()) request.headers(*headers)
            return client.send(request.build(), handler).also { response ->
                response.headers().firstValue("Set-Cookie").ifPresent { cookie = it.substringBefore(';') }
            }
        }

        fun send(
            method: String,
            path: String,
            vararg headers: String,
            body: String = "",
        ) = send(method, path, BodyHandlers.ofString(), *headers, body = body)

        fun get(path: String) = send("GET", path).statusCode()

        fun post(
            path: String,
            body: String = "",
        ) = send("POST", path, "X-CSRF-TOKEN", csrf, body = body)

        fun stream(path: String): HttpResponse<InputStream> = send("GET", path, BodyHandlers.ofInputStream())

        fun loadSession(): Boolean {
            val body = json.readTree(send("GET", "/api/auth/session").body())
            csrf = body["csrfToken"].asText()
            return body["authenticated"].asBoolean()
        }

        fun login(password: String = PASSWORD): HttpResponse<String> {
            loadSession()
            val response = post("/api/auth/login", """{"password":"$password"}""")
            if (response.statusCode() == 200) csrf = json.readTree(response.body())["csrfToken"].asText()
            return response
        }
    }

    private fun loggedIn() = Browser().apply { assertEquals(200, login().statusCode()) }

    @BeforeEach
    fun reset() {
        write(passwordFile, HASH)
        write(tokenFile, TOKEN)
        // Moves past any lock left by another test.
        ownerAuth.clock = Clock.offset(Clock.systemUTC(), Duration.ofMillis(0))
        jdbc.update("DELETE FROM deployment_history")
        jdbc.update("DELETE FROM managed_services")
        for (id in 1..2) {
            jdbc.update(
                """INSERT INTO managed_services(id,name,display_name,working_dir,start_command,enabled)
            VALUES(?,?,'Demo',?,'true',0)""",
                id,
                "demo$id",
                dir.resolve("missing").path,
            )
        }
        dir.resolve("logs/demo1").mkdirs()
        dir.resolve("logs/demo1/demo1.log").writeText("first line\n")
    }

    @AfterEach
    fun restore() {
        props.auth.sessionMax = Duration.ofHours(24)
        props.auth.sessionIdle = Duration.ofHours(2)
        // A successful login clears the failure counter.
        ownerAuth.clock = Clock.offset(Clock.systemUTC(), Duration.ofHours(1))
        write(passwordFile, HASH)
        Browser().login()
    }

    /** Every controller and actuator mapping, so new endpoints are covered without editing the test. */
    private fun endpoints(): List<Pair<String, String>> =
        context
            .getBeansOfType(RequestMappingInfoHandlerMapping::class.java)
            .values
            .flatMap { it.handlerMethods.keys }
            .flatMap { info ->
                val methods =
                    info.methodsCondition.methods
                        .map { it.name }
                        .ifEmpty { listOf("GET", "POST") }
                info.patternValues.flatMap { path ->
                    methods.map {
                        it to
                            path.replace("/**", "/x").replace(Regex("\\{[^}]+}"), "1")
                    }
                }
            }.distinct()
            .filterNot { (method, path) -> "$method $path" in setOf("GET /api/auth/session", "POST /api/auth/login") }

    @Test
    fun everyEndpointNeedsALogin() {
        val all = endpoints()
        val paths = all.map { it.second }
        for (expected in listOf(
            "/api/services/1/stop",
            "/api/deployments/1/rollback",
            "/api/logs/1/tail",
            "/api/system/redeploy",
            "/api/system/backups",
            "/api/metrics/ingest",
            "/actuator/health",
            "/actuator",
            "/error",
        )) {
            assertTrue(expected in paths, "$expected missing in $paths")
        }
        val anonymous = Browser().apply { loadSession() }
        for ((method, path) in all) {
            assertEquals(401, Browser().send(method, path).statusCode(), "$method $path")
            assertEquals(
                401,
                anonymous.send(method, "$path?_csrf=${anonymous.csrf}").statusCode(),
                "$method $path with CSRF token",
            )
            assertEquals(
                401,
                Browser().send(method, path, "Authorization", "Bearer wrong").statusCode(),
                "$method $path bad token",
            )
        }
        for (path in listOf(
            "/app/App.js",
            "/unknown",
            "/favicon.svg",
            "/api/unknown",
            "/assets/../app/App.js",
            "//app/App.js",
            "/assets/..%2fapp/App.js",
            "/assets/%2e%2e/app/App.js",
            "/index.html;/../app/App.js",
        )) {
            val response = Browser().send("GET", path)
            assertTrue(response.statusCode() in setOf(400, 401), "$path ${response.statusCode()}")
            assertFalse("private" in response.body())
        }
    }

    @Test
    fun loginPageIsPublicAndCarriesSecurityHeaders() {
        for (path in listOf("/", "/dashboard", "/logs", "/index.html")) {
            val response = Browser().send("GET", path)
            assertEquals(200, response.statusCode(), path)
            assertTrue("login page" in response.body(), path)
            assertTrue("frame-ancestors 'none'" in response.headers().firstValue("Content-Security-Policy").get())
        }
        assertEquals(200, Browser().get("/assets/entry.js"))
    }

    @Test
    fun ownerReachesEveryGroup() {
        val browser = loggedIn()
        for (path in listOf(
            "/api/services",
            "/api/services/1",
            "/api/services/monitoring",
            "/api/deployments/1/history",
            "/api/logs/demo1",
            "/api/logs/demo1/files",
            "/api/metrics/demo1",
            "/api/system/stats",
            "/api/system/version",
            "/api/system/backups",
            "/actuator/health",
            "/actuator/metrics",
            "/app/App.js",
        )) {
            assertEquals(200, browser.get(path), path)
        }
        assertEquals(200, browser.post("/api/metrics/ingest?service=x&status=200&latency=1").statusCode())
        assertEquals(200, browser.post("/api/services/1/stop").statusCode())
    }

    @Test
    fun logPathsStayInsideTheLogDirectory() {
        val browser = loggedIn()
        assertEquals(400, browser.get("/api/logs/demo1?file=../../password"))
        assertEquals(400, browser.get("/api/logs/demo1?file=.."))
        assertEquals(200, browser.get("/api/logs/demo1?file=demo1.log"))
    }

    @Test
    fun loginRotatesTheSessionAndSetsASafeCookie() {
        val browser = Browser().apply { loadSession() }
        val before = browser.cookie
        val setCookie =
            browser
                .login()
                .headers()
                .firstValue("Set-Cookie")
                .get()
        assertTrue(setCookie.startsWith("MINICO_SESSION="))
        assertTrue("HttpOnly" in setCookie && "SameSite=Strict" in setCookie)
        // Deliberate: minico is used over plain HTTP, see application.yml.
        assertFalse("Secure" in setCookie)
        assertNotEquals(before, browser.cookie)
        assertEquals(200, browser.get("/api/services"))
        assertEquals(401, Browser().apply { cookie = before }.get("/api/services"))
    }

    @Test
    fun stateChangesNeedTheCsrfToken() {
        val browser = loggedIn()
        assertEquals(403, browser.send("POST", "/api/services/1/stop").statusCode())
        assertEquals(403, browser.send("POST", "/api/services/1/stop", "X-CSRF-TOKEN", "wrong").statusCode())
        assertEquals(403, browser.send("POST", "/api/auth/logout").statusCode())
        assertEquals(403, browser.send("DELETE", "/api/services/1").statusCode())
        // These GETs start a release.
        for (path in listOf(
            "/api/deployments/1/stream/1",
            "/api/deployments/1/rollout-stream/1",
            "/api/deployments/1/rollback-stream/1",
            "/api/system/redeploy/x/stream",
        )) {
            assertEquals(403, browser.get(path), path)
        }
        assertEquals(403, Browser().send("POST", "/api/auth/login", body = """{"password":"$PASSWORD"}""").statusCode())
        assertEquals(200, browser.get("/api/services"))
    }

    @Test
    fun logoutEndsTheSessionAndItsLogStream() {
        val browser = loggedIn()
        val tail = browser.stream("/api/logs/demo1/tail")
        assertEquals(200, tail.statusCode())
        val content = CompletableFuture.supplyAsync { tail.body().bufferedReader().readText() }
        val old = browser.cookie
        assertEquals(204, browser.post("/api/auth/logout").statusCode())
        assertEquals(401, Browser().apply { cookie = old }.get("/api/services"))
        assertTrue("first line" in content.get(10, TimeUnit.SECONDS))
    }

    @Test
    fun absoluteLimitEndsTheSessionAndItsLogStream() {
        val browser = loggedIn()
        val tail = browser.stream("/api/logs/demo1/tail")
        val content = CompletableFuture.supplyAsync { tail.body().bufferedReader().readText() }
        props.auth.sessionMax = Duration.ZERO
        assertEquals(401, browser.get("/api/services"))
        assertEquals(401, browser.post("/api/services/1/stop").statusCode())
        assertFalse(browser.loadSession())
        content.get(10, TimeUnit.SECONDS)
    }

    @Test
    fun idleLimitEndsTheSession() {
        props.auth.sessionIdle = Duration.ofSeconds(1)
        val browser = loggedIn()
        assertEquals(200, browser.get("/api/services"))
        Thread.sleep(1500)
        assertEquals(401, browser.get("/api/services"))
    }

    @Test
    fun repeatedFailuresLockTheSource() {
        repeat(OwnerAuth.MAX_FAILURES) { attempt ->
            val browser = Browser().apply { loadSession() }
            // A forged header must not open a fresh counter.
            assertEquals(
                401,
                browser
                    .send(
                        "POST",
                        "/api/auth/login",
                        "X-CSRF-TOKEN",
                        browser.csrf,
                        "X-Forwarded-For",
                        "100.64.0.$attempt",
                        body = """{"password":"wrong"}""",
                    ).statusCode(),
            )
        }
        val locked = Browser().login()
        assertEquals(429, locked.statusCode())
        assertEquals("900", locked.headers().firstValue("Retry-After").get())
        ownerAuth.clock = Clock.offset(Clock.systemUTC(), OwnerAuth.LOCK_TIME + Duration.ofSeconds(5))
        assertEquals(200, Browser().login().statusCode())
    }

    @Test
    fun malformedLoginIsRejected() {
        val browser = Browser().apply { loadSession() }
        for (body in listOf("", "secret", "{}", """{"password":null}""")) {
            assertEquals(400, browser.post("/api/auth/login", body).statusCode(), body)
        }
        assertEquals(401, browser.login("x".repeat(73)).statusCode())
    }

    @Test
    fun botTokenReachesOnlyItsThreeCalls() {
        assertEquals(200, Browser().send("GET", "/api/services", *bot).statusCode())
        val trigger = Browser().send("POST", "/api/deployments/1/trigger", *bot)
        assertEquals(200, trigger.statusCode())
        val id = json.readTree(trigger.body())["deploymentId"].asLong()
        // The working directory does not exist, so the deployment fails before it touches anything.
        val stream = Browser().send("GET", "/api/deployments/1/stream/$id", *bot)
        assertEquals(200, stream.statusCode())
        assertTrue("event:step" in stream.body(), stream.body())

        val allowed = setOf("GET /api/services", "POST /api/deployments/1/trigger", "GET /api/deployments/1/stream/1")
        for ((method, path) in endpoints()) {
            if ("$method $path" !in allowed) {
                assertEquals(403, Browser().send(method, path, *bot).statusCode(), "$method $path")
            }
        }
        for ((method, path) in listOf(
            "POST" to "/api/deployments/2/trigger",
            "GET" to "/api/deployments/2/stream/1",
            "POST" to "/api/services",
        )) {
            assertEquals(403, Browser().send(method, path, *bot).statusCode(), "$method $path")
        }
    }

    @Test
    fun streamMustBelongToTheServiceInThePath() {
        val browser = loggedIn()
        val id = json.readTree(browser.post("/api/deployments/2/trigger").body())["deploymentId"].asLong()
        assertEquals(404, Browser().send("GET", "/api/deployments/1/stream/$id", *bot).statusCode())
        assertEquals(404, browser.get("/api/deployments/1/rollback-stream/$id?_csrf=${browser.csrf}"))
    }

    @Test
    fun botTokenWorksOnLoopbackOnly() {
        fun isBot(
            remote: String,
            local: String,
            header: String = "Bearer $TOKEN",
        ) = ownerAuth.isBot(
            MockHttpServletRequest().apply {
                remoteAddr = remote
                localAddr = local
            },
            header,
        )
        assertTrue(isBot("127.0.0.1", "127.0.0.1"))
        assertTrue(isBot("0:0:0:0:0:0:0:1", "0:0:0:0:0:0:0:1"))
        assertFalse(isBot("100.64.0.9", "100.80.30.30"))
        assertFalse(isBot("fd7a:115c:a1e0::1", "fd7a:115c:a1e0::2"))
        assertFalse(isBot("127.0.0.1", "127.0.0.1", "Bearer ${TOKEN}x"))
        assertFalse(isBot("127.0.0.1", "127.0.0.1", "Bearer "))
        assertFalse(isBot("127.0.0.1", "127.0.0.1", "Basic $TOKEN"))
    }

    @Test
    fun badAuthorizationHeaderDoesNotFallBackToTheCookie() =
        assertEquals(401, loggedIn().send("GET", "/api/services", "Authorization", "Bearer wrong").statusCode())

    @ParameterizedTest
    @ValueSource(
        strings = ["missing", "empty", "malformed", "group-readable", "world-readable", "symlink", "directory"],
    )
    fun unusableFilesFailClosed(state: String) {
        val browser = loggedIn()
        for ((file, good) in listOf(passwordFile to HASH, tokenFile to TOKEN)) {
            file.delete()
            when (state) {
                "empty" -> write(file, "")
                "malformed" -> write(file, good.take(20))
                "group-readable" -> write(file, good, "rw-r-----")
                "world-readable" -> write(file, good, "rw----r--")
                "symlink" -> {
                    val target = dir.resolve("target").also { write(it, good) }
                    Files.createSymbolicLink(file.toPath(), target.toPath())
                }
                "directory" -> file.mkdir()
            }
        }
        try {
            assertEquals(503, Browser().login().statusCode())
            assertEquals(503, Browser().login("").statusCode())
            assertEquals(401, browser.get("/api/services"))
            assertEquals(401, Browser().send("GET", "/api/services", *bot).statusCode())
            assertEquals(401, Browser().send("GET", "/api/services", "Authorization", "Bearer ").statusCode())
            assertEquals(200, Browser().get("/"))
        } finally {
            passwordFile.delete()
            tokenFile.delete()
        }
    }

    @Test
    fun monitoringAndAutoStartRunWithoutCredentials() {
        passwordFile.delete()
        tokenFile.delete()
        val services = context.getBean(ServiceManagementService::class.java)
        jdbc.update(
            "UPDATE managed_services SET enabled=1, working_dir=?, start_command='sleep 60' WHERE id=1",
            dir.path,
        )
        services.startEnabledServices()
        try {
            assertTrue(services.isProcessAlive(1))
            val monitor = context.getBean(HealthCheckService::class.java)
            monitor.checkAll()
            assertEquals("UP", monitor.results().single { it.serviceId == 1L }.state)
        } finally {
            services.stop(1)
        }
    }

    @Test
    fun newPasswordSignsOutExistingSessions() {
        val browser = loggedIn()
        write(passwordFile, BCryptPasswordEncoder(10).encode("another password"))
        assertEquals(401, browser.get("/api/services"))
        assertEquals(200, Browser().login("another password").statusCode())
    }

    @Test
    fun setupScriptWritesUsableFilesWithoutShowingSecrets() {
        assumeTrue(File("/usr/sbin/htpasswd").canExecute())

        fun run(
            command: String,
            input: String,
        ): Pair<Int, String> {
            val process =
                ProcessBuilder("scripts/minico-auth.sh", command)
                    .redirectErrorStream(true)
                    .apply {
                        environment() +=
                            mapOf(
                                "MINICO_AUTH_PASSWORDFILE" to passwordFile.path,
                                "MINICO_AUTH_BOTTOKENFILE" to tokenFile.path,
                            )
                    }.start()
            process.outputStream.use { it.write(input.toByteArray()) }
            val output = process.inputStream.bufferedReader().readText()
            return process.waitFor() to output
        }
        val password = "긴 비밀번호 \\\$x'"
        assertEquals(1, run("password", "short\nshort\n").first)
        assertEquals(1, run("password", "$password\ndifferent one\n").first)
        assertEquals(1, run("password", "${"가".repeat(25)}\n${"가".repeat(25)}\n").first)
        assertEquals(HASH, passwordFile.readText())

        val (exit, output) = run("password", "$password\n$password\n")
        assertEquals(0, exit, output)
        assertFalse(password in output || "\$2y\$" in output)
        assertEquals(0, run("bot-token", "").first)
        for (file in listOf(passwordFile, tokenFile)) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file.toPath())))
        }
        assertEquals(200, Browser().login(json.writeValueAsString(password).drop(1).dropLast(1)).statusCode())
        assertEquals(
            200,
            Browser()
                .send(
                    "GET",
                    "/api/services",
                    "Authorization",
                    "Bearer ${tokenFile.readText().trim()}",
                ).statusCode(),
        )
    }

    @Test
    fun otherInterfacesGetNoByte() {
        val own =
            NetworkInterface
                .networkInterfaces()
                .toList()
                .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
                .flatMap { it.inetAddresses.toList() }
                .filterIsInstance<Inet4Address>()
        assumeTrue(own.isNotEmpty())
        for (address in own) assertEquals(-1, firstByte(address), address.hostAddress)
        // Refused connections must not use up the connection limit, which is 50 here.
        repeat(60) { assertEquals(-1, firstByte(own.first())) }
        assertNotEquals(-1, firstByte(InetAddress.getByName("127.0.0.1")))
        assertNotEquals(-1, firstByte(InetAddress.getByName("::1")))
    }

    private fun firstByte(address: InetAddress): Int =
        Socket().use { socket ->
            socket.connect(InetSocketAddress(address, port), 2000)
            socket.soTimeout = 5000
            try {
                socket.getOutputStream().write(
                    (
                        "GET / HTTP/1.1\r\nHost: localhost\r\nX-Forwarded-For: 127.0.0.1\r\n" +
                            "X-Real-IP: 127.0.0.1\r\nForwarded: for=127.0.0.1\r\n\r\n"
                    ).toByteArray(),
                )
                socket.getInputStream().read()
            } catch (_: java.net.SocketException) {
                -1 // reset
            }
        }

    companion object {
        private const val PASSWORD = "throwaway password"
        private val HASH = BCryptPasswordEncoder(10).encode(PASSWORD)
        private val TOKEN = "t".repeat(64)
        private val dir =
            Files.createTempDirectory("minico-access").toFile().also {
                Runtime.getRuntime().addShutdownHook(Thread { it.deleteRecursively() })
            }
        private val passwordFile = dir.resolve("password")
        private val tokenFile = dir.resolve("token")

        private fun write(
            file: File,
            content: String,
            mode: String = "rw-------",
        ) {
            file.delete()
            file.writeText(content)
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(mode))
        }

        @JvmStatic
        @DynamicPropertySource
        fun properties(registry: DynamicPropertyRegistry) {
            registry.add("minico.data-dir") { dir.resolve("data").path }
            registry.add("minico.log-dir") { dir.resolve("logs").path }
            registry.add("minico.releases-dir") { dir.resolve("releases").path }
            registry.add("server.tomcat.max-connections") { "50" }
            registry.add("minico.auth.password-file") { passwordFile.path }
            registry.add("minico.auth.bot-token-file") { tokenFile.path }
        }
    }
}

package com.minico.service

import com.minico.config.MinicoProperties
import com.minico.domain.BuildTool
import com.minico.domain.ManagedService
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.time.Duration
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * Real launchd jobs under a unique label prefix, with all files in a temporary directory. [close] unloads
 * every job with that prefix, ends every process that carries the token, and fails if anything is left.
 */
class LaunchdFixture : AutoCloseable {
    val token = "mnco8test" + UUID.randomUUID().toString().take(8)
    val prefix = "$token."
    val root: File = Files.createTempDirectory(token).toFile().canonicalFile
    private val cleanup = Thread { runCatching { clean() } }

    init {
        assumeTrue(File("/bin/launchctl").canExecute() && command("/bin/launchctl", "print", "gui/${uid()}").first == 0)
        Runtime.getRuntime().addShutdownHook(cleanup)
    }

    fun props() =
        MinicoProperties().apply {
            dataDir = root.resolve("data").path
            logDir = root.resolve("logs").path
            releasesDir = root.resolve("releases").path
            launchd.labelPrefix = prefix
            launchd.agentsDir = root.resolve("agents").path
            launchd.restartThrottle = Duration.ofSeconds(1)
            launchd.exitTimeout = Duration.ofSeconds(10)
            launchd.switchTimeout = Duration.ofSeconds(20)
            deployment.healthTimeout = Duration.ofSeconds(20)
            deployment.minUptime = Duration.ofSeconds(1)
        }

    /**
     * A small HTTP server in Java or Node whose behaviour comes from files: `version` (built in), `mode`
     * ("crash" exits at once, "sick" fails the health check, "sick:B" only in version B) and the env file.
     * Versions: "bad" exits at once, "dies" after 3 seconds without listening, "slow" listens after 3 seconds,
     * "sick" fails the health check, "fail" does not build. It records its environment.
     */
    inner class App(
        val tool: BuildTool,
        val name: String = "fixture",
    ) {
        val work = root.resolve("work $name").apply { mkdir() }
        val port = ServerSocket(0).use { it.localPort }
        val mode = work.resolve("mode").apply { writeText("ok") }
        val env =
            work.resolve("app.env").apply {
                writeText(
                    "APP_PORT=$port\n# FX_NO=1\nFX_SPACES=\"two  words \"\nFX_QUOTE=it's \"fine\"\nFX_SPECIAL=\$HOME `id` \$(id) & <x> | ; * \\ ! %s 한글\nfx.dotted.name='dotted secret'\nFX_EMPTY=\n",
                )
            }
        private val jar = work.resolve("build/libs/app.jar")
        val npm = tool == BuildTool.NPM

        init {
            if (npm) {
                work
                    .resolve(
                        "package.json",
                    ).writeText("""{"name":"fixture","version":"1.0.0","scripts":{"build":"sh build.sh"}}""")
                work.resolve("app.js").writeText(
                    """
                    const fs = require('fs'), v = fs.readFileSync(__dirname + '/BUILD_ID', 'utf8'), mode = () => fs.readFileSync('mode', 'utf8')
                    if (v === 'bad' || mode() === 'crash') process.exit(3)
                    fs.writeFileSync('env.out', Object.keys(process.env).filter(k => /^fx/i.test(k)).sort().map(k => k + '=' + process.env[k] + '\n').join(''))
                    fs.appendFileSync('starts', process.pid + '\n')
                    console.log('started ' + v)
                    if (v === 'dies') setTimeout(() => process.exit(3), 3000)
                    else setTimeout(() => require('http').createServer((q, r) => { r.statusCode = v === 'sick' || ['sick', 'sick:' + v].includes(mode()) ? 503 : 200; r.end(JSON.stringify({status: 'UP', version: v, pid: process.pid})) })
                        .listen(+process.env.APP_PORT, '127.0.0.1'), v === 'slow' ? 3000 : 0)
                    process.on('SIGTERM', () => setTimeout(() => { fs.appendFileSync('graceful', process.pid + '\n'); process.exit(0) }, 300))
                    """.trimIndent(),
                )
                work.resolve("build.sh").writeText(
                    """
                    while [ -f gate ]; do touch waiting; sleep 0.1; done
                    mkdir -p .next && cp app.js .next/app.js && cp version .next/BUILD_ID
                    test "${'$'}(cat version)" != fail
                    """.trimIndent(),
                )
            } else {
                work.resolve("Main.java").writeText(
                    """
                    import java.nio.file.*;
                    import com.sun.net.httpserver.*;
                    public class Main {
                        static String mode() throws Exception { return Files.readString(Path.of("mode")); }
                        static void append(String f) throws Exception { Files.writeString(Path.of(f), ProcessHandle.current().pid() + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND); }
                        public static void main(String[] args) throws Exception {
                            String v = new String(Main.class.getResourceAsStream("/version").readAllBytes());
                            if (v.equals("bad") || mode().equals("crash")) System.exit(3);
                            StringBuilder env = new StringBuilder();
                            System.getenv().entrySet().stream().filter(e -> e.getKey().toLowerCase().startsWith("fx"))
                                .sorted(java.util.Map.Entry.comparingByKey()).forEach(e -> env.append(e.getKey() + "=" + e.getValue() + "\n"));
                            Files.write(Path.of("env.out"), env.toString().getBytes("UTF-8"));
                            append("starts");
                            System.out.println("started " + v);
                            if (v.equals("dies") || v.equals("slow")) Thread.sleep(3000);
                            if (v.equals("dies")) System.exit(3);
                            HttpServer s = HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", Integer.parseInt(System.getenv("APP_PORT"))), 0);
                            s.createContext("/", x -> {
                                try {
                                    byte[] b = ("{\"status\":\"UP\",\"version\":\"" + v + "\",\"pid\":" + ProcessHandle.current().pid() + "}").getBytes();
                                    x.sendResponseHeaders(v.equals("sick") || mode().equals("sick") || mode().equals("sick:" + v) ? 503 : 200, b.length);
                                    x.getResponseBody().write(b); x.close();
                                } catch (Exception e) { throw new RuntimeException(e); }
                            });
                            s.start();
                            Runtime.getRuntime().addShutdownHook(new Thread(() -> { try { Thread.sleep(300); append("graceful"); } catch (Exception e) { } }));
                        }
                    }
                    """.trimIndent(),
                )
                run("javac", "--release", "17", "Main.java")
                work.resolve("gradlew").apply {
                    writeText(
                        "#!/bin/sh\nset -e\nwhile [ -f gate ]; do touch waiting; sleep 0.1; done\n" +
                            "mkdir -p build/libs\n" +
                            "jar --create --date=2024-01-01T00:00:00Z --file=build/libs/app.jar " +
                            "--main-class=Main Main*.class version\n" +
                            "test \"\$(cat version)\" != fail\n",
                    )
                    setExecutable(true)
                }
            }
            version("A")
            run("git", "init", "-q", "-b", "main")
            run(
                "git",
                "-c",
                "user.name=Test",
                "-c",
                "user.email=test@example.org",
                "commit",
                "-q",
                "--allow-empty",
                "--no-gpg-sign",
                "-m",
                "fixture",
            )
            run("git", "remote", "add", "origin", ".")
            run("sh", if (npm) "build.sh" else "gradlew")
        }

        fun version(v: String) = work.resolve("version").writeText(v)

        private fun run(vararg args: String) =
            command(*args, dir = work).let { (exit, output) -> assertEquals(0, exit, output) }

        fun service() =
            ManagedService(
                name = name,
                displayName = "Fixture $name",
                workingDir = work.path,
                port = port,
                buildTool = tool,
                startCommand =
                    if (npm) "node .next/app.js $token-$name" else "java -Xmx64m -jar build/libs/app.jar $token-$name",
                jarPath = jar.path.takeIf { !npm },
                envFile = env.path,
                healthCheckUrl = "http://127.0.0.1:$port/health",
            )

        /** PIDs of all running copies, however they were started. */
        fun copies() = pids("$token-$name")

        fun response(): String? =
            runCatching {
                java.net
                    .URI("http://127.0.0.1:$port/")
                    .toURL()
                    .openConnection()
                    .apply {
                        connectTimeout = 500
                        readTimeout =
                            1000
                    }.getInputStream()
                    .bufferedReader()
                    .readText()
            }.getOrNull()

        fun awaitVersion(
            v: String,
            pid: Long,
        ) = assertTrue(
            waitUntil(15_000) {
                response()?.contains("\"version\":\"$v\",\"pid\":$pid}") ==
                    true
            },
            "expected $v with $pid, got ${response()}",
        )

        fun graceful() =
            work
                .resolve("graceful")
                .takeIf { it.exists() }
                ?.readLines()
                .orEmpty()
                .map { it.toLong() }
    }

    fun labels() =
        command("/bin/launchctl", "list")
            .second
            .lines()
            .map {
                it.substringAfterLast('\t')
            }.filter { it.startsWith(prefix) }

    private fun clean() {
        root.resolve("agents").deleteRecursively()
        labels().forEach { command("/bin/launchctl", "bootout", "gui/${uid()}/$it") }
        waitUntil(45_000) { labels().isEmpty() }
        pids(token).forEach { pid -> ProcessHandle.of(pid).ifPresent { it.destroyForcibly() } }
        waitUntil(5_000) { pids(token).isEmpty() }
        root.deleteRecursively()
    }

    override fun close() {
        clean()
        Runtime.getRuntime().removeShutdownHook(cleanup)
        assertEquals(emptyList<String>(), labels(), "launchd jobs left")
        assertEquals(emptyList<Long>(), pids(token), "processes left")
        assertFalse(root.exists(), "files left")
    }

    companion object {
        fun uid() = command("/usr/bin/id", "-u").second.trim()

        fun command(
            vararg args: String,
            dir: File? = null,
        ): Pair<Int, String> {
            val process = ProcessBuilder(*args).directory(dir).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            return process.waitFor() to output
        }

        private fun pids(text: String) =
            command("/usr/bin/pgrep", "-f", text).second.lines().mapNotNull {
                it.trim().toLongOrNull()
            }
    }
}

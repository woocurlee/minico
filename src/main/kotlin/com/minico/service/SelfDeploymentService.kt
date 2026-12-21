package com.minico.service

import com.minico.config.MinicoProperties
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.jar.JarFile
import kotlin.system.exitProcess
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

@Service
class SelfDeploymentService(
    private val props: MinicoProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val pendingDeployments = ConcurrentHashMap.newKeySet<String>()
    private val deploymentRunning = AtomicBoolean(false)

    @Synchronized
    fun prepare(): String {
        check(!deploymentRunning.get() && pendingDeployments.isEmpty()) {
            "A minico deployment is already in progress"
        }
        return UUID.randomUUID().toString().also { pendingDeployments.add(it) }
    }

    fun stream(
        deploymentId: String,
        emitter: SseEmitter,
    ) {
        if (!pendingDeployments.remove(deploymentId)) {
            emitter.completeWithError(NoSuchElementException("Deployment $deploymentId not found"))
            return
        }
        if (!deploymentRunning.compareAndSet(false, true)) {
            sendEvent(emitter, "failed", "A minico deployment is already in progress")
            emitter.complete()
            return
        }

        val executor = Executors.newSingleThreadExecutor()
        executor.execute {
            try {
                deploy(emitter)
            } catch (e: Exception) {
                log.error("Minico self-deployment failed", e)
                sendEvent(emitter, "failed", e.message ?: "Unknown deployment error")
                emitter.complete()
            } finally {
                deploymentRunning.set(false)
                executor.shutdown()
            }
        }
    }

    private fun deploy(emitter: SseEmitter) {
        val workingDir = File(props.selfDeployment.workingDir).canonicalFile
        require(File(workingDir, ".git").exists()) { "Not a Git repository: $workingDir" }
        require(File(workingDir, "frontend/package-lock.json").isFile) { "frontend/package-lock.json not found" }
        require(File(workingDir, "gradlew").isFile) { "gradlew not found" }

        val currentBranch = capture(listOf("git", "branch", "--show-current"), workingDir)
        require(currentBranch == props.selfDeployment.branch) {
            "Expected branch '${props.selfDeployment.branch}', but '$currentBranch' is checked out"
        }
        require(capture(listOf("git", "status", "--porcelain", "--untracked-files=no"), workingDir).isBlank()) {
            "Tracked files contain local changes; commit or discard them before redeploying"
        }

        val targetJar = resolveTargetJar()
        val releaseDir = File(props.releasesDir, "minico-self").canonicalFile.also { it.mkdirs() }
        val stagingDir =
            File(releaseDir, "staging").also {
                it.deleteRecursively()
                it.mkdirs()
            }

        step(emitter, "git_pull")
        runRequired(
            listOf("git", "pull", "--ff-only", "origin", props.selfDeployment.branch),
            workingDir,
            emitter,
        )

        step(emitter, "frontend_install")
        runRequired(listOf("npm", "ci"), File(workingDir, "frontend"), emitter)

        step(emitter, "frontend_build")
        runRequired(listOf("npm", "run", "build"), File(workingDir, "frontend"), emitter)

        step(emitter, "backend_build")
        runRequired(
            listOf("./gradlew", "bootJar", "-PbootJarOutputDir=${stagingDir.absolutePath}"),
            workingDir,
            emitter,
        )

        val stagedJar =
            stagingDir
                .listFiles()
                ?.filter { it.isFile && it.extension == "jar" && !it.name.endsWith("-plain.jar") }
                ?.maxByOrNull { it.lastModified() }
                ?: error("No JAR found in staging directory")

        validateJar(stagedJar)
        sendEvent(emitter, "info", "Validated ${stagedJar.name}")

        step(emitter, "install")
        targetJar.parentFile?.mkdirs()
        if (targetJar.exists()) {
            targetJar.copyTo(File(releaseDir, "previous.jar"), overwrite = true)
        }

        val temporaryTarget = File(targetJar.parentFile, ".${targetJar.name}.new")
        stagedJar.copyTo(temporaryTarget, overwrite = true)
        try {
            Files.move(
                temporaryTarget.toPath(),
                targetJar.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporaryTarget.toPath(), targetJar.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }

        sendEvent(emitter, "restarting", "Deployment complete; restarting minico")
        Thread {
            Thread.sleep(1200)
            exitProcess(0)
        }.also { it.isDaemon = false }.start()
    }

    private fun resolveTargetJar(): File {
        val configured = props.selfDeployment.jarPath.trim()
        val path = configured.ifBlank { System.getProperty("java.class.path") }
        val jar = File(path).canonicalFile
        require(jar.isFile && jar.extension == "jar") {
            "Cannot determine the running minico JAR; configure minico.self-deployment.jar-path"
        }
        return jar
    }

    private fun validateJar(jar: File) {
        JarFile(jar).use {
            require(it.getEntry("BOOT-INF/classes/com/minico/MinicoApplication.class") != null) {
                "Built artifact is not a minico boot JAR"
            }
            require(it.getEntry("BOOT-INF/classes/static/index.html") != null) {
                "Built artifact does not contain the frontend"
            }
        }
    }

    private fun runRequired(
        command: List<String>,
        workingDir: File,
        emitter: SseEmitter,
    ) {
        sendEvent(emitter, "info", "${workingDir.path} $ ${command.joinToString(" ")}")
        val process =
            ProcessBuilder(command)
                .directory(workingDir)
                .redirectErrorStream(true)
                .start()
        BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
            reader.lineSequence().forEach { sendEvent(emitter, "log", it) }
        }
        val exitCode = process.waitFor()
        check(exitCode == 0) { "${command.first()} failed with exit code $exitCode" }
    }

    private fun capture(
        command: List<String>,
        workingDir: File,
    ): String {
        val process =
            ProcessBuilder(command)
                .directory(workingDir)
                .redirectErrorStream(true)
                .start()
        val output =
            process.inputStream
                .bufferedReader()
                .readText()
                .trim()
        check(process.waitFor() == 0) { "${command.first()} failed: $output" }
        return output
    }

    private fun step(
        emitter: SseEmitter,
        name: String,
    ) = sendEvent(emitter, "step", name)

    private fun sendEvent(
        emitter: SseEmitter,
        name: String,
        data: String,
    ) {
        try {
            emitter.send(
                SseEmitter
                    .event()
                    .name(name)
                    .data(data)
                    .build(),
            )
        } catch (e: Exception) {
            log.debug("Could not send self-deployment event", e)
        }
    }
}

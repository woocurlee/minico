package com.minico.service

import com.minico.config.MinicoProperties
import com.minico.domain.BuildTool
import com.minico.domain.DeploymentHistory
import com.minico.domain.DeploymentStatus
import com.minico.domain.ServiceStatus
import com.minico.repository.DeploymentRepository
import com.minico.repository.ManagedServiceRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

@Service
class DeploymentService(
    private val serviceRepo: ManagedServiceRepository,
    private val deploymentRepo: DeploymentRepository,
    private val serviceManagement: ServiceManagementService,
    private val props: MinicoProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val activeEmitters = ConcurrentHashMap<Long, SseEmitter>()

    fun deploy(serviceId: Long, triggeredBy: String = "manual"): Long {
        val svc = serviceRepo.findById(serviceId)
            ?: throw NoSuchElementException("Service $serviceId not found")

        if (props.serviceWhitelistEnabled && !svc.whitelisted) {
            throw IllegalStateException("Service '${svc.name}' is not whitelisted for deployment")
        }

        val deployment = deploymentRepo.save(
            DeploymentHistory(
                serviceId = serviceId,
                branch = svc.branch,
                status = DeploymentStatus.RUNNING,
                triggeredBy = triggeredBy,
                previousJarPath = svc.jarPath,
            )
        )
        return deployment.id
    }

    fun streamDeployment(deploymentId: Long, emitter: SseEmitter) {
        activeEmitters[deploymentId] = emitter
        val deployment = deploymentRepo.findById(deploymentId)
            ?: run { emitter.completeWithError(NoSuchElementException("Deployment $deploymentId not found")); return }
        val svc = serviceRepo.findById(deployment.serviceId)
            ?: run { emitter.completeWithError(NoSuchElementException("Service not found")); return }

        val executor = Executors.newSingleThreadExecutor()
        executor.execute {
            try {
                serviceRepo.updateStatus(svc.id, ServiceStatus.STARTING)

                // Step 1: git pull
                sendEvent(emitter, "step", "git_pull")
                val gitResult = runCommand(
                    listOf("git", "pull", "origin", svc.branch),
                    svc.workingDir, emitter
                )
                if (gitResult != 0) {
                    fail(deploymentId, svc.id, emitter, "git pull failed (exit $gitResult)")
                    return@execute
                }

                // Capture commit hash
                val commitHash = runCapture(listOf("git", "rev-parse", "--short", "HEAD"), svc.workingDir)
                    ?.trim() ?: "unknown"
                sendEvent(emitter, "info", "Commit: $commitHash")

                // Step 2: build
                sendEvent(emitter, "step", "build")
                val releaseDir = File(props.releasesDir, svc.name).also { it.mkdirs() }

                if (svc.buildTool == BuildTool.NPM) {
                    val installResult = runCommand(listOf("npm", "install"), svc.workingDir, emitter)
                    if (installResult != 0) {
                        fail(deploymentId, svc.id, emitter, "npm install failed (exit $installResult)")
                        return@execute
                    }
                    val buildResult = runCommand(listOf("npm", "run", "build"), svc.workingDir, emitter)
                    if (buildResult != 0) {
                        fail(deploymentId, svc.id, emitter, "npm run build failed (exit $buildResult)")
                        return@execute
                    }
                    sendEvent(emitter, "info", "Build complete")

                    // Step 3: stop old, back up current build output, start new
                    sendEvent(emitter, "step", "restart")
                    serviceManagement.stop(svc.id)
                    Thread.sleep(1000)

                    val nextDir = File(svc.workingDir, ".next")
                    if (nextDir.exists()) {
                        val backupDir = File(releaseDir, "previous_build")
                        backupDir.deleteRecursively()
                        nextDir.copyRecursively(backupDir, overwrite = true)
                    }

                    val started = serviceManagement.start(svc.id)
                    deploymentRepo.updateStatus(deploymentId, DeploymentStatus.SUCCESS)
                    sendEvent(emitter, "step", "done")
                    sendEvent(emitter, "info", "Service started with PID ${started.pid}")
                    emitter.complete()
                    return@execute
                }

                val gradlew = if (File(svc.workingDir, "gradlew").exists()) "./gradlew" else "gradle"
                val buildResult = runCommand(
                    listOf(gradlew, "build", "-x", "test"),
                    svc.workingDir, emitter
                )
                if (buildResult != 0) {
                    fail(deploymentId, svc.id, emitter, "build failed (exit $buildResult)")
                    return@execute
                }

                // Find JAR
                val jarFile = findJar(svc.workingDir)
                if (jarFile == null) {
                    fail(deploymentId, svc.id, emitter, "No JAR found after build")
                    return@execute
                }
                sendEvent(emitter, "info", "Built: ${jarFile.name}")

                // Step 3: stop old, start new
                sendEvent(emitter, "step", "restart")
                serviceManagement.stop(svc.id)
                Thread.sleep(1000)

                // Backup current JAR before replacing
                svc.jarPath?.let { currentJar ->
                    val current = File(currentJar)
                    if (current.exists()) current.copyTo(File(releaseDir, "previous.jar"), overwrite = true)
                }

                serviceRepo.updateJarPath(svc.id, jarFile.absolutePath)
                if (svc.startCommand.contains("{jar_path}")) {
                    val startCmd = svc.startCommand.replace("{jar_path}", jarFile.absolutePath)
                    val updatedSvc = serviceRepo.findById(svc.id)!!.copy(startCommand = startCmd)
                    serviceRepo.update(updatedSvc)
                }
                val started = serviceManagement.start(svc.id)

                deploymentRepo.updateStatus(
                    deploymentId, DeploymentStatus.SUCCESS,
                    jarPath = jarFile.absolutePath
                )
                sendEvent(emitter, "step", "done")
                sendEvent(emitter, "info", "Service started with PID ${started.pid}")
                emitter.complete()
            } catch (e: Exception) {
                log.error("Deployment $deploymentId failed", e)
                fail(deploymentId, svc.id, emitter, e.message ?: "Unknown error")
            } finally {
                activeEmitters.remove(deploymentId)
                executor.shutdown()
            }
        }

        emitter.onCompletion { executor.shutdownNow(); activeEmitters.remove(deploymentId) }
        emitter.onTimeout { executor.shutdownNow(); activeEmitters.remove(deploymentId) }
    }

    fun rollout(serviceId: Long): Long {
        val svc = serviceRepo.findById(serviceId)
            ?: throw NoSuchElementException("Service $serviceId not found")
        if (props.serviceWhitelistEnabled && !svc.whitelisted) {
            throw IllegalStateException("Service '${svc.name}' is not whitelisted for deployment")
        }
        if (svc.buildTool == BuildTool.GRADLE) {
            require(svc.jarPath != null && File(svc.jarPath).exists()) {
                "현재 JAR 파일이 없습니다. 먼저 배포를 실행하세요."
            }
        }
        val deployment = deploymentRepo.save(
            DeploymentHistory(
                serviceId = serviceId,
                branch = svc.branch,
                status = DeploymentStatus.RUNNING,
                triggeredBy = "rollout",
                previousJarPath = svc.jarPath,
                jarPath = svc.jarPath,
            )
        )
        return deployment.id
    }

    fun streamRollout(deploymentId: Long, emitter: SseEmitter) {
        activeEmitters[deploymentId] = emitter
        val deployment = deploymentRepo.findById(deploymentId)
            ?: run { emitter.completeWithError(NoSuchElementException("Deployment $deploymentId not found")); return }
        val svc = serviceRepo.findById(deployment.serviceId)
            ?: run { emitter.completeWithError(NoSuchElementException("Service not found")); return }

        val executor = Executors.newSingleThreadExecutor()
        executor.execute {
            try {
                sendEvent(emitter, "step", "restart")
                sendEvent(emitter, "info", "JAR: ${svc.jarPath}")
                serviceManagement.stop(svc.id)
                Thread.sleep(1000)
                val started = serviceManagement.start(svc.id)
                deploymentRepo.updateStatus(deploymentId, DeploymentStatus.SUCCESS, jarPath = svc.jarPath)
                sendEvent(emitter, "step", "done")
                sendEvent(emitter, "info", "Rollout 완료 — PID ${started.pid}")
                emitter.complete()
            } catch (e: Exception) {
                fail(deploymentId, svc.id, emitter, e.message ?: "Rollout failed")
            } finally {
                activeEmitters.remove(deploymentId)
                executor.shutdown()
            }
        }
        emitter.onCompletion { executor.shutdownNow(); activeEmitters.remove(deploymentId) }
        emitter.onTimeout { executor.shutdownNow(); activeEmitters.remove(deploymentId) }
    }

    fun rollback(serviceId: Long): Long {
        val svc = serviceRepo.findById(serviceId)
            ?: throw NoSuchElementException("Service $serviceId not found")

        val previousArtifact = if (svc.buildTool == BuildTool.NPM) {
            File(props.releasesDir, "${svc.name}/previous_build")
        } else {
            File(props.releasesDir, "${svc.name}/previous.jar")
        }
        require(previousArtifact.exists()) {
            if (svc.buildTool == BuildTool.NPM) "이전 빌드 결과물이 없습니다 (아직 배포 이력이 없거나 첫 배포입니다)"
            else "이전 버전 JAR가 없습니다 (아직 배포 이력이 없거나 첫 배포입니다)"
        }

        val rollback = deploymentRepo.save(
            DeploymentHistory(
                serviceId = serviceId,
                branch = svc.branch,
                status = DeploymentStatus.RUNNING,
                triggeredBy = "rollback",
                previousJarPath = svc.jarPath,
                jarPath = previousArtifact.absolutePath,
            )
        )
        return rollback.id
    }

    fun streamRollback(rollbackId: Long, emitter: SseEmitter) {
        val rollback = deploymentRepo.findById(rollbackId) ?: return
        val svc = serviceRepo.findById(rollback.serviceId) ?: return
        val previousArtifact = File(rollback.jarPath ?: return)

        val executor = Executors.newSingleThreadExecutor()
        executor.execute {
            try {
                sendEvent(emitter, "step", "rollback")
                serviceManagement.stop(svc.id)
                Thread.sleep(1000)

                if (svc.buildTool == BuildTool.NPM) {
                    val nextDir = File(svc.workingDir, ".next")
                    nextDir.deleteRecursively()
                    previousArtifact.copyRecursively(nextDir, overwrite = true)
                    val started = serviceManagement.start(svc.id)
                    deploymentRepo.updateStatus(rollbackId, DeploymentStatus.ROLLED_BACK)
                    sendEvent(emitter, "step", "done")
                    sendEvent(emitter, "info", "이전 빌드로 롤백 완료 — PID ${started.pid}")
                    emitter.complete()
                    return@execute
                }

                // Restore previous JAR into build/libs
                val targetJar = File(svc.workingDir, "build/libs/${previousArtifact.name.replace("previous", svc.name)}")
                previousArtifact.copyTo(targetJar, overwrite = true)

                serviceRepo.updateJarPath(svc.id, targetJar.absolutePath)
                if (svc.startCommand.contains("{jar_path}")) {
                    val startCmd = svc.startCommand.replace("{jar_path}", targetJar.absolutePath)
                    serviceRepo.update(svc.copy(startCommand = startCmd, jarPath = targetJar.absolutePath))
                }
                val started = serviceManagement.start(svc.id)

                deploymentRepo.updateStatus(rollbackId, DeploymentStatus.ROLLED_BACK)
                sendEvent(emitter, "step", "done")
                sendEvent(emitter, "info", "이전 버전으로 롤백 완료 — PID ${started.pid}")
                emitter.complete()
            } catch (e: Exception) {
                fail(rollbackId, svc.id, emitter, e.message ?: "Rollback failed")
            } finally {
                executor.shutdown()
            }
        }
        emitter.onCompletion { executor.shutdownNow() }
        emitter.onTimeout { executor.shutdownNow() }
    }

    private fun runCommand(cmd: List<String>, workingDir: String, emitter: SseEmitter): Int {
        val pb = ProcessBuilder(cmd)
            .directory(File(workingDir))
            .redirectErrorStream(true)
        val process = pb.start()
        BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
            reader.lines().forEach { line -> sendEvent(emitter, "log", line) }
        }
        return process.waitFor()
    }

    private fun runCapture(cmd: List<String>, workingDir: String): String? {
        return try {
            val process = ProcessBuilder(cmd).directory(File(workingDir)).start()
            process.inputStream.bufferedReader().readText().also { process.waitFor() }
        } catch (_: Exception) { null }
    }

    private fun findJar(workingDir: String): File? {
        return File(workingDir, "build/libs").listFiles()
            ?.filter { it.name.endsWith(".jar") && !it.name.endsWith("-plain.jar") }
            ?.maxByOrNull { it.lastModified() }
    }

    private fun fail(deploymentId: Long, serviceId: Long, emitter: SseEmitter, msg: String) {
        deploymentRepo.updateStatus(deploymentId, DeploymentStatus.FAILED, errorMessage = msg)
        serviceRepo.updateStatus(serviceId, ServiceStatus.ERROR)
        sendEvent(emitter, "error", msg)
        emitter.complete()
    }

    private fun sendEvent(emitter: SseEmitter, name: String, data: String) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data).build())
        } catch (_: Exception) {}
    }
}

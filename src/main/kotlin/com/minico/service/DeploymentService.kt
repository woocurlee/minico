package com.minico.service

import com.minico.config.MinicoProperties
import com.minico.domain.ManagedService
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

    private val busy = ConcurrentHashMap<Long, Long>()

    fun streamDeployment(deploymentId: Long, emitter: SseEmitter) = runRelease(deploymentId, emitter, false)

    fun streamRollback(rollbackId: Long, emitter: SseEmitter) = runRelease(rollbackId, emitter, true)

    private fun runRelease(id: Long, emitter: SseEmitter, rollback: Boolean) {
        val history = deploymentRepo.findById(id)
            ?: return emitter.completeWithError(NoSuchElementException("Deployment $id not found"))
        val serviceId = history.serviceId
        val active = busy.putIfAbsent(serviceId, id)
        if (active != null) {
            if (active != id && history.status == DeploymentStatus.RUNNING) {
                deploymentRepo.updateStatus(id, DeploymentStatus.FAILED, errorMessage = "Release in progress")
            }
            return emitter.completeWithError(IllegalStateException("Release in progress"))
        }
        // A disconnected event stream must not interrupt a file swap or recovery.
        val executor = Executors.newSingleThreadExecutor()
        executor.execute {
            try {
                if (deploymentRepo.findById(id)?.status != DeploymentStatus.RUNNING) {
                    emitter.complete()
                    return@execute
                }
                val svc = serviceManagement.getById(serviceId)
                val files = ReleaseFiles(svc, props.releasesDir)
                if (rollback) {
                    require(files.valid(files.previous)) { "Missing rollback artifact" }
                    require(files.live != null) { "Cannot determine rollback target" }
                }
                files.capture()
                var stopped = false
                var started = false
                var recovered = false
                try {
                    val artifact = if (rollback) files.previous else build(svc, emitter)
                    sendEvent(emitter, "step", if (rollback) "rollback" else "restart")
                    serviceManagement.stop(serviceId)
                    stopped = true
                    val installed = files.install(artifact)
                    val jar = installed.absolutePath.takeIf { svc.buildTool == BuildTool.GRADLE }
                    if (jar != null) serviceRepo.updateJarPath(serviceId, jar)
                    val running = serviceManagement.start(serviceId)
                    started = true
                    if (rollback) deploymentRepo.updateStatus(id, DeploymentStatus.ROLLED_BACK)
                    else files.commit(installed) {
                        deploymentRepo.updateStatus(id, DeploymentStatus.SUCCESS, jarPath = jar)
                    }
                    recovered = true
                    sendEvent(emitter, "info", "Service started with PID ${running.pid}")
                } catch (e: Exception) {
                    if (started) serviceManagement.stop(serviceId)
                    files.restore()
                    if (stopped && svc.buildTool == BuildTool.GRADLE) serviceRepo.updateJarPath(serviceId, svc.jarPath)
                    recovered = true
                    if (stopped && svc.pid != null) serviceManagement.start(serviceId)
                    throw e
                } finally {
                    if (recovered) files.discard()
                }
                sendEvent(emitter, "step", "done")
                emitter.complete()
            } catch (e: Exception) {
                log.error("Release $id failed", e)
                deploymentRepo.updateStatus(id, DeploymentStatus.FAILED, errorMessage = e.message)
                sendEvent(emitter, "error", e.message ?: "Release failed")
                emitter.complete()
            } finally {
                busy.remove(serviceId, id)
                executor.shutdown()
            }
        }
    }

    private fun build(svc: ManagedService, emitter: SseEmitter): File {
        fun run(vararg args: String) {
            val exit = runCommand(args.toList(), svc.workingDir, emitter)
            check(exit == 0) { "${args.joinToString(" ")} failed (exit $exit)" }
        }
        sendEvent(emitter, "step", "git_pull")
        run("git", "pull", "origin", svc.branch)
        val hash = runCapture(listOf("git", "rev-parse", "--short", "HEAD"), svc.workingDir)
        sendEvent(emitter, "info", "Commit: ${hash?.trim()}")
        sendEvent(emitter, "step", "build")
        if (svc.buildTool == BuildTool.NPM) {
            run("npm", "install")
            run("npm", "run", "build")
            return File(svc.workingDir, ".next")
        }
        val gradlew = if (File(svc.workingDir, "gradlew").exists()) "./gradlew" else "gradle"
        run(gradlew, "build", "-x", "test")
        return findJar(svc.workingDir) ?: error("No JAR found after build")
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

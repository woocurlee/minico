package com.minico.service

import com.minico.config.MinicoProperties
import com.minico.domain.BuildTool
import com.minico.domain.DeploymentHistory
import com.minico.domain.DeploymentStatus
import com.minico.domain.ManagedService
import com.minico.domain.ReleaseStage
import com.minico.repository.DeploymentRepository
import com.minico.repository.ManagedServiceRepository
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Service
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

@Service
class DeploymentService(
    private val serviceRepo: ManagedServiceRepository,
    private val deploymentRepo: DeploymentRepository,
    private val serviceManagement: ServiceManagementService,
    private val verification: StartVerification,
    private val health: HealthCheckService,
    private val props: MinicoProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun deploy(
        serviceId: Long,
        triggeredBy: String = "manual",
    ): Long {
        val svc =
            serviceRepo.findById(serviceId)
                ?: throw NoSuchElementException("Service $serviceId not found")

        if (props.serviceWhitelistEnabled && !svc.whitelisted) {
            throw IllegalStateException("배포가 허용되지 않은 서비스입니다: ${svc.name}")
        }

        val deployment =
            deploymentRepo.save(
                DeploymentHistory(
                    serviceId = serviceId,
                    branch = svc.branch,
                    status = DeploymentStatus.RUNNING,
                    triggeredBy = triggeredBy,
                    previousJarPath = svc.jarPath,
                ),
            )
        return deployment.id
    }

    private val busy = ConcurrentHashMap<Long, Long>()

    private enum class Release { DEPLOY, ROLLBACK, ROLLOUT }

    fun streamDeployment(
        deploymentId: Long,
        emitter: SseEmitter,
    ) = runRelease(deploymentId, emitter, Release.DEPLOY)

    fun streamRollback(
        rollbackId: Long,
        emitter: SseEmitter,
    ) = runRelease(rollbackId, emitter, Release.ROLLBACK)

    fun streamRollout(
        deploymentId: Long,
        emitter: SseEmitter,
    ) = runRelease(deploymentId, emitter, Release.ROLLOUT)

    private fun runRelease(
        id: Long,
        emitter: SseEmitter,
        kind: Release,
    ) {
        val history =
            deploymentRepo.findById(id)
                ?: return emitter.completeWithError(NoSuchElementException("Deployment $id not found"))
        val serviceId = history.serviceId
        val active = busy.putIfAbsent(serviceId, id)
        if (active != null) {
            if (active != id && history.status == DeploymentStatus.RUNNING) {
                deploymentRepo.finish(id, DeploymentStatus.FAILED, BUSY)
            }
            return emitter.completeWithError(IllegalStateException(BUSY))
        }
        // A disconnected event stream must not interrupt a file swap or recovery.
        val executor = Executors.newSingleThreadExecutor()
        executor.execute {
            try {
                if (deploymentRepo.findById(id)?.status != DeploymentStatus.RUNNING) {
                    emitter.complete()
                    return@execute
                }
                // The same lock as start, stop and the other service operations.
                serviceManagement.exclusively(serviceId) {
                    if (kind == Release.ROLLOUT) {
                        restart(id, serviceId, emitter)
                    } else {
                        replace(id, serviceId, emitter, kind == Release.ROLLBACK)
                    }
                }
                sendEvent(emitter, "step", "done")
                emitter.complete()
            } catch (e: Exception) {
                log.error("Release $id failed", e)
                // Nothing was touched yet, unless it is a ReleaseFailure, which is already recorded.
                if (e !is ReleaseFailure) deploymentRepo.finish(id, DeploymentStatus.FAILED, reason(e))
                sendEvent(emitter, "error", reason(e))
                emitter.complete()
            } finally {
                busy.remove(serviceId, id)
                executor.shutdown()
            }
        }
    }

    /** Starts the current files again. There is no other version to go back to if that fails. */
    private fun restart(
        id: Long,
        serviceId: Long,
        emitter: SseEmitter,
    ) {
        val svc = serviceManagement.getById(serviceId)
        serviceManagement.requireReleasable(serviceId)
        val wasActive = serviceManagement.isActive(serviceId)
        sendEvent(emitter, "step", "restart")
        if (svc.buildTool == BuildTool.GRADLE) sendEvent(emitter, "info", "JAR: ${svc.jarPath}")
        deploymentRepo.updateStage(id, ReleaseStage.REPLACING)
        try {
            val pid = startVerified(serviceId, emitter)
            deploymentRepo.finish(id, DeploymentStatus.SUCCESS, jarPath = svc.jarPath)
            sendEvent(emitter, "info", "Rollout 완료 — PID $pid")
        } catch (e: Exception) {
            val problem = "재시작에 실패했습니다: ${reason(e)}."
            if (!wasActive && runCatching { stopAgain(svc) }.isSuccess) {
                throw record(id, svc, ReleaseStage.STOPPED, "$problem 재시작 전처럼 중지 상태로 두었습니다.", e)
            }
            throw record(id, svc, ReleaseStage.DOWN, "$problem 같은 버전의 재시작이라 되돌릴 버전이 없습니다. ${remains(serviceId)}", e)
        }
    }

    private fun replace(
        id: Long,
        serviceId: Long,
        emitter: SseEmitter,
        rollback: Boolean,
    ) {
        val svc = serviceManagement.getById(serviceId)
        val files = ReleaseFiles(svc, props.releasesDir)
        if (rollback) {
            require(files.valid(files.previous)) { "보관된 이전 버전이 없거나 올바르지 않습니다" }
            require(files.live != null) { "롤백할 위치를 알 수 없습니다. 서비스의 JAR 경로를 확인하세요" }
        }
        serviceManagement.requireNoForeignListener(svc)
        val wasActive = serviceManagement.isActive(serviceId)
        deploymentRepo.updateStage(id, ReleaseStage.PREPARING)
        files.capture()
        var problem = if (rollback) "롤백을 준비하지 못했습니다" else "빌드에 실패했습니다"
        var replacing = false
        try {
            val artifact = if (rollback) files.previous else build(id, svc, emitter)
            if (rollback && !files.isComplete(artifact)) {
                sendEvent(emitter, "info", "보관된 버전에 .next만 있어 node_modules와 소스는 현재 상태를 사용합니다")
            }
            sendEvent(emitter, "step", if (rollback) "rollback" else "restart")
            // The last chance to refuse without interrupting the service.
            problem = "새 버전으로 교체하지 않았습니다"
            serviceManagement.requireReleasable(serviceId)
            problem = if (rollback) "이전 버전을 실행하지 못했습니다" else "새 버전을 실행하지 못했습니다"
            deploymentRepo.updateStage(id, ReleaseStage.REPLACING)
            replacing = true
            serviceManagement.stopForRelease(serviceId)
            val installed = files.install(artifact)
            files.warning?.let { sendEvent(emitter, "info", it) }
            val jar = installed.absolutePath.takeIf { svc.buildTool == BuildTool.GRADLE }
            if (jar != null) serviceRepo.updateJarPath(serviceId, jar)
            val pid = startVerified(serviceId, emitter)
            if (rollback) {
                deploymentRepo.finish(id, DeploymentStatus.ROLLED_BACK)
            } else {
                files.commit(installed) {
                    deploymentRepo.finish(id, DeploymentStatus.SUCCESS, jarPath = jar)
                }
            }
            sendEvent(emitter, "info", "정상 실행을 확인했습니다 — PID $pid")
        } catch (e: Exception) {
            problem = "$problem: ${reason(e)}."
            sendEvent(emitter, "info", problem)
            sendEvent(emitter, "step", "restore")
            val outcome = undo(id, svc, files, wasActive, replacing, if (rollback) "롤백 전 버전" else "이전 버전", emitter)
            val failure = record(id, svc, outcome.stage, "$problem ${outcome.text}", e)
            // After recording, so that an interruption in between still finds the files.
            if (outcome.filesRestored) files.discard()
            throw failure
        }
        files.discard()
    }

    private class Outcome(
        val stage: ReleaseStage,
        val text: String,
        val filesRestored: Boolean = true,
    )

    private class ReleaseFailure(
        message: String,
        cause: Throwable?,
    ) : Exception(message, cause)

    /** Puts the previous files back and, if the service ran before, makes sure that it runs again. */
    private fun undo(
        id: Long,
        svc: ManagedService,
        files: ReleaseFiles,
        wasActive: Boolean,
        replacing: Boolean,
        before: String,
        emitter: SseEmitter,
    ): Outcome {
        val hadVersion = files.captured
        try {
            files.restore()
            if (replacing && svc.buildTool == BuildTool.GRADLE) serviceRepo.updateJarPath(svc.id, svc.jarPath)
        } catch (e: Exception) {
            log.error("Restoring the files of '{}' failed", svc.name, e)
            if (!replacing) {
                return Outcome(
                    ReleaseStage.KEPT,
                    "실행 중인 프로세스는 건드리지 않았지만 $before 파일을 되돌리지 못했습니다 " +
                        "(${reason(e)}). 다시 배포하거나 롤백하기 전에는 재시작하지 마세요.",
                    filesRestored = false,
                )
            }
            return Outcome(
                ReleaseStage.DOWN,
                "$before 파일도 되돌리지 못했습니다 (${reason(e)}). ${remains(svc.id)}",
                filesRestored = false,
            )
        }
        val warning = files.warning?.let { " $it" }.orEmpty()
        try {
            if (!wasActive) {
                if (replacing) stopAgain(svc)
                return Outcome(
                    ReleaseStage.STOPPED,
                    (
                        if (hadVersion) {
                            "서비스가 실행 중이 아니었으므로 파일만 되돌리고 시작하지 않았습니다."
                        } else {
                            "되돌릴 이전 버전이 없고 서비스는 실행 중이 아닙니다."
                        }
                    ) + warning,
                )
            }
            if (!replacing && waitUntil(10_000, every = 500) { health.isHealthy(svc) }) {
                return Outcome(ReleaseStage.KEPT, "서비스는 중단되지 않았고 기존 버전이 계속 실행 중입니다.$warning")
            }
            if (!hadVersion) error("되돌릴 이전 버전이 없습니다")
            deploymentRepo.updateStage(id, ReleaseStage.REPLACING)
            val pid = startVerified(svc.id, emitter)
            sendEvent(emitter, "info", "${before}으로 복원했습니다 — PID $pid")
            return Outcome(ReleaseStage.RESTORED, "${before}으로 복원했고 정상 실행을 확인했습니다.$warning")
        } catch (e: Exception) {
            log.error("Restoring '{}' failed", svc.name, e)
            return Outcome(ReleaseStage.DOWN, "$before 복원도 실패했습니다: ${reason(e)}. ${remains(svc.id)}$warning")
        }
    }

    private fun startVerified(
        serviceId: Long,
        emitter: SseEmitter,
    ): Long {
        serviceManagement.stopForRelease(serviceId)
        val svc = serviceManagement.start(serviceId)
        val pid = checkNotNull(svc.pid) { "프로세스가 시작 직후 종료되었습니다. 서비스 로그를 확인하세요" }
        sendEvent(emitter, "step", "health_check")
        sendEvent(
            emitter,
            "info",
            if (svc.healthUrl() !=
                null
            ) {
                "PID $pid 응답 확인 중 (최대 ${props.deployment.healthTimeout.seconds}초)"
            } else {
                "헬스체크 URL이 없어 PID ${pid}이(가) ${props.deployment.minUptime.seconds}초 동안 유지되는지만 확인합니다"
            },
        )
        verification.await(svc, pid)
        return pid
    }

    private fun stopAgain(svc: ManagedService) {
        serviceManagement.stopForRelease(svc.id)
        serviceManagement.restoreHold(svc.id, svc.hold)
    }

    private fun remains(serviceId: Long) =
        if (runCatching { serviceManagement.isProcessAlive(serviceId) }.getOrDefault(false)) {
            "프로세스는 실행 중이지만 정상 상태를 확인하지 못했습니다."
        } else {
            "서비스가 중단된 상태입니다."
        }

    /** Records a failed release and alerts if it left the service down. */
    private fun record(
        id: Long,
        svc: ManagedService,
        stage: ReleaseStage,
        message: String,
        cause: Throwable? = null,
    ): ReleaseFailure {
        deploymentRepo.finish(id, DeploymentStatus.FAILED, message, stage)
        if (stage == ReleaseStage.DOWN) health.reportDown(svc, message)
        return ReleaseFailure(message, cause)
    }

    private fun reason(e: Throwable) = (e.message ?: e.javaClass.simpleName).trim().removeSuffix(".")

    // --- releases that were cut off because minico died ---

    private class Interrupted(
        val release: DeploymentHistory,
        val files: ReleaseFiles,
        val pid: Long?,
        val problem: String?,
    )

    private val interrupted = mutableListOf<Interrupted>()

    /** Puts the previous files back before anything is started, so that auto-start runs the previous version. */
    @EventListener(ApplicationReadyEvent::class)
    @Order(0)
    fun restoreInterrupted() {
        deploymentRepo.findRunning().forEach { release ->
            val svc = serviceRepo.findById(release.serviceId)
            if (svc == null || release.stage == null) {
                deploymentRepo.finish(release.id, DeploymentStatus.FAILED, "시작되기 전에 minico가 재시작되어 실행하지 않았습니다.")
                return@forEach
            }
            log.warn("Release {} of '{}' was interrupted ({})", release.id, svc.name, release.stage)
            busy[svc.id] = release.id
            val files = ReleaseFiles(svc.copy(jarPath = release.previousJarPath), props.releasesDir)
            val problem =
                runCatching {
                    if (files.captured) {
                        files.restore()
                        if (svc.buildTool ==
                            BuildTool.GRADLE
                        ) {
                            serviceRepo.updateJarPath(svc.id, release.previousJarPath)
                        }
                    }
                    // It may run the new version, which nobody has checked.
                    if (release.stage == ReleaseStage.REPLACING) serviceManagement.stopForRelease(svc.id)
                }.onFailure { log.error("Cannot restore '{}'", svc.name, it) }.exceptionOrNull()?.let(::reason)
            val pid = runCatching { serviceManagement.getById(svc.id).pid?.takeIf(Processes::isAlive) }.getOrNull()
            interrupted += Interrupted(release, files, pid, problem)
        }
    }

    /** Runs after auto-start. Checks and records the result without holding up the rest of the startup. */
    @EventListener(ApplicationReadyEvent::class)
    @Order(3)
    fun concludeInterrupted() {
        interrupted.forEach { item ->
            thread(name = "release-${item.release.id}", isDaemon = true) {
                try {
                    serviceManagement.exclusively(item.release.serviceId) { conclude(item) }
                } catch (e: Exception) {
                    log.error("Cannot conclude release {}", item.release.id, e)
                } finally {
                    busy.remove(item.release.serviceId, item.release.id)
                }
            }
        }
        interrupted.clear()
    }

    private fun conclude(item: Interrupted) {
        val id = item.release.id
        val svc = serviceManagement.getById(item.release.serviceId)
        val start = "진행 중에 minico가 종료되었습니다."
        val hadVersion = item.files.captured
        val warning =
            item.files.warning
                ?.let { " $it" }
                .orEmpty()
        if (item.problem != null) {
            record(id, svc, ReleaseStage.DOWN, "$start 이전 버전으로 되돌리지 못했습니다: ${item.problem}. ${remains(svc.id)}")
            return // keeps the files
        }
        if (!svc.enabled || svc.hold != null) {
            record(id, svc, ReleaseStage.STOPPED, "$start 이전 파일을 유지했고 서비스는 중지 상태입니다.$warning")
            return item.files.discard()
        }
        try {
            // launchd may be waiting before it starts a job again.
            waitUntil(15_000) { serviceManagement.getById(svc.id).pid != null }
            val pid = checkNotNull(serviceManagement.getById(svc.id).pid) { "프로세스를 시작하지 못했습니다" }
            verification.await(svc, pid)
            when {
                // Without a version to go back to, it was a rollout, a first deployment, or already confirmed and
                // filed. These files have now been started and checked, which is all that was missing.
                !hadVersion && item.release.stage == ReleaseStage.REPLACING ->
                    deploymentRepo.finish(
                        id,
                        if (item.release.triggeredBy ==
                            "rollback"
                        ) {
                            DeploymentStatus.ROLLED_BACK
                        } else {
                            DeploymentStatus.SUCCESS
                        },
                        jarPath = svc.jarPath,
                    )
                pid == item.pid -> record(id, svc, ReleaseStage.KEPT, "$start 서비스는 중단되지 않았고 기존 버전이 계속 실행 중입니다.$warning")
                else -> record(id, svc, ReleaseStage.RESTORED, "$start 이전 버전으로 다시 시작했고 정상 실행을 확인했습니다.$warning")
            }
        } catch (e: Exception) {
            record(
                id,
                svc,
                ReleaseStage.DOWN,
                "$start 이전 버전이 정상 실행되지 않습니다: ${reason(e)}. ${remains(svc.id)}$warning",
                e,
            )
        }
        item.files.discard()
    }

    private fun build(
        id: Long,
        svc: ManagedService,
        emitter: SseEmitter,
    ): File {
        fun run(vararg args: String) {
            val exit = runCommand(args.toList(), svc.workingDir, emitter)
            check(exit == 0) { "${args.joinToString(" ")} (종료 코드 $exit)" }
        }
        sendEvent(emitter, "step", "git_pull")
        run("git", "pull", "origin", svc.branch)
        runCapture(
            listOf("git", "rev-parse", "--short", "HEAD"),
            svc.workingDir,
        )?.trim()?.takeIf { it.isNotEmpty() }?.let { hash ->
            deploymentRepo.updateCommit(id, hash)
            sendEvent(emitter, "info", "Commit: $hash")
        }
        sendEvent(emitter, "step", "build")
        if (svc.buildTool == BuildTool.NPM) {
            run("npm", "install")
            run("npm", "run", "build")
            return File(svc.workingDir, ".next")
        }
        val gradlew = if (File(svc.workingDir, "gradlew").exists()) "./gradlew" else "gradle"
        run(gradlew, "build", "-x", "test")
        return findJar(svc.workingDir) ?: error("빌드 후 JAR 파일을 찾을 수 없습니다")
    }

    fun rollout(serviceId: Long): Long {
        val svc =
            serviceRepo.findById(serviceId)
                ?: throw NoSuchElementException("Service $serviceId not found")
        if (props.serviceWhitelistEnabled && !svc.whitelisted) {
            throw IllegalStateException("배포가 허용되지 않은 서비스입니다: ${svc.name}")
        }
        if (svc.buildTool == BuildTool.GRADLE) {
            require(svc.jarPath != null && File(svc.jarPath).exists()) {
                "현재 JAR 파일이 없습니다. 먼저 배포를 실행하세요."
            }
        }
        val deployment =
            deploymentRepo.save(
                DeploymentHistory(
                    serviceId = serviceId,
                    branch = svc.branch,
                    status = DeploymentStatus.RUNNING,
                    triggeredBy = "rollout",
                    previousJarPath = svc.jarPath,
                    jarPath = svc.jarPath,
                ),
            )
        return deployment.id
    }

    fun rollback(serviceId: Long): Long {
        val svc =
            serviceRepo.findById(serviceId)
                ?: throw NoSuchElementException("Service $serviceId not found")

        val previousArtifact =
            if (svc.buildTool == BuildTool.NPM) {
                File(props.releasesDir, "${svc.name}/previous_build")
            } else {
                File(props.releasesDir, "${svc.name}/previous.jar")
            }
        require(previousArtifact.exists()) {
            if (svc.buildTool == BuildTool.NPM) {
                "이전 빌드 결과물이 없습니다 (아직 배포 이력이 없거나 첫 배포입니다)"
            } else {
                "이전 버전 JAR가 없습니다 (아직 배포 이력이 없거나 첫 배포입니다)"
            }
        }

        val rollback =
            deploymentRepo.save(
                DeploymentHistory(
                    serviceId = serviceId,
                    branch = svc.branch,
                    status = DeploymentStatus.RUNNING,
                    triggeredBy = "rollback",
                    previousJarPath = svc.jarPath,
                    jarPath = previousArtifact.absolutePath,
                ),
            )
        return rollback.id
    }

    private fun runCommand(
        cmd: List<String>,
        workingDir: String,
        emitter: SseEmitter,
    ): Int {
        val pb =
            ProcessBuilder(cmd)
                .directory(File(workingDir))
                .redirectErrorStream(true)
        val process = pb.start()
        BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
            reader.lines().forEach { line -> sendEvent(emitter, "log", line) }
        }
        return process.waitFor()
    }

    private fun runCapture(
        cmd: List<String>,
        workingDir: String,
    ): String? =
        try {
            val process = ProcessBuilder(cmd).directory(File(workingDir)).start()
            process.inputStream
                .bufferedReader()
                .readText()
                .also { process.waitFor() }
        } catch (_: Exception) {
            null
        }

    private fun findJar(workingDir: String): File? =
        File(workingDir, "build/libs")
            .listFiles()
            ?.filter { it.name.endsWith(".jar") && !it.name.endsWith("-plain.jar") }
            ?.maxByOrNull { it.lastModified() }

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
        } catch (_: Exception) {
        }
    }

    private companion object {
        const val BUSY = "다른 배포 작업이 진행 중입니다"
    }
}

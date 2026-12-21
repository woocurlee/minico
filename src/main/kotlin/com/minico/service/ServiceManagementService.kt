package com.minico.service

import com.minico.config.MinicoProperties
import com.minico.domain.Hold
import com.minico.domain.ManagedService
import com.minico.domain.ProcessManager
import com.minico.domain.ServiceStatus
import com.minico.repository.ManagedServiceRepository
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Service

@Service
class ServiceManagementService(
    private val serviceRepo: ManagedServiceRepository,
    private val props: MinicoProperties,
    private val jobs: ServiceJobs = ServiceJobs(props),
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val locks = ConcurrentHashMap<Long, ReentrantLock>()
    private val quietUntil = ConcurrentHashMap<Long, Long>()
    private val operating = ConcurrentHashMap.newKeySet<Long>()
    private val startCounts = ConcurrentHashMap<Long, Int>()

    fun listAll() = serviceRepo.findAll().map(::live)

    @EventListener(ApplicationReadyEvent::class)
    @Order(1)
    fun startEnabledServices() {
        serviceRepo.findAll().forEach { svc ->
            try {
                exclusively(svc.id) { reconcile(svc.id) }
            } catch (e: Exception) {
                log.error("Failed to auto-start service '${svc.name}'", e)
            }
        }
    }

    private fun reconcile(id: Long) {
        var svc = stored(id)
        if (svc.switchingTo != null) return // ServiceSwitch finishes it
        val job =
            if (svc.processManager == ProcessManager.LAUNCHD) {
                jobs.find(svc)
            } else {
                runCatching { jobs.find(svc) }.getOrNull()
            }
        if (job != null && svc.processManager == ProcessManager.NOHUP) {
            // For example after restoring an older database. Starting it here would make a second copy.
            log.warn("Service '{}' already runs as a launchd job; managing it that way", svc.name)
            serviceRepo.finishSwitch(id, ProcessManager.LAUNCHD)
            svc = stored(id)
        }
        val launchd = svc.processManager == ProcessManager.LAUNCHD
        when {
            svc.hold != null -> if (launchd) jobs.stop(svc)
            !svc.enabled -> if (launchd) jobs.removePlist(svc)
            isProcessAlive(id) -> {
                if (launchd && !jobs.plist(svc).exists()) jobs.write(svc)
                log.info("Service '${svc.name}' is already running; skipping auto-start")
            }
            job != null -> log.info("launchd is about to restart service '${svc.name}'; skipping auto-start")
            else -> {
                log.info("Auto-starting enabled service '${svc.name}'")
                start(id)
            }
        }
    }

    fun getById(id: Long) = live(stored(id))

    private fun stored(id: Long) =
        serviceRepo.findById(id)
            ?: throw NoSuchElementException("Service $id not found")

    /** For a launchd job, PID and state come from launchd; the database only adds the last probe result. */
    private fun live(svc: ManagedService): ManagedService {
        if (svc.processManager != ProcessManager.LAUNCHD) return svc
        val job =
            try {
                jobs.find(svc)
            } catch (e: Exception) {
                log.warn("Cannot read the launchd state of '{}': {}", svc.name, e.message)
                return svc.copy(status = ServiceStatus.UNKNOWN, pid = null)
            }
        return svc.copy(
            pid = job?.pid,
            status =
                when {
                    svc.hold == Hold.CRASH_LOOP -> ServiceStatus.ERROR
                    job != null && job.pid == null -> ServiceStatus.STARTING
                    svc.status == ServiceStatus.ERROR -> ServiceStatus.ERROR
                    job == null -> ServiceStatus.STOPPED
                    else -> ServiceStatus.RUNNING
                },
        )
    }

    fun create(service: ManagedService): ManagedService {
        val logDir = File("${props.logDir}/${service.name}")
        logDir.mkdirs()
        return stored(serviceRepo.save(service).id)
    }

    fun update(
        id: Long,
        service: ManagedService,
    ): ManagedService =
        exclusively(id) {
            stored(id)
            serviceRepo.update(service.copy(id = id))
            val svc = stored(id)
            if (svc.processManager == ProcessManager.LAUNCHD) {
                // The running process keeps its settings until the next start, but a login must use the new ones.
                if (!svc.enabled) {
                    jobs.removePlist(svc)
                } else if (jobs.find(svc) != null) {
                    jobs.write(svc)
                }
            }
            live(svc)
        }

    fun delete(id: Long) =
        exclusively(id) {
            stop(id)
            serviceRepo.delete(id)
        }

    /** Replaces a running process. Any hold is lifted once the new one is up. */
    fun start(id: Long): ManagedService =
        exclusively(id) {
            val svc = settled(id)
            if (!svc.enabled) throw IllegalStateException("비활성화된 서비스입니다: ${svc.name}")
            stopProcess(svc)
            startProcess(svc)
            getById(id)
        }

    /** The owner's stop: the service stays down until it is started or deployed again. */
    fun stop(id: Long): ManagedService =
        exclusively(id) {
            val svc = settled(id)
            serviceRepo.updateHold(id, Hold.STOPPED)
            stopProcess(svc)
            serviceRepo.updateStatus(id, ServiceStatus.STOPPED, null)
            getById(id)
        }

    /** A stop that a start follows. Returns only when the process is gone and its port is free. */
    fun stopForRelease(id: Long) =
        exclusively(id) {
            val svc = settled(id)
            stopProcess(svc)
            serviceRepo.updateStatus(id, ServiceStatus.STOPPED, null)
            awaitFreePort(svc)
        }

    /** True if launchd or the stored PID says that the service is meant to be up right now. */
    fun isActive(id: Long): Boolean {
        val svc = stored(id)
        return if (svc.processManager == ProcessManager.LAUNCHD) jobs.find(svc) != null else svc.pid != null
    }

    fun restoreHold(
        id: Long,
        hold: Hold?,
    ) = serviceRepo.updateHold(id, hold)

    fun requireReleasable(id: Long) {
        val svc = settled(id)
        check(svc.enabled) { "비활성화된 서비스입니다: ${svc.name}" }
        requireNoForeignListener(svc)
    }

    private fun settled(id: Long) =
        stored(id).also {
            check(it.switchingTo == null) {
                "'${it.name}'의 실행 방식 전환이 중단된 상태입니다. 전환을 다시 실행하거나 minico를 재시작해 마무리하세요"
            }
        }

    // --- process control, also used by ServiceSwitch while it holds the lock ---

    internal fun startProcess(svc: ManagedService): Long {
        try {
            awaitFreePort(svc)
            val pid = if (svc.processManager == ProcessManager.LAUNCHD) jobs.start(svc).pid!! else startNohup(svc)
            startCounts.merge(svc.id, 1, Int::plus)
            quietUntil[svc.id] = System.nanoTime() + props.launchd.startGrace.toNanos()
            serviceRepo.updateStatus(svc.id, ServiceStatus.RUNNING, pid)
            serviceRepo.updateHold(svc.id, null)
            log.info("Started service '${svc.name}' with PID $pid (${svc.processManager})")
            return pid
        } catch (e: Exception) {
            quietUntil.remove(svc.id)
            serviceRepo.updateStatus(svc.id, ServiceStatus.ERROR, null)
            throw e
        }
    }

    internal fun stopProcess(svc: ManagedService) {
        quietUntil[svc.id] = System.nanoTime() + TimeUnit.MINUTES.toNanos(10)
        if (svc.processManager == ProcessManager.LAUNCHD) jobs.stop(svc) else stopNohup(svc)
    }

    internal fun awaitFreePort(svc: ManagedService) {
        val port = svc.port ?: return
        if (!waitUntil(
                10_000,
            ) { Processes.listeners(port).isEmpty() }
        ) {
            throw portInUse(svc, port, Processes.listeners(port))
        }
    }

    internal fun requireNoForeignListener(svc: ManagedService) {
        val port = svc.port ?: return
        val own = ownPid(svc)
        val foreign = Processes.listeners(port).filterNot { isOwn(svc, it, own) }
        if (foreign.isNotEmpty()) throw portInUse(svc, port, foreign)
    }

    private fun ownPid(svc: ManagedService) =
        if (svc.processManager == ProcessManager.LAUNCHD) jobs.find(svc)?.pid else svc.pid

    private fun isOwn(
        svc: ManagedService,
        listener: Processes.Listener,
        own: Long?,
    ): Boolean {
        val pid = listener.pid ?: return false
        if (own != null && Processes.isSameOrDescendant(pid, own)) return true
        // The stored PID of the old method can be stale.
        return svc.processManager == ProcessManager.NOHUP && Processes.runsIn(pid, svc.workingDir)
    }

    private fun portInUse(
        svc: ManagedService,
        port: Int,
        holders: List<Processes.Listener>,
    ) = IllegalStateException(
        "포트 ${port}을(를) 다른 프로세스가 사용 중입니다: ${holders.distinct().joinToString()}. " +
            "minico가 시작한 '${svc.name}' 프로세스가 아니므로 종료하지 않습니다. 포트를 비운 뒤 다시 시도하세요",
    )

    private fun startNohup(svc: ManagedService): Long {
        val logDir = File("${props.logDir}/${svc.name}").also { it.mkdirs() }
        val logFile = File(logDir, "${svc.name}.log").absolutePath

        // The shell exits at once, so PID 1 adopts the process. It still belongs to minico's process
        // group, and launchd ends that whole group when minico exits.
        val shellCmd = "nohup ${svc.command()} >> \"$logFile\" 2>&1 & echo \$!"
        val pb =
            ProcessBuilder("/bin/bash", "-c", shellCmd)
                .directory(File(svc.workingDir))
        svc.envFile?.takeIf { it.isNotBlank() }?.let { pb.environment().putAll(parseEnv(File(it))) }

        val shell = pb.start()
        val pid =
            shell.inputStream
                .bufferedReader()
                .readLine()
                ?.trim()
                ?.toLongOrNull()
                ?: throw IllegalStateException("'${svc.name}'의 PID를 확인하지 못했습니다")
        shell.waitFor(3, TimeUnit.SECONDS)

        // Give the process a moment to fail fast (port conflict, missing JAR, etc.)
        check(!waitUntil(2000) { !Processes.isAlive(pid) }) {
            "프로세스(PID $pid)가 시작 직후 종료되었습니다. 서비스 로그를 확인하세요"
        }
        return pid
    }

    private fun stopNohup(svc: ManagedService) {
        val listeners =
            svc.port
                ?.let(Processes::listeners)
                .orEmpty()
                .mapNotNull { it.pid }
        val own =
            (listOfNotNull(svc.pid) + listeners)
                .distinct()
                .filter { Processes.isAlive(it) && Processes.runsIn(it, svc.workingDir) }
        if (own.isNotEmpty()) Processes.terminate(own.flatMap(Processes::tree).distinct(), 5)
    }

    fun isProcessAlive(id: Long): Boolean {
        val svc = serviceRepo.findById(id) ?: return false
        return ownPid(svc)?.let(Processes::isAlive) ?: false
    }

    // --- coordination ---

    /** One operation per service at a time: start, stop, release, switch, update, delete and crash check. */
    fun <T> exclusively(
        id: Long,
        block: () -> T,
    ): T {
        val lock = locks.computeIfAbsent(id) { ReentrantLock() }
        // Long enough for a crash check, short enough to refuse a click during a deployment.
        check(lock.tryLock(3, TimeUnit.SECONDS)) { "이 서비스에서 다른 작업이 진행 중입니다" }
        operating.add(id)
        try {
            return block()
        } finally {
            if (lock.holdCount == 1) operating.remove(id)
            lock.unlock()
        }
    }

    fun ifIdle(
        id: Long,
        block: () -> Unit,
    ) {
        val lock = locks.computeIfAbsent(id) { ReentrantLock() }
        if (!lock.tryLock()) return
        try {
            block()
        } finally {
            lock.unlock()
        }
    }

    /** True during any operation (a build may disturb the service, too) and shortly after a start. */
    fun isQuiet(id: Long) = id in operating || quietUntil[id]?.let { System.nanoTime() < it } ?: false

    /** Changes with every start by this minico process. Zero for a job that was running before. */
    fun startCount(id: Long) = startCounts[id] ?: 0
}

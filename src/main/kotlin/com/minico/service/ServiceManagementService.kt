package com.minico.service

import com.minico.config.MinicoProperties
import com.minico.domain.ManagedService
import com.minico.domain.ServiceStatus
import com.minico.repository.ManagedServiceRepository
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Service
import java.io.File
import java.util.concurrent.TimeUnit

@Service
class ServiceManagementService(
    private val serviceRepo: ManagedServiceRepository,
    private val props: MinicoProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun listAll() = serviceRepo.findAll()

    @EventListener(ApplicationReadyEvent::class)
    fun startEnabledServices() {
        val enabledServices = serviceRepo.findAll().filter { it.enabled }

        enabledServices.forEach { svc ->
            if (isProcessAlive(svc.id)) {
                log.info("Service '${svc.name}' is already running with PID ${svc.pid}; skipping auto-start")
                return@forEach
            }

            try {
                log.info("Auto-starting enabled service '${svc.name}'")
                start(svc.id)
            } catch (e: Exception) {
                log.error("Failed to auto-start service '${svc.name}'", e)
            }
        }
    }

    fun getById(id: Long) = serviceRepo.findById(id)
        ?: throw NoSuchElementException("Service $id not found")

    fun create(service: ManagedService): ManagedService {
        val logDir = File("${props.logDir}/${service.name}")
        logDir.mkdirs()
        return serviceRepo.save(service)
    }

    fun update(id: Long, service: ManagedService): ManagedService {
        serviceRepo.findById(id) ?: throw NoSuchElementException("Service $id not found")
        serviceRepo.update(service.copy(id = id))
        return getById(id)
    }

    fun delete(id: Long) {
        stop(id)
        serviceRepo.delete(id)
    }

    fun start(id: Long): ManagedService {
        val svc = getById(id)
        if (!svc.enabled) throw IllegalStateException("Service ${svc.name} is disabled")

        stopProcess(id)

        val logDir = File("${props.logDir}/${svc.name}").also { it.mkdirs() }
        val logFile = File(logDir, "${svc.name}.log").absolutePath

        // Fork via bash and immediately exit the shell so the service process is
        // reparented to launchd — completely decoupled from minico's JVM lifecycle.
        val command = svc.jarPath?.let { svc.startCommand.replace("{jar_path}", it) } ?: svc.startCommand
        val shellCmd = "nohup $command >> \"$logFile\" 2>&1 & echo \$!"
        val pb = ProcessBuilder("/bin/bash", "-c", shellCmd)
            .directory(File(svc.workingDir))

        svc.envFile?.takeIf { it.isNotBlank() }?.let { envFile ->
            val env = pb.environment()
            File(envFile).readLines()
                .filter { it.contains("=") && !it.startsWith("#") }
                .forEach { line ->
                    val (k, v) = line.split("=", limit = 2)
                    env[k.trim()] = unquote(v.trim())
                }
        }

        val shell = pb.start()
        val pid = shell.inputStream.bufferedReader().readLine()?.trim()?.toLongOrNull()
            ?: throw IllegalStateException("Failed to get PID for service '${svc.name}'")
        shell.waitFor(3, TimeUnit.SECONDS)

        // Give the process a moment to fail fast (port conflict, missing JAR, etc.)
        Thread.sleep(2000)
        val alive = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
        if (!alive) {
            serviceRepo.updateStatus(id, ServiceStatus.ERROR, null)
            throw IllegalStateException("Service '${svc.name}' (PID $pid) exited immediately after start — check logs")
        }

        serviceRepo.updateStatus(id, ServiceStatus.RUNNING, pid)
        log.info("Started service '${svc.name}' with PID $pid")

        return getById(id)
    }

    fun stop(id: Long): ManagedService {
        stopProcess(id)
        serviceRepo.updateStatus(id, ServiceStatus.STOPPED, null)
        return getById(id)
    }

    private fun stopProcess(id: Long) {
        val svc = serviceRepo.findById(id) ?: return

        // Kill by port first — works even when the stored PID is stale
        svc.port?.let { port -> killByPort(port) }

        // Also kill by stored PID as a fallback
        svc.pid?.let { pid ->
            try {
                ProcessHandle.of(pid).ifPresent { handle ->
                    handle.descendants().forEach { it.destroy() }
                    handle.destroy()
                    try {
                        handle.onExit().get(5, TimeUnit.SECONDS)
                    } catch (_: Exception) {
                        handle.destroyForcibly()
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun killByPort(port: Int) {
        try {
            val result = ProcessBuilder("lsof", "-ti", "tcp:$port")
                .start()
            val pids = result.inputStream.bufferedReader().readLines()
                .mapNotNull { it.trim().toLongOrNull() }
            result.waitFor(3, TimeUnit.SECONDS)
            pids.forEach { pid ->
                ProcessHandle.of(pid).ifPresent { handle ->
                    handle.descendants().forEach { it.destroy() }
                    handle.destroy()
                    try {
                        handle.onExit().get(5, TimeUnit.SECONDS)
                    } catch (_: Exception) {
                        handle.destroyForcibly()
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun unquote(value: String): String {
        if (value.length >= 2) {
            val first = value.first()
            val last = value.last()
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return value.substring(1, value.length - 1)
            }
        }
        return value
    }

    fun isProcessAlive(id: Long): Boolean {
        val svc = serviceRepo.findById(id) ?: return false
        return svc.pid?.let { pid ->
            ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
        } ?: false
    }
}

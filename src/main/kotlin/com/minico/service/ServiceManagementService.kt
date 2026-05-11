package com.minico.service

import com.minico.config.MinicoProperties
import com.minico.domain.ManagedService
import com.minico.domain.ServiceStatus
import com.minico.repository.ManagedServiceRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.io.File
import java.util.concurrent.ConcurrentHashMap

@Service
class ServiceManagementService(
    private val serviceRepo: ManagedServiceRepository,
    private val props: MinicoProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val runningProcesses = ConcurrentHashMap<Long, Process>()

    fun listAll() = serviceRepo.findAll()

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

        val cmd = svc.startCommand.split(" ")
        val pb = ProcessBuilder(cmd)
            .directory(File(svc.workingDir))
            .redirectErrorStream(true)

        svc.envFile?.takeIf { it.isNotBlank() }?.let { envFile ->
            val env = pb.environment()
            File(envFile).readLines()
                .filter { it.contains("=") && !it.startsWith("#") }
                .forEach { line ->
                    val (k, v) = line.split("=", limit = 2)
                    env[k.trim()] = v.trim()
                }
        }

        val logDir = File("${props.logDir}/${svc.name}")
        logDir.mkdirs()
        pb.redirectOutput(File(logDir, "${svc.name}.log"))

        val process = pb.start()
        runningProcesses[id] = process
        val pid = process.pid()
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
        runningProcesses.remove(id)?.let { process ->
            process.descendants().forEach { it.destroy() }
            process.destroy()
            if (!process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
                process.destroyForcibly()
            }
        }
        // Also kill by PID if we have one
        serviceRepo.findById(id)?.pid?.let { pid ->
            try {
                ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
            } catch (_: Exception) {}
        }
    }

    fun isProcessAlive(id: Long): Boolean {
        val process = runningProcesses[id]
        if (process != null) return process.isAlive
        val svc = serviceRepo.findById(id) ?: return false
        return svc.pid?.let { pid ->
            ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
        } ?: false
    }

    fun replaceProcess(id: Long, newProcess: Process) {
        runningProcesses[id] = newProcess
    }
}

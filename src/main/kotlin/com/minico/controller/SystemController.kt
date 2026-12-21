package com.minico.controller

import com.minico.service.BackupOverview
import com.minico.service.BackupService
import com.minico.service.BuildInfo
import com.minico.service.BuildInfoService
import com.minico.service.SelfDeploymentService
import java.lang.management.ManagementFactory
import java.nio.file.FileSystems
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

@RestController
@RequestMapping("/api/system")
class SystemController(
    private val selfDeploymentService: SelfDeploymentService,
    private val buildInfoService: BuildInfoService,
    private val backupService: BackupService,
) {
    @GetMapping("/version")
    fun version(): BuildInfo = buildInfoService.get()

    @GetMapping("/backups")
    fun backups(): BackupOverview = backupService.overview()

    @GetMapping("/stats")
    fun stats(): Map<String, Any> {
        val osBean =
            ManagementFactory.getOperatingSystemMXBean()
                as com.sun.management.OperatingSystemMXBean
        val memBean = ManagementFactory.getMemoryMXBean()
        val heapUsage = memBean.heapMemoryUsage

        val totalPhysical = osBean.totalPhysicalMemorySize
        val freePhysical = osBean.freePhysicalMemorySize
        val usedPhysical = totalPhysical - freePhysical

        val diskRoots =
            FileSystems.getDefault().rootDirectories.map { root ->
                val file = root.toFile()
                mapOf(
                    "path" to root.toString(),
                    "totalBytes" to file.totalSpace,
                    "freeBytes" to file.freeSpace,
                    "usableBytes" to file.usableSpace,
                )
            }

        return mapOf(
            "cpu" to
                mapOf(
                    "availableProcessors" to osBean.availableProcessors,
                    "systemLoadAverage" to osBean.systemLoadAverage,
                    "arch" to osBean.arch,
                    "osName" to osBean.name,
                    "osVersion" to osBean.version,
                ),
            "memory" to
                mapOf(
                    "totalBytes" to totalPhysical,
                    "usedBytes" to usedPhysical,
                    "freeBytes" to freePhysical,
                    "heapUsedBytes" to heapUsage.used,
                    "heapMaxBytes" to heapUsage.max,
                ),
            "disk" to diskRoots,
            "jvm" to
                mapOf(
                    "version" to System.getProperty("java.version"),
                    "uptime" to ManagementFactory.getRuntimeMXBean().uptime,
                    "startTime" to ManagementFactory.getRuntimeMXBean().startTime,
                ),
        )
    }

    @GetMapping("/ports")
    fun ports(): Map<String, Any> =
        try {
            val os = System.getProperty("os.name").lowercase()
            val cmd =
                if (os.contains("mac") || os.contains("darwin")) {
                    listOf("sh", "-c", "lsof -nP -iTCP -sTCP:LISTEN 2>/dev/null | awk 'NR>1 {print $1,$2,$9}'")
                } else {
                    listOf("sh", "-c", "ss -tlnp 2>/dev/null | awk 'NR>1 {print $4,$6}'")
                }
            val process = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            process.waitFor()

            val lines = output.trim().lines().filter { it.isNotBlank() }
            mapOf("ports" to lines)
        } catch (e: Exception) {
            mapOf("ports" to emptyList<String>(), "error" to (e.message ?: "unknown"))
        }

    @PostMapping("/restart")
    fun restart(): Map<String, String> {
        Thread {
            Thread.sleep(300)
            System.exit(0)
        }.also { it.isDaemon = false }.start()
        return mapOf("status" to "restarting")
    }

    @PostMapping("/redeploy")
    fun redeploy(): Map<String, String> = mapOf("deploymentId" to selfDeploymentService.prepare())

    @GetMapping("/redeploy/{deploymentId}/stream", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    fun redeployStream(
        @PathVariable deploymentId: String,
    ): SseEmitter {
        val emitter = SseEmitter(0L)
        selfDeploymentService.stream(deploymentId, emitter)
        return emitter
    }
}

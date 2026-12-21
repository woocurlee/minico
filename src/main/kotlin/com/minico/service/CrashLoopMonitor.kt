package com.minico.service

import com.minico.config.MinicoProperties
import com.minico.domain.Hold
import com.minico.domain.ManagedService
import com.minico.domain.ProcessManager
import com.minico.domain.ServiceStatus
import com.minico.repository.ManagedServiceRepository
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

/**
 * launchd restarts a dead job forever. This stops it after too many unexpected exits in a short time.
 *
 * launchd's own start counter is compared, so exits between two checks are not missed. Deliberate stops
 * and deployments unload the job, which resets that counter, so they never count.
 */
@Service
class CrashLoopMonitor(
    private val serviceRepo: ManagedServiceRepository,
    private val services: ServiceManagementService,
    private val jobs: ServiceJobs,
    private val alerts: MonitoringAlerts,
    private val props: MinicoProperties,
) {
    private class Track(
        val startCount: Int,
        var runs: Int,
    ) {
        val exits = ArrayDeque<Long>()
    }

    private val log = LoggerFactory.getLogger(javaClass)
    private val tracks = HashMap<Long, Track>()
    internal var clock: () -> Long = System::nanoTime

    @Scheduled(fixedDelayString = "\${minico.launchd.check-interval-seconds:5}", timeUnit = TimeUnit.SECONDS)
    @Synchronized
    fun check() {
        serviceRepo.findAll().filter { it.processManager == ProcessManager.LAUNCHD }.forEach { svc ->
            runCatching { services.ifIdle(svc.id) { serviceRepo.findById(svc.id)?.let(::check) } }
                .onFailure { log.error("Crash check failed for {}", svc.name, it) }
        }
    }

    private fun check(svc: ManagedService) {
        if (svc.processManager != ProcessManager.LAUNCHD || svc.switchingTo != null) return
        val job = jobs.find(svc)
        if (job?.pid != svc.pid) serviceRepo.updatePid(svc.id, job?.pid)
        if (job == null) return
        // An earlier stop was interrupted between recording it and unloading the job.
        if (svc.hold != null) return jobs.stop(svc)

        val startCount = services.startCount(svc.id)
        val track =
            tracks[svc.id]?.takeIf { it.startCount == startCount && it.runs <= job.runs }
                // A job this minico started began with run 1. For any other, only count from now on.
                ?: Track(startCount, if (startCount > 0 && tracks[svc.id]?.startCount != startCount) 1 else job.runs)
                    .also { tracks[svc.id] = it }
        val now = clock()
        repeat(job.runs - track.runs) { track.exits.addLast(now) }
        if (job.runs >
            track.runs
        ) {
            log.warn("Service '{}' ended unexpectedly ({}); launchd restarted it", svc.name, job.lastExit)
        }
        track.runs = job.runs
        while (track.exits.isNotEmpty() &&
            now - track.exits.first() > props.launchd.crashWindow.toNanos()
        ) {
            track.exits.removeFirst()
        }
        if (track.exits.size < props.launchd.crashLimit) return

        // Recorded first, so an interruption here can neither revive the service nor alert twice.
        serviceRepo.updateHold(svc.id, Hold.CRASH_LOOP)
        serviceRepo.updateStatus(svc.id, ServiceStatus.ERROR, null)
        tracks.remove(svc.id)
        alerts.send(
            "minico: ${svc.name} [Crash loop] STOPPED — ${track.exits.size} unexpected exits within " +
                "${props.launchd.crashWindow.toMinutes()} min, last: ${job.lastExit ?: "unknown"}. Start it in minico after fixing the cause",
        )
        jobs.stop(svc)
    }
}

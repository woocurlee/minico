package com.minico.service

import com.minico.config.MinicoProperties
import com.minico.domain.ManagedService
import com.minico.domain.ProcessManager
import com.minico.domain.ServiceStatus
import java.net.URI
import java.time.Duration
import org.springframework.stereotype.Component

/** Decides whether a process that was just started works. Used by releases and by [ServiceSwitch]. */
@Component
class StartVerification(
    private val health: HealthCheckService,
    private val jobs: ServiceJobs,
    private val props: MinicoProperties,
) {
    /**
     * Returns once process [pid] itself answers the health check, and throws with the reason if it exits or
     * [limit] passes. Without a health URL it has to stay up for the configured time and listen on its port.
     */
    fun await(
        svc: ManagedService,
        pid: Long,
        limit: Duration = props.deployment.healthTimeout,
    ) {
        val url = svc.healthUrl()
        val since = System.nanoTime()
        var last = "응답 없음"
        val healthy =
            waitUntil(limit.toMillis(), every = 500) {
                val settled = url != null || System.nanoTime() - since >= props.deployment.minUptime.toNanos()
                val problem = if (url != null) probe(svc) else null
                val foreign = if (problem == null) portProblem(svc, pid) else null
                // After the probe, so that an answer never counts for a process that is already gone.
                check(isRunning(svc, pid)) { "프로세스가 정상 확인 전에 종료되었습니다. 서비스 로그를 확인하세요" }
                (problem ?: foreign)?.let { last = it }
                settled && problem == null && foreign == null
            }
        check(healthy) { "${limit.seconds}초 안에 정상 응답을 확인하지 못했습니다 (마지막 결과: $last)" }
    }

    fun isRunning(
        svc: ManagedService,
        pid: Long,
    ) = if (svc.processManager == ProcessManager.LAUNCHD) jobs.find(svc)?.pid == pid else Processes.isAlive(pid)

    private fun probe(svc: ManagedService): String? {
        val (status, reason) = health.probe(svc)
        return if (status == ServiceStatus.RUNNING) {
            null
        } else {
            when (reason) {
                "ConnectException", "HttpConnectTimeoutException" -> "연결할 수 없음"
                "HttpTimeoutException" -> "응답 시간 초과"
                else -> reason
            }
        }
    }

    /** The answer must come from the new process, not from an old or foreign one on the same port. */
    private fun portProblem(
        svc: ManagedService,
        pid: Long,
    ): String? {
        val local =
            svc
                .healthUrl()
                ?.let(URI::create)
                ?.takeIf { it.host in LOOPBACK }
                ?.let {
                    if (it.port > 0) {
                        it.port
                    } else if (it.scheme == "https") {
                        443
                    } else {
                        80
                    }
                }
        for (port in setOfNotNull(svc.port, local)) {
            val listeners = Processes.listeners(port)
            if (listeners.isEmpty()) return "포트 ${port}에서 대기하는 프로세스가 없음"
            val foreign = listeners.filterNot { it.pid != null && Processes.isSameOrDescendant(it.pid, pid) }
            if (foreign.isNotEmpty()) return "포트 ${port}을(를) 다른 프로세스가 사용 중: ${foreign.distinct().joinToString()}"
        }
        return null
    }

    private companion object {
        val LOOPBACK = setOf("localhost", "127.0.0.1", "[::1]")
    }
}

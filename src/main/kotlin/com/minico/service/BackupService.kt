package com.minico.service

import com.minico.config.MinicoProperties
import jakarta.annotation.PreDestroy
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service

data class BackupStatus(
    val name: String,
    val state: String,
    val lastSuccessAt: Long?,
    val sizeBytes: Long?,
    val reason: String?,
)

data class BackupOverview(
    val enabled: Boolean,
    val backups: List<BackupStatus>,
)

/**
 * Backs up each configured database once a day. A backup is due when there is none since the last
 * 03:30, which also covers a minico or a Mac that was off then. Dumps run on their own thread, so a
 * hanging one delays neither the health checks nor the overdue alert.
 */
@Service
class BackupService(
    private val props: MinicoProperties,
    private val jdbc: JdbcTemplate,
    private val alerts: MonitoringAlerts,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "backup").apply { isDaemon = true } }
    private val files by lazy { BackupFiles(props.backup.dir) }
    private val sources = if (props.backup.enabled) configuredSources() else emptyList()
    private val lastFailure = ConcurrentHashMap<String, Instant>()
    private val watchedSince by lazy { clock.instant() }

    @Volatile private var runningSince: Instant? = null

    @Volatile private var closing = false
    internal var clock: Clock = Clock.systemUTC()

    /** The delay after startup gives Docker time to start when the Mac was rebooted. */
    @Scheduled(initialDelay = 120, fixedDelay = 60, timeUnit = TimeUnit.SECONDS)
    fun tick() {
        val now = clock.instant()
        watchedSince
        val running = runningSince
        if (running == null) {
            val due = sources.filter { isDue(it, now) }
            if (due.isNotEmpty()) {
                runningSince = now
                worker.execute {
                    try {
                        run(due)
                    } catch (e: Exception) {
                        log.error("Backup run failed: {}", e.javaClass.simpleName)
                    } finally {
                        runningSince = null
                    }
                }
                return
            }
        }
        // A run reports its own result, unless it should have ended long ago.
        if (running == null || now > running + props.backup.timeout.multipliedBy(2)) {
            sources.forEach { source ->
                val latest = files.list(source, now).firstOrNull()?.time
                if (now >
                    (latest ?: watchedSince) + OVERDUE
                ) {
                    problem(source, "No good backup for more than 26 hours", overdue = true)
                }
            }
        }
    }

    fun overview(): BackupOverview {
        val now = clock.instant()
        val problems =
            jdbc
                .query("SELECT name, reason FROM backup_problems") { rs, _ ->
                    rs.getString(1) to
                        rs.getString(2)
                }.toMap()
        return BackupOverview(
            props.backup.enabled,
            sources.map { source ->
                val latest = files.list(source, now).firstOrNull()
                val reason = problems[source.name]
                val state =
                    when {
                        reason != null -> "FAILED"
                        latest == null -> "PENDING"
                        else -> "OK"
                    }
                BackupStatus(source.name, state, latest?.time?.toEpochMilli(), latest?.size, reason)
            },
        )
    }

    /** Does not wait for a dump: an unfinished one leaves no backup and is repeated after startup. */
    @PreDestroy
    fun close() {
        closing = true
        worker.shutdownNow()
        worker.awaitTermination(5, TimeUnit.SECONDS)
    }

    private fun isDue(
        source: BackupSource,
        now: Instant,
    ): Boolean {
        val today = now.atZone(BackupFiles.ZONE).with(DAILY_AT)
        val lastSlot = (if (today.toInstant() > now) today.minusDays(1) else today).toInstant()
        val latest = files.list(source, now).firstOrNull()?.time
        val failed = lastFailure[source.name]
        return (latest == null || latest < lastSlot) && (failed == null || now >= failed + RETRY)
    }

    private fun run(due: List<BackupSource>) {
        try {
            val ran = files.withLock { due.forEach(::backUp) }
            if (!ran) log.warn("Another process is writing backups, trying again later")
        } catch (e: Exception) {
            due.forEach { failed(it, e) }
        }
    }

    private fun backUp(source: BackupSource) {
        if (closing) return
        try {
            files.store(source, clock.instant())
        } catch (e: Exception) {
            return failed(source, e)
        }
        log.info("Backup of {} succeeded", source.name)
        lastFailure.remove(source.name)
        runCatching { files.removeExpired(source, clock.instant()) }
            .onFailure { log.warn("Expired backups of {} not removed: {}", source.name, it.javaClass.simpleName) }
        if (jdbc.update("DELETE FROM backup_problems WHERE name=?", source.name) > 0) {
            alerts.send("minico: ${source.name} backup RECOVERED")
        }
    }

    private fun failed(
        source: BackupSource,
        error: Exception,
    ) {
        if (closing) return
        lastFailure[source.name] = clock.instant()
        problem(source, (error as? BackupException)?.message ?: "Backup failed: ${error.javaClass.simpleName}")
    }

    /** The stored row makes this one alert until the recovery, across restarts too. */
    private fun problem(
        source: BackupSource,
        reason: String,
        overdue: Boolean = false,
    ) {
        val isNew =
            jdbc.update("INSERT OR IGNORE INTO backup_problems(name,reason) VALUES(?,?)", source.name, reason) > 0
        if (isNew) {
            alerts.send("minico: ${source.name} backup FAILED — $reason")
        } else if (!overdue) {
            jdbc.update("UPDATE backup_problems SET reason=? WHERE name=?", reason, source.name)
        }
        if (isNew || !overdue) log.error("Backup of {}: {}", source.name, reason)
    }

    private fun configuredSources(): List<BackupSource> {
        val config = props.backup
        val mongo =
            config.mongoDatabase
                .takeIf { it.isNotBlank() && config.mongoContainer.isNotBlank() }
                ?.let { MongoBackup(it, config.mongoContainer, config.dockerCommand, config.timeout) }
        val all = listOfNotNull(mongo) + config.sqlite.map { (name, path) -> SqliteBackup(name, path) }
        // A broken entry must not stop minico from starting.
        val (valid, invalid) = all.partition { it.name.matches(Regex("[A-Za-z0-9_-]+")) }
        if (invalid.isNotEmpty() || valid.isEmpty()) log.error("Backup settings are incomplete or have an invalid name")
        return valid.distinctBy { it.name }
    }

    companion object {
        val DAILY_AT: LocalTime = LocalTime.of(3, 30)
        val RETRY: Duration = Duration.ofHours(1)
        val OVERDUE: Duration = Duration.ofHours(26)
    }
}

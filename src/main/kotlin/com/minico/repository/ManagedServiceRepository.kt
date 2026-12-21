package com.minico.repository

import com.minico.domain.BuildTool
import com.minico.domain.Hold
import com.minico.domain.ManagedService
import com.minico.domain.ProcessManager
import com.minico.domain.ServiceStatus
import java.sql.Statement
import org.springframework.context.annotation.DependsOn
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.support.GeneratedKeyHolder
import org.springframework.stereotype.Repository

@Repository
@DependsOn("schemaMigrationRunner")
class ManagedServiceRepository(
    private val jdbc: JdbcTemplate,
) {
    private val rowMapper =
        RowMapper { rs, _ ->
            ManagedService(
                id = rs.getLong("id"),
                name = rs.getString("name"),
                displayName = rs.getString("display_name"),
                description = rs.getString("description"),
                port = rs.getObject("port") as? Int,
                workingDir = rs.getString("working_dir"),
                startCommand = rs.getString("start_command"),
                buildTool = BuildTool.valueOf(rs.getString("build_tool") ?: "GRADLE"),
                jarPath = rs.getString("jar_path"),
                gitRepo = rs.getString("git_repo"),
                branch = rs.getString("branch") ?: "main",
                healthCheckUrl = rs.getString("health_check_url"),
                envFile = rs.getString("env_file"),
                status = ServiceStatus.valueOf(rs.getString("status") ?: "UNKNOWN"),
                pid = (rs.getObject("pid") as? Number)?.toLong(),
                enabled = rs.getInt("enabled") == 1,
                whitelisted = rs.getInt("whitelisted") == 1,
                processManager = ProcessManager.valueOf(rs.getString("process_manager") ?: "NOHUP"),
                hold = rs.getString("hold")?.let(Hold::valueOf),
                switchingTo = rs.getString("switching_to")?.let(ProcessManager::valueOf),
                createdAt = rs.getString("created_at"),
                updatedAt = rs.getString("updated_at"),
            )
        }

    fun findAll(): List<ManagedService> = jdbc.query("SELECT * FROM managed_services ORDER BY display_name", rowMapper)

    fun findById(id: Long): ManagedService? =
        jdbc.query("SELECT * FROM managed_services WHERE id = ?", rowMapper, id).firstOrNull()

    fun findByName(name: String): ManagedService? =
        jdbc.query("SELECT * FROM managed_services WHERE name = ?", rowMapper, name).firstOrNull()

    fun save(service: ManagedService): ManagedService {
        val keyHolder = GeneratedKeyHolder()
        jdbc.update({ conn ->
            conn
                .prepareStatement(
                    """INSERT INTO managed_services
                   (name, display_name, description, port, working_dir, start_command, build_tool,
                    jar_path, git_repo, branch, health_check_url, env_file, enabled, whitelisted)
                   VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                    Statement.RETURN_GENERATED_KEYS,
                ).apply {
                    setString(1, service.name)
                    setString(2, service.displayName)
                    setString(3, service.description)
                    setObject(4, service.port)
                    setString(5, service.workingDir)
                    setString(6, service.startCommand)
                    setString(7, service.buildTool.name)
                    setString(8, service.jarPath)
                    setString(9, service.gitRepo)
                    setString(10, service.branch)
                    setString(11, service.healthCheckUrl)
                    setString(12, service.envFile)
                    setInt(13, if (service.enabled) 1 else 0)
                    setInt(14, if (service.whitelisted) 1 else 0)
                }
        }, keyHolder)
        return service.copy(id = keyHolder.key!!.toLong())
    }

    fun update(service: ManagedService) {
        jdbc.update(
            """UPDATE managed_services SET
               display_name=?, description=?, port=?, working_dir=?, start_command=?, build_tool=?,
               jar_path=?, git_repo=?, branch=?, health_check_url=?, env_file=?,
               enabled=?, whitelisted=?, updated_at=datetime('now')
               WHERE id=?""",
            service.displayName,
            service.description,
            service.port,
            service.workingDir,
            service.startCommand,
            service.buildTool.name,
            service.jarPath,
            service.gitRepo,
            service.branch,
            service.healthCheckUrl,
            service.envFile,
            if (service.enabled) 1 else 0,
            if (service.whitelisted) 1 else 0,
            service.id,
        )
    }

    fun updateStatus(
        id: Long,
        status: ServiceStatus,
        pid: Long? = null,
    ) {
        jdbc.update(
            "UPDATE managed_services SET status=?, pid=?, updated_at=datetime('now') WHERE id=?",
            status.name,
            pid,
            id,
        )
    }

    fun updatePid(
        id: Long,
        pid: Long?,
    ) {
        jdbc.update("UPDATE managed_services SET pid=? WHERE id=?", pid, id)
    }

    fun updateHold(
        id: Long,
        hold: Hold?,
    ) {
        jdbc.update("UPDATE managed_services SET hold=? WHERE id=?", hold?.name, id)
    }

    fun beginSwitch(
        id: Long,
        target: ProcessManager,
    ) {
        jdbc.update("UPDATE managed_services SET switching_to=? WHERE id=?", target.name, id)
    }

    fun finishSwitch(
        id: Long,
        manager: ProcessManager,
    ) {
        jdbc.update("UPDATE managed_services SET process_manager=?, switching_to=NULL WHERE id=?", manager.name, id)
    }

    fun updateJarPath(
        id: Long,
        jarPath: String?,
    ) {
        jdbc.update(
            "UPDATE managed_services SET jar_path=?, updated_at=datetime('now') WHERE id=?",
            jarPath,
            id,
        )
    }

    fun delete(id: Long) {
        jdbc.update("DELETE FROM managed_services WHERE id=?", id)
    }
}

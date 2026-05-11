package com.minico.repository

import com.minico.domain.DeploymentHistory
import com.minico.domain.DeploymentStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.support.GeneratedKeyHolder
import org.springframework.stereotype.Repository
import java.sql.Statement

@Repository
class DeploymentRepository(private val jdbc: JdbcTemplate) {

    private val rowMapper = RowMapper { rs, _ ->
        DeploymentHistory(
            id = rs.getLong("id"),
            serviceId = rs.getLong("service_id"),
            commitHash = rs.getString("commit_hash"),
            branch = rs.getString("branch") ?: "main",
            status = DeploymentStatus.valueOf(rs.getString("status")),
            triggeredBy = rs.getString("triggered_by") ?: "manual",
            startedAt = rs.getString("started_at"),
            finishedAt = rs.getString("finished_at"),
            errorMessage = rs.getString("error_message"),
            previousJarPath = rs.getString("previous_jar_path"),
            jarPath = rs.getString("jar_path"),
        )
    }

    fun findByServiceId(serviceId: Long, limit: Int = 20): List<DeploymentHistory> =
        jdbc.query(
            "SELECT * FROM deployment_history WHERE service_id=? ORDER BY started_at DESC LIMIT ?",
            rowMapper, serviceId, limit
        )

    fun findById(id: Long): DeploymentHistory? =
        jdbc.query("SELECT * FROM deployment_history WHERE id=?", rowMapper, id).firstOrNull()

    fun findLastSuccessful(serviceId: Long): DeploymentHistory? =
        jdbc.query(
            "SELECT * FROM deployment_history WHERE service_id=? AND status='SUCCESS' ORDER BY started_at DESC LIMIT 1",
            rowMapper, serviceId
        ).firstOrNull()

    fun save(deployment: DeploymentHistory): DeploymentHistory {
        val keyHolder = GeneratedKeyHolder()
        jdbc.update({ conn ->
            conn.prepareStatement(
                """INSERT INTO deployment_history
                   (service_id, commit_hash, branch, status, triggered_by, previous_jar_path, jar_path)
                   VALUES (?,?,?,?,?,?,?)""",
                Statement.RETURN_GENERATED_KEYS
            ).apply {
                setLong(1, deployment.serviceId)
                setString(2, deployment.commitHash)
                setString(3, deployment.branch)
                setString(4, deployment.status.name)
                setString(5, deployment.triggeredBy)
                setString(6, deployment.previousJarPath)
                setString(7, deployment.jarPath)
            }
        }, keyHolder)
        return deployment.copy(id = keyHolder.key!!.toLong())
    }

    fun updateStatus(id: Long, status: DeploymentStatus, errorMessage: String? = null, jarPath: String? = null) {
        jdbc.update(
            """UPDATE deployment_history SET status=?, error_message=?, jar_path=COALESCE(?,jar_path),
               finished_at=CASE WHEN ?!='RUNNING' THEN datetime('now') ELSE finished_at END
               WHERE id=?""",
            status.name, errorMessage, jarPath, status.name, id
        )
    }
}

package com.minico.config

import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

// schema.sql only runs CREATE TABLE IF NOT EXISTS, so columns added after the
// initial release need to be backfilled here for databases created before them.
// Runs before the repository exists, because scheduled tasks start before any CommandLineRunner.
@Component
class SchemaMigrationRunner(
    private val jdbc: JdbcTemplate,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @PostConstruct
    fun migrate() {
        addMissing(
            "managed_services",
            "build_tool" to "TEXT DEFAULT 'GRADLE'",
            "process_manager" to "TEXT DEFAULT 'NOHUP'",
            "hold" to "TEXT",
            "switching_to" to "TEXT",
        )
        addMissing("deployment_history", "stage" to "TEXT")
    }

    private fun addMissing(
        table: String,
        vararg columns: Pair<String, String>,
    ) {
        val existing = jdbc.queryForList("PRAGMA table_info($table)").map { it["name"] as String }
        for ((name, type) in columns) {
            if (existing.isNotEmpty() && name !in existing) {
                log.info("Migrating {}: adding {} column", table, name)
                jdbc.execute("ALTER TABLE $table ADD COLUMN $name $type")
            }
        }
    }
}

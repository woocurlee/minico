package com.minico.config

import org.slf4j.LoggerFactory
import org.springframework.boot.CommandLineRunner
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component

// schema.sql only runs CREATE TABLE IF NOT EXISTS, so columns added after the
// initial release need to be backfilled here for databases created before them.
@Component
class SchemaMigrationRunner(private val jdbc: JdbcTemplate) : CommandLineRunner {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun run(vararg args: String?) {
        val columns = jdbc.queryForList("PRAGMA table_info(managed_services)")
            .map { it["name"] as String }
        if ("build_tool" !in columns) {
            log.info("Migrating managed_services: adding build_tool column")
            jdbc.execute("ALTER TABLE managed_services ADD COLUMN build_tool TEXT DEFAULT 'GRADLE'")
        }
    }
}

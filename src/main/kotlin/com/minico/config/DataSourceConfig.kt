package com.minico.config

import java.io.File
import javax.sql.DataSource
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.jdbc.DataSourceBuilder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.JdbcTemplate

@Configuration
class DataSourceConfig {
    @Value("\${minico.data-dir:./data}")
    private lateinit var dataDir: String

    @Bean
    fun dataSource(): DataSource {
        File(dataDir).mkdirs()
        val ds =
            DataSourceBuilder
                .create()
                .driverClassName("org.sqlite.JDBC")
                .url("jdbc:sqlite:$dataDir/minico.db")
                .build()
        // Enable WAL mode for concurrent read/write
        ds.connection.use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("PRAGMA journal_mode=WAL")
                stmt.execute("PRAGMA synchronous=NORMAL")
                stmt.execute("PRAGMA foreign_keys=ON")
            }
        }
        return ds
    }

    @Bean
    fun jdbcTemplate(dataSource: DataSource) = JdbcTemplate(dataSource)
}

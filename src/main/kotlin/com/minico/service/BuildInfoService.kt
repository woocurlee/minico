package com.minico.service

import com.minico.config.MinicoProperties
import java.io.File
import java.util.Properties
import org.springframework.stereotype.Service

data class BuildInfo(
    val version: String,
    val commitSha: String,
    val branch: String,
    val buildTime: String,
    val expectedCommitSha: String,
    val latest: Boolean?,
)

@Service
class BuildInfoService(
    private val props: MinicoProperties,
) {
    private val buildProperties = loadBuildProperties()

    fun get(): BuildInfo {
        val commitSha = buildProperties.getProperty("commitSha", UNKNOWN)
        val expectedCommitSha = expectedCommitSha()
        val latest =
            if (commitSha == UNKNOWN || expectedCommitSha == UNKNOWN) {
                null
            } else {
                commitSha == expectedCommitSha
            }

        return BuildInfo(
            version = buildProperties.getProperty("version", UNKNOWN),
            commitSha = commitSha,
            branch = buildProperties.getProperty("branch", UNKNOWN),
            buildTime = buildProperties.getProperty("buildTime", UNKNOWN),
            expectedCommitSha = expectedCommitSha,
            latest = latest,
        )
    }

    private fun expectedCommitSha(): String =
        try {
            val workingDir = File(props.selfDeployment.workingDir).canonicalFile
            val process =
                ProcessBuilder("git", "rev-parse", "origin/${props.selfDeployment.branch}")
                    .directory(workingDir)
                    .redirectErrorStream(true)
                    .start()
            val value =
                process.inputStream
                    .bufferedReader()
                    .readText()
                    .trim()
            if (process.waitFor() == 0 && value.isNotBlank()) value else UNKNOWN
        } catch (_: Exception) {
            UNKNOWN
        }

    private fun loadBuildProperties(): Properties {
        val properties = Properties()
        BuildInfoService::class.java.classLoader
            .getResourceAsStream(BUILD_INFO_RESOURCE)
            ?.use(properties::load)
        return properties
    }

    private companion object {
        const val BUILD_INFO_RESOURCE = "META-INF/minico-build.properties"
        const val UNKNOWN = "unknown"
    }
}

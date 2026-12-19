package com.minico.domain

data class ManagedService(
    val id: Long = 0,
    val name: String,
    val displayName: String,
    val description: String? = null,
    val port: Int? = null,
    val workingDir: String,
    val startCommand: String,
    val buildTool: BuildTool = BuildTool.GRADLE,
    val jarPath: String? = null,
    val gitRepo: String? = null,
    val branch: String = "main",
    val healthCheckUrl: String? = null,
    val envFile: String? = null,
    val status: ServiceStatus = ServiceStatus.UNKNOWN,
    val pid: Long? = null,
    val enabled: Boolean = true,
    val whitelisted: Boolean = true,
    val processManager: ProcessManager = ProcessManager.NOHUP,
    /** Why minico must not start the service by itself. Cleared by the next successful start. */
    val hold: Hold? = null,
    /** Set while a switch to another process manager is unfinished. */
    val switchingTo: ProcessManager? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
)

enum class ServiceStatus { RUNNING, STOPPED, UNKNOWN, STARTING, ERROR }

enum class BuildTool { GRADLE, NPM }

/** NOHUP: a child of minico that ends with it. LAUNCHD: a job of its own that does not. */
enum class ProcessManager { NOHUP, LAUNCHD }

enum class Hold { STOPPED, CRASH_LOOP }

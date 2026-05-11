package com.minico.domain

data class DeploymentHistory(
    val id: Long = 0,
    val serviceId: Long,
    val commitHash: String? = null,
    val branch: String = "main",
    val status: DeploymentStatus = DeploymentStatus.PENDING,
    val triggeredBy: String = "manual",
    val startedAt: String? = null,
    val finishedAt: String? = null,
    val errorMessage: String? = null,
    val previousJarPath: String? = null,
    val jarPath: String? = null,
)

enum class DeploymentStatus { PENDING, RUNNING, SUCCESS, FAILED, ROLLED_BACK }

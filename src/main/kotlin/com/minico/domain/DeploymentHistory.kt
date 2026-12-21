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
    val stage: ReleaseStage? = null,
)

enum class DeploymentStatus { PENDING, RUNNING, SUCCESS, FAILED, ROLLED_BACK }

/**
 * While a release is RUNNING: how far it got, so that minico can clean up if it dies in between.
 * For a FAILED one: what became of the service. Null for successful releases and for rows of older versions.
 */
enum class ReleaseStage {
    /** Files may be changing, but the old process has not been touched. */
    PREPARING,

    /** The old process is being replaced. */
    REPLACING,

    /** The previous version ran on without interruption. */
    KEPT,

    /** The previous version was started again and passed its check. */
    RESTORED,

    /** The service was not running before the release and is not running now. */
    STOPPED,

    /** The service did not become healthy again. */
    DOWN,
}

package com.minico.config

import java.time.Duration
import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties(prefix = "minico")
class MinicoProperties {
    var dataDir: String = "./data"
    var logDir: String = "./logs"
    var releasesDir: String = "./releases"
    var nginxLogs: Map<String, String> = emptyMap()
    var serviceWhitelistEnabled: Boolean = true
    var logRetentionDays: Int = 30
    var healthCheck: HealthCheckProps = HealthCheckProps()
    var deployment: DeploymentProps = DeploymentProps()
    var launchd: LaunchdProps = LaunchdProps()
    var slack: SlackProps = SlackProps()
    var email: EmailProps = EmailProps()
    var selfDeployment: SelfDeploymentProps = SelfDeploymentProps()
    var auth: AuthProps = AuthProps()
    var backup: BackupProps = BackupProps()

    class BackupProps {
        var enabled: Boolean = false
        var dir: String = ""
        var timeout: Duration = Duration.ofMinutes(10)
        var dockerCommand: String = "docker"
        var mongoContainer: String = ""
        var mongoDatabase: String = ""

        /** Backup name to SQLite file. */
        var sqlite: Map<String, String> = emptyMap()
    }

    class AuthProps {
        var passwordFile: String = ""
        var botTokenFile: String = ""
        var botServiceIds: Set<Long> = emptySet()
        var sessionIdle: Duration = Duration.ofHours(2)
        var sessionMax: Duration = Duration.ofHours(24)
    }

    class HealthCheckProps {
        var intervalSeconds: Long = 60

        /** A failure alerts only if the endpoint still fails this much later. */
        var confirmAfter: Duration = Duration.ofSeconds(30)

        /** The same for public URLs, which also fail whenever this Mac briefly loses its own connection. */
        var publicConfirmAfter: Duration = Duration.ofSeconds(180)
        var publicUrls: Map<String, String> = emptyMap()
    }

    class DeploymentProps {
        /** Time for a started process to pass its health check; applies again to the restored version. */
        var healthTimeout: Duration = Duration.ofMinutes(2)

        /** Without a health URL, the process must stay up this long instead. */
        var minUptime: Duration = Duration.ofSeconds(10)
    }

    class SlackProps {
        var enabled: Boolean = false
        var webhookUrl: String = ""
        var webhookFile: String = ""
    }

    class EmailProps {
        var enabled: Boolean = false
        var host: String = ""
        var port: Int = 465
        var ssl: Boolean = true
        var username: String = ""
        var passwordFile: String = ""
        var from: String = ""
        var to: String = ""
    }

    class SelfDeploymentProps {
        var workingDir: String = "."
        var branch: String = "main"
        var jarPath: String = ""
    }

    class LaunchdProps {
        var labelPrefix: String = "com.woocurlee.minico.service."
        var agentsDir: String = System.getProperty("user.home") + "/Library/LaunchAgents"
        var restartThrottle: Duration = Duration.ofSeconds(10)
        var exitTimeout: Duration = Duration.ofSeconds(30)
        var crashLimit: Int = 5
        var crashWindow: Duration = Duration.ofMinutes(10)
        var switchTimeout: Duration = Duration.ofMinutes(2)
        var startGrace: Duration = Duration.ofMinutes(2)
    }
}

package com.minico.config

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
    var slack: SlackProps = SlackProps()

    class HealthCheckProps {
        var intervalSeconds: Long = 30
    }

    class SlackProps {
        var enabled: Boolean = false
        var webhookUrl: String = ""
    }
}

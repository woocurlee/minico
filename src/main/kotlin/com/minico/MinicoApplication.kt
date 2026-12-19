package com.minico

import com.minico.config.MinicoProperties
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.scheduling.annotation.EnableScheduling

// Without the exclusion Spring would create a default user and log its password.
@SpringBootApplication(exclude = [UserDetailsServiceAutoConfiguration::class])
@EnableScheduling
@EnableConfigurationProperties(MinicoProperties::class)
class MinicoApplication

fun main(args: Array<String>) {
    runApplication<MinicoApplication>(*args)
}

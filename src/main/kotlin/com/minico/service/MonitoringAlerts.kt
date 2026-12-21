package com.minico.service

import com.minico.config.MinicoProperties
import jakarta.annotation.PreDestroy
import jakarta.mail.Message
import jakarta.mail.Session
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import java.io.File
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.Properties
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.eclipse.angus.mail.smtp.SMTPTransport
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service

/**
 * Hands each event to every channel once. Each channel has its own single thread, so events stay
 * in order within a channel and a slow channel delays neither the other one nor the probes.
 */
@Service
class MonitoringAlerts(
    private val slack: MonitoringSlack,
    private val email: MonitoringEmail,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val slackWorker = worker("slack-alerts")
    private val emailWorker = worker("email-alerts")

    fun send(message: String) {
        dispatch(slackWorker, "Slack") { slack.send(message) }
        dispatch(emailWorker, "Email") { email.send(message) }
    }

    /** Lets alerts that are already queued finish, within launchd's 20s exit limit. */
    @PreDestroy
    fun close() {
        val workers = listOf(slackWorker, emailWorker)
        workers.forEach { it.shutdown() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        workers.forEach { it.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) }
    }

    private fun dispatch(
        worker: ExecutorService,
        channel: String,
        deliver: () -> Boolean,
    ) {
        try {
            worker.execute {
                runCatching(deliver).onFailure { log.error("{} alert failed: {}", channel, it.javaClass.simpleName) }
            }
        } catch (e: Exception) {
            log.error("{} alert not queued: {}", channel, e.javaClass.simpleName)
        }
    }

    private fun worker(name: String) =
        Executors.newSingleThreadExecutor { task -> Thread(task, name).apply { isDaemon = true } }
}

@Service
class MonitoringEmail(
    private val props: MinicoProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    init {
        if (props.email.enabled) {
            log.info("Email monitoring enabled, password file readable={}", File(props.email.passwordFile).canRead())
        }
    }

    /** Makes a single attempt. Never retries, because a lost reply may hide an accepted message. */
    fun send(message: String): Boolean {
        val config = props.email
        if (!config.enabled) {
            log.debug("Email disabled")
            return false
        }
        val required =
            mapOf(
                "host" to config.host,
                "username" to config.username,
                "from" to config.from,
                "to" to config.to,
                "password-file" to config.passwordFile,
            )
        val missing = required.filterValues { it.isBlank() }.keys
        if (missing.isNotEmpty()) {
            log.error("Email not sent, missing minico.email settings: {}", missing)
            return false
        }
        return try {
            val password = File(config.passwordFile).readText().trim()
            require(password.isNotEmpty()) { "Password file is empty" }
            val session = Session.getInstance(smtpProperties())
            val mail =
                MimeMessage(session).apply {
                    setFrom(InternetAddress(config.from, true))
                    setRecipients(Message.RecipientType.TO, InternetAddress.parse(config.to, true))
                    setSubject(message.replace(Regex("\\s+"), " "), "UTF-8")
                    val time = OffsetDateTime.now().truncatedTo(ChronoUnit.SECONDS)
                    setText("$message\n\nTime: ${DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(time)}\n", "UTF-8")
                    sentDate = Date()
                    saveChanges()
                }
            val transport = session.getTransport("smtp") as SMTPTransport
            try {
                transport.connect(config.host, config.port, config.username, password)
                transport.sendMessage(mail, mail.allRecipients)
                log.info("Email accepted: {}", transport.lastServerResponse?.trim())
            } finally {
                // The message is already accepted or failed here; a QUIT error must not change that.
                runCatching { transport.close() }
            }
            true
        } catch (e: Exception) {
            log.error("Email acceptance unconfirmed: {}", describe(e))
            false
        }
    }

    protected fun smtpProperties() =
        Properties().apply {
            put("mail.smtp.auth", "true")
            // TLS is always required: either from the first byte (465) or through STARTTLS (587).
            put("mail.smtp.ssl.enable", props.email.ssl.toString())
            put("mail.smtp.starttls.enable", (!props.email.ssl).toString())
            put("mail.smtp.starttls.required", (!props.email.ssl).toString())
            put("mail.smtp.ssl.checkserveridentity", "true")
            put("mail.smtp.connectiontimeout", "5000")
            put("mail.smtp.timeout", "10000")
            put("mail.smtp.writetimeout", "10000")
            put("mail.smtp.localhost", "localhost")
        }

    /** Exception types and SMTP reply codes only: a server may echo credentials in its reply text. */
    private fun describe(error: Throwable): String =
        generateSequence(error) { e ->
            ((e as? jakarta.mail.MessagingException)?.nextException ?: e.cause)?.takeIf { it !== e }
        }.take(5).joinToString(" <- ") { e ->
            val code = Regex("^\\s*([45]\\d\\d)\\b").find(e.message.orEmpty())?.groupValues?.get(1)
            e.javaClass.simpleName + if (code != null) " (SMTP $code)" else ""
        }
}

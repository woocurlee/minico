package com.minico

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.minico.config.MinicoProperties
import com.minico.repository.ManagedServiceRepository
import com.minico.service.HealthCheckService
import com.minico.service.HealthResult
import com.minico.service.MonitoringAlerts
import com.minico.service.MonitoringEmail
import com.minico.service.MonitoringSlack
import com.sun.net.httpserver.HttpServer
import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.Base64
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.system.measureTimeMillis
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler

/** Everything here talks to loopback servers only. */
class MonitoringEmailTest {
    private val password = "test-only-password"
    private val slackMessages = LinkedBlockingQueue<String>()
    private val healthCode = AtomicInteger(503)
    private val releaseSlack = CountDownLatch(1)
    private val logs = ListAppender<ILoggingEvent>()
    private val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val httpThreads = Executors.newCachedThreadPool()
    private val db = SingleConnectionDataSource("jdbc:sqlite::memory:", true)
    private val jdbc = JdbcTemplate(db)
    private val timer = ThreadPoolTaskScheduler()
    private val mapper = jacksonObjectMapper()
    private val config = MinicoProperties()
    private val closeables = mutableListOf<() -> Unit>()
    private lateinit var monitor: HealthCheckService

    @BeforeEach
    fun setUp(
        @TempDir dir: File,
    ) {
        http.executor = httpThreads
        http.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            if (path.startsWith("/hook")) slackMessages.add(exchange.requestBody.bufferedReader().readText())
            if (path == "/hook-hangs") releaseSlack.await()
            val body = if (path.startsWith("/hook")) "ok" else """{"status":"UP"}"""
            exchange.sendResponseHeaders(if (path == "/health") healthCode.get() else 200, body.length.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
        }
        http.start()
        timer.initialize()
        ResourceDatabasePopulator(ClassPathResource("schema.sql")).execute(db)
        jdbc.update(
            """INSERT INTO managed_services(name,display_name,working_dir,start_command,health_check_url)
            VALUES('demo','Demo','.','unused',?)""",
            url("/health"),
        )
        config.slack.enabled = true
        config.slack.webhookUrl = url("/hook")
        config.email.apply {
            enabled = true
            host = "localhost"
            username = "admin@example.test"
            from = "alerts@example.test"
            to = "owner@example.test"
            passwordFile = File(dir, "password").apply { writeText("  $password\n\n") }.path
        }
        logs.start()
        appLogger().addAppender(logs)
    }

    @AfterEach
    fun tearDown() {
        releaseSlack.countDown()
        closeables.reversed().forEach { it() }
        appLogger().detachAppender(logs)
        timer.shutdown()
        http.stop(0)
        httpThreads.shutdownNow()
        db.destroy()
        assertFalse(
            logs.list.any { event ->
                password in event.formattedMessage || event.throwableProxy?.message?.contains(password) == true
            },
            "password must never be logged",
        )
    }

    @Test
    fun outageAndRecoveryAreEachMailedOnceAlongsideSlack() {
        val smtp = smtp()
        startMonitor()
        failedFor(31_000)
        repeat(3) { monitor.checkAll() }
        val outage = smtp.mail()
        assertEquals("minico: demo [Local] DOWN — HTTP 503", outage.subject)
        assertEquals("alerts@example.test", outage.from.single().toString())
        assertEquals("owner@example.test", outage.allRecipients.single().toString())
        assertTrue(outage.content.toString().contains("DOWN — HTTP 503"))
        assertTrue(slack().contains("[Local] DOWN — HTTP 503"))

        healthCode.set(200)
        repeat(3) { monitor.checkAll() }
        assertTrue(smtp.mail().subject.startsWith("minico: demo [Local] RECOVERED after 3"))
        assertTrue(slack().contains("[Local] RECOVERED after 3"))

        assertNull(smtp.messages.poll(500, TimeUnit.MILLISECONDS))
        assertNull(slackMessages.poll())
        assertEquals(listOf("admin@example.test:$password"), smtp.logins.distinct())
        assertTrue(smtp.commands.contains("MAIL FROM:<alerts@example.test>"))
    }

    @Test
    fun implicitTlsDelivers() {
        val smtp = smtp(ssl = true)
        assertTrue(TrustingEmail(config).send("TLS"))
        assertEquals("TLS", smtp.mail().subject)
    }

    @Test
    fun smtpFailuresDoNotAffectSlack() {
        val smtp = smtp(authReply = "535 Authentication Failed for $password")
        startMonitor()
        failedFor(31_000)
        monitor.checkAll()
        assertTrue(slack().contains("DOWN"))
        awaitLog("AuthenticationFailedException (SMTP 535)")
        assertEquals(1, smtp.logins.size)

        config.email.passwordFile = "/nonexistent/password"
        healthCode.set(200)
        monitor.checkAll()
        assertTrue(slack().contains("RECOVERED"))
        awaitLog("FileNotFoundException")

        config.email.host = ""
        healthCode.set(503)
        failedFor(31_000)
        monitor.checkAll()
        assertTrue(slack().contains("DOWN"))
        awaitLog("missing minico.email settings: [host]")
        assertTrue(smtp.messages.isEmpty())
    }

    @Test
    fun hangingSmtpTimesOutWithoutDelayingSlackOrProbes() {
        val smtp = smtp(silent = true)
        startMonitor()
        failedFor(31_000)
        assertTrue(measureTimeMillis { monitor.checkAll() } < 3_000)
        assertTrue(slack().contains("DOWN"))
        healthCode.set(200)
        assertTrue(measureTimeMillis { monitor.checkAll() } < 3_000)
        assertTrue(slack().contains("RECOVERED"))
        awaitLog("Email acceptance unconfirmed", 15)
        assertTrue(smtp.messages.isEmpty())
    }

    @Test
    fun hangingSlackDoesNotDelayEmailOrProbes() {
        val smtp = smtp()
        config.slack.webhookUrl = url("/hook-hangs")
        startMonitor()
        failedFor(31_000)
        assertTrue(measureTimeMillis { monitor.checkAll() } < 3_000)
        assertTrue(smtp.messages.poll(3, TimeUnit.SECONDS)?.contains("Subject:") == true)
        awaitLog("Slack acceptance unconfirmed")
    }

    @Test
    fun missingOrDisabledSlackDoesNotAffectEmail() {
        val smtp = smtp()
        config.slack.webhookFile = "/nonexistent/webhook"
        startMonitor()
        failedFor(31_000)
        monitor.checkAll()
        assertTrue(smtp.mail().subject.contains("DOWN"))
        config.slack.enabled = false
        healthCode.set(200)
        monitor.checkAll()
        assertTrue(smtp.mail().subject.contains("RECOVERED"))
        assertTrue(slackMessages.isEmpty())
    }

    @Test
    fun credentialsAreOnlySentOverVerifiedTls() {
        val untrusted = smtp()
        assertFalse(MonitoringEmail(config).send("untrusted certificate"))
        val wrongName = smtp()
        config.email.host = "127.0.0.1"
        assertFalse(TrustingEmail(config).send("certificate for another host"))
        config.email.host = "localhost"
        val plaintext = smtp(offerStartTls = false)
        assertFalse(TrustingEmail(config).send("no TLS offered"))
        listOf(untrusted, wrongName, plaintext).forEach {
            assertEquals(1, it.connections.get())
            assertTrue(it.logins.isEmpty() && it.messages.isEmpty())
        }
    }

    @Test
    fun rejectedSenderIsReportedAndNotRetried() {
        val smtp = smtp(mailReply = "553 Sender not allowed")
        assertFalse(TrustingEmail(config).send("rejected"))
        awaitLog("(SMTP 553)")
        assertEquals(1, smtp.connections.get())
    }

    @Test
    fun disabledEmailNeverConnects() {
        val smtp = smtp()
        assertFalse(MinicoProperties().email.enabled)
        config.email.enabled = false
        assertFalse(TrustingEmail(config).send("disabled"))
        assertEquals(0, smtp.connections.get())
    }

    private fun startMonitor() {
        val alerts = MonitoringAlerts(MonitoringSlack(config, mapper), TrustingEmail(config))
        closeables += { alerts.close() }
        monitor = HealthCheckService(ManagedServiceRepository(jdbc), config, jdbc, mapper, timer, alerts)
    }

    /** Seeds an unconfirmed failure old enough for the next check to confirm the outage. */
    private fun failedFor(millis: Long) {
        val since = System.currentTimeMillis() - millis
        val pending = HealthResult(1, "Local", url("/health"), "PENDING", since, "HTTP 503", since)
        jdbc.update(
            "INSERT OR REPLACE INTO health_results(service_id,scope,result) VALUES(1,'Local',?)",
            mapper.writeValueAsString(pending),
        )
    }

    private fun smtp(
        ssl: Boolean = false,
        silent: Boolean = false,
        offerStartTls: Boolean = true,
        authReply: String = "235 OK",
        mailReply: String = "250 OK",
    ) = FakeSmtp(ssl, silent, offerStartTls, authReply, mailReply).also {
        closeables += { it.close() }
        config.email.port = it.port
        config.email.ssl = ssl
    }

    private fun slack() = slackMessages.poll(5, TimeUnit.SECONDS) ?: fail("no Slack message")

    private fun awaitLog(
        text: String,
        seconds: Long = 10,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (System.nanoTime() < deadline) {
            if (logs.list.toTypedArray().any { text in it.formattedMessage }) return
            Thread.sleep(20)
        }
        fail<Unit>("not logged: $text")
    }

    private fun url(path: String) = "http://127.0.0.1:${http.address.port}$path"

    private fun appLogger() = LoggerFactory.getLogger("com.minico") as Logger

    /** The real sender, trusting the generated test certificate instead of the public CAs. */
    private class TrustingEmail(
        props: MinicoProperties,
    ) : MonitoringEmail(props) {
        override fun smtpProperties(): Properties =
            super.smtpProperties().apply {
                put("mail.smtp.ssl.socketFactory", tls.socketFactory)
            }
    }

    private class FakeSmtp(
        private val ssl: Boolean,
        private val silent: Boolean,
        private val offerStartTls: Boolean,
        private val authReply: String,
        private val mailReply: String,
    ) {
        val messages = LinkedBlockingQueue<String>()
        val logins = LinkedBlockingQueue<String>()
        val commands = LinkedBlockingQueue<String>()
        val connections = AtomicInteger()
        private val sockets = LinkedBlockingQueue<Socket>()
        private val server = ServerSocket(0, 50, InetAddress.getByName("localhost"))
        private val threads = Executors.newCachedThreadPool()
        val port = server.localPort

        init {
            threads.execute {
                runCatching {
                    while (true) {
                        val socket = server.accept()
                        sockets.add(socket)
                        connections.incrementAndGet()
                        threads.execute { runCatching { socket.use(::serve) } }
                    }
                }
            }
        }

        fun mail() =
            MimeMessage(
                Session.getInstance(Properties()),
                (messages.poll(5, TimeUnit.SECONDS) ?: fail("no mail")).byteInputStream(),
            )

        fun close() {
            server.close()
            sockets.forEach { it.close() }
            threads.shutdownNow()
        }

        private fun secure(socket: Socket) =
            (
                tls.socketFactory
                    .createSocket(socket, null, socket.port, true) as SSLSocket
            ).apply { useClientMode = false }

        private fun serve(plain: Socket) {
            if (silent) {
                plain.getInputStream().read()
                return
            }
            var socket = if (ssl) secure(plain) else plain
            var reader = socket.getInputStream().bufferedReader()

            fun reply(text: String) =
                socket.getOutputStream().run {
                    write("$text\r\n".toByteArray())
                    flush()
                }
            reply("220 fake")
            while (true) {
                val line = reader.readLine() ?: return
                commands.add(line)
                when (line.substringBefore(' ').uppercase()) {
                    "EHLO" -> {
                        val startTls = if (socket !is SSLSocket && offerStartTls) "250-STARTTLS\r\n" else ""
                        reply("250-fake\r\n${startTls}250 AUTH PLAIN")
                    }
                    "STARTTLS" -> {
                        reply("220 go")
                        socket = secure(plain)
                        reader = socket.getInputStream().bufferedReader()
                    }
                    "AUTH" -> {
                        val initial =
                            line.split(' ').getOrNull(2) ?: run {
                                reply("334 ")
                                reader.readLine()
                            }
                        logins.add(
                            String(Base64.getDecoder().decode(initial)).split('\u0000').takeLast(2).joinToString(":"),
                        )
                        reply(authReply)
                    }
                    "MAIL" -> reply(mailReply)
                    "DATA" -> {
                        reply("354 go")
                        messages.add(
                            generateSequence { reader.readLine() }.takeWhile { it != "." }.joinToString("\r\n"),
                        )
                        reply("250 accepted")
                    }
                    "QUIT" -> {
                        reply("221 bye")
                        return
                    }
                    else -> reply("250 OK")
                }
            }
        }
    }

    companion object {
        private lateinit var tls: SSLContext

        @JvmStatic
        @BeforeAll
        fun createCertificate(
            @TempDir dir: File,
        ) {
            val file = File(dir, "smtp.p12")
            val process =
                ProcessBuilder(
                    "${System.getProperty("java.home")}/bin/keytool",
                    "-genkeypair",
                    "-alias",
                    "smtp",
                    "-keyalg",
                    "EC",
                    "-dname",
                    "CN=localhost",
                    "-ext",
                    "san=dns:localhost",
                    "-validity",
                    "2",
                    "-storetype",
                    "PKCS12",
                    "-storepass",
                    "changeit",
                    "-keystore",
                    file.path,
                ).redirectErrorStream(true)
                    .start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { output }
            val store = KeyStore.getInstance(file, "changeit".toCharArray())
            val keys =
                KeyManagerFactory
                    .getInstance(KeyManagerFactory.getDefaultAlgorithm())
                    .apply { init(store, "changeit".toCharArray()) }
            // A key entry is not a trust anchor, so add its certificate separately.
            store.setCertificateEntry("ca", store.getCertificate("smtp"))
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
            tls = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, trust.trustManagers, null) }
        }
    }
}

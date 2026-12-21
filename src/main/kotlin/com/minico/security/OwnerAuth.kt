package com.minico.security

import com.minico.config.MinicoProperties
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpSession
import java.net.InetAddress
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.stereotype.Component

enum class LoginResult { OK, WRONG_PASSWORD, LOCKED, UNAVAILABLE }

/** Checks the owner's password and session, and the bot token. */
@Component
class OwnerAuth(
    private val props: MinicoProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val passwordHash =
        SecretFile("Password", Regex("""\$2[aby]\$1[0-5]\$[./A-Za-z0-9]{53}""")) { props.auth.passwordFile }
    private val botToken = SecretFile("Bot token", Regex("[A-Za-z0-9_-]{32,256}")) { props.auth.botTokenFile }
    private val encoder = BCryptPasswordEncoder()
    private val failures = HashMap<String, Failures>()
    internal var clock: Clock = Clock.systemUTC()

    private class Failures(
        val count: Int,
        val lastAt: Instant,
    )

    private class Login(
        val at: Instant,
        val hash: String,
    )

    /** Reports unusable files at startup instead of at the first request. */
    @EventListener(ApplicationReadyEvent::class)
    fun checkFiles() {
        passwordHash.read()
        botToken.read()
    }

    /** Synchronized, so parallel guesses can neither outrun the limit nor use up the CPU. */
    @Synchronized
    fun login(
        password: String,
        request: HttpServletRequest,
    ): LoginResult {
        val hash = passwordHash.read() ?: return LoginResult.UNAVAILABLE
        val now = clock.instant()
        val source = request.remoteAddr
        failures.values.removeIf { !now.isBefore(it.lastAt + LOCK_TIME) }
        val count = failures[source]?.count ?: 0
        if (count >= MAX_FAILURES) return LoginResult.LOCKED

        // BCrypt ignores everything after 72 bytes.
        if (password.toByteArray().size > 72 || !encoder.matches(password, hash)) {
            failures[source] = Failures(count + 1, now)
            log.warn("Failed login {} of {} from {}", count + 1, MAX_FAILURES, source)
            return LoginResult.WRONG_PASSWORD
        }
        failures.remove(source)
        // A new session replaces the pre-login one, so a planted session ID is worthless.
        request.getSession(false)?.invalidate()
        request.getSession(true).apply {
            maxInactiveInterval =
                props.auth.sessionIdle.seconds
                    .toInt()
            setAttribute(LOGIN, Login(now, hash))
        }
        log.info("Owner logged in from {}", source)
        return LoginResult.OK
    }

    /**
     * True while the session is logged in, within both time limits, and the password file is usable
     * and unchanged. [activeSince] counts as activity, for streams that outlive their request.
     */
    fun isLive(
        session: HttpSession,
        activeSince: Long = 0,
    ): Boolean =
        try {
            val login = session.getAttribute(LOGIN) as? Login
            val now = clock.instant()
            val lastActive = Instant.ofEpochMilli(maxOf(session.lastAccessedTime, activeSince))
            login != null &&
                now.isBefore(login.at + props.auth.sessionMax) &&
                now.isBefore(lastActive + props.auth.sessionIdle) &&
                passwordHash.read() == login.hash
        } catch (_: IllegalStateException) {
            false // already invalidated
        }

    /** The token works on loopback only, so a copy of it is useless on any other machine. */
    fun isBot(
        request: HttpServletRequest,
        authorization: String,
    ): Boolean {
        if (!isLoopback(request.remoteAddr) || !isLoopback(request.localAddr)) return false
        if (!authorization.startsWith("Bearer ", ignoreCase = true)) return false
        val expected = botToken.read() ?: return false
        return MessageDigest.isEqual(sha256(expected), sha256(authorization.substring(7).trim()))
    }

    private fun isLoopback(address: String) =
        runCatching { InetAddress.getByName(address).isLoopbackAddress }.getOrDefault(false)

    private fun sha256(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())

    companion object {
        const val MAX_FAILURES = 5
        val LOCK_TIME: Duration = Duration.ofMinutes(15)
        private const val LOGIN = "minico.login"
    }
}

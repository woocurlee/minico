package com.minico.controller

import com.minico.security.LoginResult
import com.minico.security.OwnerAuth
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.ResponseEntity
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.security.web.csrf.CsrfToken
import org.springframework.security.web.csrf.CsrfTokenRepository
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** Logout is handled by Spring Security at POST /api/auth/logout. */
@RestController
@RequestMapping("/api/auth")
class AuthController(
    private val ownerAuth: OwnerAuth,
    private val csrfTokens: CsrfTokenRepository,
) {
    class LoginRequest(
        val password: String,
    )

    data class SessionResponse(
        val authenticated: Boolean,
        val csrfToken: String,
    )

    @GetMapping("/session")
    fun session(
        request: HttpServletRequest,
        csrf: CsrfToken,
    ): SessionResponse {
        val token = csrf.token // creates the session that holds the token
        val session = request.session
        val authenticated = ownerAuth.isLive(session)
        if (!authenticated) session.maxInactiveInterval = 300
        return SessionResponse(authenticated, token)
    }

    @PostMapping("/login")
    fun login(
        @RequestBody body: LoginRequest,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): ResponseEntity<SessionResponse> =
        when (ownerAuth.login(body.password, request)) {
            LoginResult.OK -> {
                val csrf = csrfTokens.generateToken(request)
                csrfTokens.saveToken(csrf, request, response)
                ResponseEntity.ok(SessionResponse(true, csrf.token))
            }
            LoginResult.WRONG_PASSWORD -> ResponseEntity.status(401).build()
            LoginResult.LOCKED ->
                ResponseEntity
                    .status(429)
                    .header("Retry-After", OwnerAuth.LOCK_TIME.seconds.toString())
                    .build()
            LoginResult.UNAVAILABLE -> ResponseEntity.status(503).build()
        }

    /** Spring's default handling logs the parser message, which can quote the password. */
    @ExceptionHandler(HttpMessageNotReadableException::class)
    fun unreadable(): ResponseEntity<Void> = ResponseEntity.badRequest().build()
}

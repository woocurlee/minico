package com.minico.security

import com.minico.config.MinicoProperties
import jakarta.servlet.DispatcherType
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod.GET
import org.springframework.http.HttpMethod.POST
import org.springframework.http.HttpStatus
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.authorization.AuthorizationDecision
import org.springframework.security.authorization.AuthorizationManager
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.core.authority.AuthorityUtils
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.core.context.SecurityContextImpl
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.access.intercept.RequestAuthorizationContext
import org.springframework.security.web.authentication.logout.HttpStatusReturningLogoutSuccessHandler
import org.springframework.security.web.context.NullSecurityContextRepository
import org.springframework.security.web.csrf.CsrfFilter
import org.springframework.security.web.csrf.CsrfTokenRepository
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository
import org.springframework.security.web.util.matcher.AntPathRequestMatcher
import org.springframework.web.filter.OncePerRequestFilter

private const val OWNER = "ROLE_OWNER"
private const val BOT = "ROLE_BOT"

@Configuration
class SecurityConfig(
    private val props: MinicoProperties,
    private val ownerAuth: OwnerAuth,
) {
    @Bean
    fun csrfTokenRepository(): CsrfTokenRepository = HttpSessionCsrfTokenRepository()

    @Bean
    fun securityFilterChain(
        http: HttpSecurity,
        csrfTokens: CsrfTokenRepository,
    ): SecurityFilterChain =
        http
            .addFilterBefore(AuthFilter(ownerAuth), CsrfFilter::class.java)
            .securityContext { it.securityContextRepository(NullSecurityContextRepository()) }
            .requestCache { it.disable() }
            .csrf {
                it.csrfTokenRepository(csrfTokens)
                it.csrfTokenRequestHandler(CsrfTokenRequestAttributeHandler())
                it.requireCsrfProtectionMatcher(::needsCsrfToken)
            }.logout {
                it.logoutRequestMatcher(AntPathRequestMatcher("/api/auth/logout", "POST"))
                it.logoutSuccessHandler(HttpStatusReturningLogoutSuccessHandler(HttpStatus.NO_CONTENT))
            }.headers {
                it.contentSecurityPolicy { csp ->
                    csp.policyDirectives(
                        "default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; " +
                            "object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'",
                    )
                }
            }.exceptionHandling {
                it.authenticationEntryPoint { _, response, _ -> response.status = 401 }
                it.accessDeniedHandler { request, response, _ ->
                    // The CSRF check runs first. Without a session, the cause is the missing login.
                    val loggedIn = SecurityContextHolder.getContext().authentication != null
                    response.status = if (loggedIn || request.servletPath == "/api/auth/login") 403 else 401
                }
            }.authorizeHttpRequests {
                // Only reachable from inside a request that was authorized already.
                it.dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                // The login page. These paths all return the same index.html; the application itself is
                // in /app/ and needs a login.
                it
                    .requestMatchers(
                        GET,
                        "/",
                        "/index.html",
                        "/dashboard",
                        "/services",
                        "/logs",
                        "/deployments",
                        "/metrics",
                        "/system",
                        "/assets/**",
                    ).permitAll()
                it.requestMatchers(GET, "/api/auth/session").permitAll()
                it.requestMatchers(POST, "/api/auth/login").permitAll()
                it.requestMatchers(GET, "/api/services").hasAnyAuthority(OWNER, BOT)
                it.requestMatchers(POST, "/api/deployments/{serviceId}/trigger").access(ownerOrBotForService())
                it
                    .requestMatchers(
                        GET,
                        "/api/deployments/{serviceId}/stream/{deploymentId}",
                    ).access(ownerOrBotForService())
                it.anyRequest().hasAuthority(OWNER)
            }.build()

    private fun ownerOrBotForService() =
        AuthorizationManager<RequestAuthorizationContext> { auth, context ->
            val roles = auth.get().authorities.map { it.authority }
            val allowedForBot = context.variables["serviceId"]?.toLongOrNull() in props.auth.botServiceIds
            AuthorizationDecision(OWNER in roles || (BOT in roles && allowedForBot))
        }

    private val safeMethods = setOf("GET", "HEAD", "OPTIONS", "TRACE")

    /** Opening these streams is what starts the release, so they count as state-changing. */
    private val releaseStreams =
        listOf(
            AntPathRequestMatcher("/api/deployments/*/*stream/*"),
            AntPathRequestMatcher("/api/system/redeploy/*/stream"),
        )

    private fun needsCsrfToken(request: HttpServletRequest): Boolean {
        // Browsers never attach the bearer token by themselves.
        val bot =
            SecurityContextHolder
                .getContext()
                .authentication
                ?.authorities
                ?.any { it.authority == BOT } == true
        return !bot && (request.method !in safeMethods || releaseStreams.any { it.matches(request) })
    }
}

/** Identifies the caller. An Authorization header is final: a bad one never falls back to the cookie. */
private class AuthFilter(
    private val ownerAuth: OwnerAuth,
) : OncePerRequestFilter() {
    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        chain: FilterChain,
    ) {
        val authorization = request.getHeader("Authorization")
        val session = request.getSession(false)
        if (authorization != null) {
            if (!ownerAuth.isBot(request, authorization)) {
                response.status = 401
                return
            }
            authenticate("bot", BOT)
        } else if (session != null && ownerAuth.isLive(session)) {
            authenticate("owner", OWNER)
        }
        chain.doFilter(request, response)
    }

    private fun authenticate(
        name: String,
        role: String,
    ) {
        SecurityContextHolder.setContext(
            SecurityContextImpl(
                UsernamePasswordAuthenticationToken.authenticated(name, null, AuthorityUtils.createAuthorityList(role)),
            ),
        )
    }
}

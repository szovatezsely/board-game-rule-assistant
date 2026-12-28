package io.rulesassistant.bgra.auth

import com.fasterxml.jackson.databind.ObjectMapper
import io.rulesassistant.bgra.config.AuthProperties
import io.rulesassistant.bgra.web.dto.ErrorResponse
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseCookie
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.filter.OncePerRequestFilter
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Signed session cookies for the single shared password.
 *
 * A cookie holds its expiry and an HMAC over it, keyed by the password itself:
 * nothing needs to be stored server-side (Lambda keeps no state between
 * requests), and changing the password logs every browser out.
 */
@Component
class SessionCookies(private val properties: AuthProperties) {

    companion object {
        const val COOKIE = "bgra_session"
    }

    private fun mac(data: String): String = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(("bgra-session\n" + properties.password).toByteArray(), "HmacSHA256"))
        Base64.getUrlEncoder().withoutPadding().encodeToString(doFinal(data.toByteArray()))
    }

    fun passwordMatches(candidate: String): Boolean =
        properties.enabled && MessageDigest.isEqual(
            MessageDigest.getInstance("SHA-256").digest(candidate.toByteArray()),
            MessageDigest.getInstance("SHA-256").digest(properties.password.toByteArray()),
        )

    /** A fresh cookie value valid for the configured lifetime. */
    fun issue(): String {
        val expires = Instant.now().plus(properties.sessionLifetime).epochSecond.toString()
        return "$expires.${mac(expires)}"
    }

    fun isValid(value: String?): Boolean {
        if (value == null) return false
        val expires = value.substringBefore('.', "")
        val signature = value.substringAfter('.', "")
        val expiry = expires.toLongOrNull() ?: return false
        if (Instant.now().epochSecond >= expiry) return false
        return MessageDigest.isEqual(signature.toByteArray(), mac(expires).toByteArray())
    }

    fun isAuthenticated(request: HttpServletRequest): Boolean =
        !properties.enabled || isValid(request.cookies?.firstOrNull { it.name == COOKIE }?.value)

    fun cookie(request: HttpServletRequest, value: String, maxAgeSeconds: Long): ResponseCookie =
        ResponseCookie.from(COOKIE, value)
            .httpOnly(true)
            // Behind CloudFront the app itself is reached over HTTPS too; the
            // header covers proxies that terminate TLS before the app.
            .secure(request.isSecure || request.getHeader("X-Forwarded-Proto") == "https")
            .sameSite("Lax")
            .path("/")
            .maxAge(maxAgeSeconds)
            .build()
}

/**
 * Keeps the API behind the password. The frontend itself is public (it holds
 * no data); every `/api` call except the login endpoints needs a valid session.
 */
@Component
class AuthFilter(
    private val sessions: SessionCookies,
    private val json: ObjectMapper,
) : OncePerRequestFilter() {

    override fun shouldNotFilter(request: HttpServletRequest): Boolean {
        val path = request.requestURI
        return !path.startsWith("/api/") || path.startsWith("/api/auth/") || request.method == "OPTIONS"
    }

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        if (sessions.isAuthenticated(request)) {
            chain.doFilter(request, response)
            return
        }
        response.status = HttpStatus.UNAUTHORIZED.value()
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.characterEncoding = Charsets.UTF_8.name()
        json.writeValue(response.writer, ErrorResponse("Jelentkezz be a jelszóval.", "AUTH_REQUIRED"))
    }
}

data class LoginRequest(val password: String = "")

data class SessionResponse(val required: Boolean, val authenticated: Boolean)

@RestController
@RequestMapping("/api/auth")
class AuthController(
    private val sessions: SessionCookies,
    private val properties: AuthProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @GetMapping("/session")
    fun session(request: HttpServletRequest) =
        SessionResponse(required = properties.enabled, authenticated = sessions.isAuthenticated(request))

    @PostMapping("/login")
    fun login(@RequestBody body: LoginRequest, request: HttpServletRequest): ResponseEntity<Any> {
        if (!properties.enabled) return ResponseEntity.ok(SessionResponse(required = false, authenticated = true))
        if (!sessions.passwordMatches(body.password)) {
            log.warn("Failed login attempt")
            // Slows down guessing; Lambda bills this second, but only for wrong guesses.
            Thread.sleep(1000)
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(ErrorResponse("Hibás jelszó.", "WRONG_PASSWORD"))
        }
        val cookie = sessions.cookie(request, sessions.issue(), properties.sessionLifetime.seconds)
        return ResponseEntity.ok()
            .header(HttpHeaders.SET_COOKIE, cookie.toString())
            .body(SessionResponse(required = true, authenticated = true))
    }

    @PostMapping("/logout")
    fun logout(request: HttpServletRequest): ResponseEntity<SessionResponse> =
        ResponseEntity.ok()
            .header(HttpHeaders.SET_COOKIE, sessions.cookie(request, "", 0).toString())
            .body(SessionResponse(required = properties.enabled, authenticated = !properties.enabled))
}

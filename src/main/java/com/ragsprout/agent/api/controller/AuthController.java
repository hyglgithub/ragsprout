package com.ragsprout.agent.api.controller;

import com.ragsprout.agent.config.ApiKeyProperties;
import com.ragsprout.agent.service.auth.AuthTokenService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.Map;

@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
@Tag(name = "Auth", description = "Authentication endpoints")
public class AuthController {

    private static final String AUTH_COOKIE = "ragsprout_token";

    private final AuthTokenService tokenService;
    private final ApiKeyProperties apiKeyConfig;

    /** 登录/校验成功后写入 HttpOnly Cookie，供浏览器原生请求（图片、预览链接）携带 */
    private static String authCookie(String token, boolean secure) {
        return ResponseCookie.from(AUTH_COOKIE, token)
                .httpOnly(true)
                .secure(secure)
                .path("/")
                .sameSite("Lax")
                .maxAge(Duration.ofDays(30))
                .build()
                .toString();
    }

    @PostMapping("/login")
    @Operation(summary = "Login with API token")
    public ResponseEntity<Map<String, String>> login(@RequestBody LoginRequest request,
                                                     jakarta.servlet.http.HttpServletRequest httpRequest) {
        if (tokenService.validate(request.getToken())) {
            return ResponseEntity.ok()
                    .header(HttpHeaders.SET_COOKIE, authCookie(request.getToken(), httpRequest.isSecure()))
                    .body(Map.of("message", "OK"));
        }
        return ResponseEntity.status(401).body(Map.of("errorCode", "INVALID_TOKEN", "errorMessage", "Invalid token"));
    }

    @GetMapping("/status")
    @Operation(summary = "Check authentication status")
    public ResponseEntity<Map<String, Object>> status(
            @RequestHeader(value = "X-API-Key", required = false) String apiKey,
            @CookieValue(value = AUTH_COOKIE, required = false) String cookieToken,
            jakarta.servlet.http.HttpServletRequest httpRequest) {
        if (!apiKeyConfig.isEnabled()) {
            return ResponseEntity.ok(Map.of("authenticated", true, "authEnabled", false));
        }
        String provided = apiKey != null && !apiKey.isBlank() ? apiKey : cookieToken;
        if (tokenService.validate(provided)) {
            return ResponseEntity.ok()
                    .header(HttpHeaders.SET_COOKIE, authCookie(provided, httpRequest.isSecure()))
                    .body(Map.of("authenticated", true, "authEnabled", true));
        }
        return ResponseEntity.status(401).body(Map.of("errorCode", "UNAUTHORIZED", "errorMessage", "Invalid or missing API key"));
    }

    @Data
    public static class LoginRequest {
        private String token;
    }
}

package com.homeEye.controller;

import com.homeEye.security.DeviceCookieManager;
import com.homeEye.security.SessionHardening;
import com.homeEye.security.SessionKeys;
import com.homeEye.service.DataApiClient;
import com.homeEye.service.GoogleOAuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Google OAuth 2.0 로그인 시작(/oauth2/authorization/google) 및 콜백(/oauth2/callback/google) 컨트롤러.
 * - PKCE(S256) + state(CSRF 방어, 5분 TTL, 1회성 소각) + OIDC nonce/id_token 클레임 검증 적용
 * - 인증 성공 시 세션 고정 공격 방지를 위해 세션 ID를 재발급하고 HttpSession에 토큰 저장
 */
@Slf4j
@Controller
@RequestMapping("/oauth2")
@RequiredArgsConstructor
public class GoogleOAuthController {

    static final String SESSION_OAUTH_STATE = "HOMEEYE_OAUTH_GOOGLE_STATE";
    static final String SESSION_OAUTH_VERIFIER = "HOMEEYE_OAUTH_GOOGLE_VERIFIER";
    static final String SESSION_OAUTH_NONCE = "HOMEEYE_OAUTH_GOOGLE_NONCE";
    static final String SESSION_OAUTH_REDIRECT_URI = "HOMEEYE_OAUTH_GOOGLE_REDIRECT_URI";
    static final String SESSION_OAUTH_EXPIRES_AT = "HOMEEYE_OAUTH_GOOGLE_EXPIRES_AT";

    private static final long OAUTH_STATE_TTL_MS = 5 * 60 * 1000L; // 5분
    private static final int MAX_CODE_LENGTH = 2048;
    private static final int MAX_STATE_LENGTH = 256;
    private static final String CALLBACK_PATH = "/oauth2/callback/google";

    private final GoogleOAuthService googleOAuthService;
    private final DataApiClient dataApiClient;
    private final DeviceCookieManager deviceCookieManager;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @GetMapping("/authorization/google")
    public String startGoogleLogin(HttpServletRequest request, HttpServletResponse response) {
        applyNoStoreHeaders(response);
        if (!googleOAuthService.isConfigured()) {
            return "redirect:/login?oauthError=not_configured";
        }

        String redirectUri = resolveSafeRedirectUri(request);
        if (redirectUri == null) {
            log.warn("Rejected unsafe Google OAuth redirect_uri host={}", sanitizeForLog(request.getServerName()));
            return "redirect:/login?oauthError=failed";
        }

        String state = googleOAuthService.generateRandomToken();
        String codeVerifier = googleOAuthService.generateRandomToken();
        String codeChallenge = googleOAuthService.generateCodeChallenge(codeVerifier);
        String nonce = googleOAuthService.generateRandomToken();

        HttpSession session = request.getSession(true);
        session.setAttribute(SESSION_OAUTH_STATE, state);
        session.setAttribute(SESSION_OAUTH_VERIFIER, codeVerifier);
        session.setAttribute(SESSION_OAUTH_NONCE, nonce);
        session.setAttribute(SESSION_OAUTH_REDIRECT_URI, redirectUri);
        session.setAttribute(SESSION_OAUTH_EXPIRES_AT, System.currentTimeMillis() + OAUTH_STATE_TTL_MS);

        String authUrl = googleOAuthService.buildAuthorizationUrl(redirectUri, state, codeChallenge, nonce);
        return "redirect:" + authUrl;
    }

    @GetMapping("/callback/google")
    public String handleGoogleCallback(
            @RequestParam(value = "code", required = false) String code,
            @RequestParam(value = "state", required = false) String state,
            @RequestParam(value = "error", required = false) String error,
            HttpServletRequest request,
            HttpServletResponse response) {

        applyNoStoreHeaders(response);

        // 재사용(Replay) 방지를 위해 콜백 진입 즉시 세션 OAuth 상태를 1회성 소각
        HttpSession session = request.getSession(false);
        String expectedState = consumeSessionString(session, SESSION_OAUTH_STATE);
        String codeVerifier = consumeSessionString(session, SESSION_OAUTH_VERIFIER);
        String expectedNonce = consumeSessionString(session, SESSION_OAUTH_NONCE);
        String savedRedirectUri = consumeSessionString(session, SESSION_OAUTH_REDIRECT_URI);
        Long expiresAt = consumeSessionLong(session, SESSION_OAUTH_EXPIRES_AT);

        if (error != null && !error.isBlank()) {
            return "redirect:/login?oauthError=cancelled";
        }
        if (code == null || code.isBlank() || code.length() > MAX_CODE_LENGTH
                || state == null || state.isBlank() || state.length() > MAX_STATE_LENGTH
                || expectedState == null || codeVerifier == null || expectedNonce == null
                || expiresAt == null || System.currentTimeMillis() > expiresAt
                || !MessageDigest.isEqual(
                        state.getBytes(StandardCharsets.UTF_8),
                        expectedState.getBytes(StandardCharsets.UTF_8))) {
            return "redirect:/login?oauthError=invalid_state";
        }

        try {
            String redirectUri = (savedRedirectUri != null && !savedRedirectUri.isBlank())
                    ? savedRedirectUri
                    : resolveSafeRedirectUri(request);
            if (redirectUri == null) {
                return "redirect:/login?oauthError=failed";
            }

            GoogleOAuthService.GoogleAuthResult authResult =
                    googleOAuthService.authenticateWithTokens(code, redirectUri, codeVerifier, expectedNonce);
            GoogleOAuthService.GoogleUserProfile profile = authResult.profile();

            String myDeviceId = deviceCookieManager.resolveOrCreateDeviceId(request, response, null);
            String clientIp = resolveClientIp(request);

            Map<String, Object> payload = new HashMap<>();
            payload.put("providerId", profile.sub());
            payload.put("email", profile.email());
            payload.put("nickname", profile.name());
            payload.put("deviceId", myDeviceId);
            payload.put("clientIp", clientIp);

            DataApiClient.ApiResult res = dataApiClient.postInternal("/users/oauth/google", payload);
            if (res.statusCode() == 409) {
                log.warn("Google OAuth account conflict: status=409");
                return "redirect:/login?oauthError=account_conflict";
            }
            if (!res.isOk()) {
                log.warn("Google OAuth HomeEyeData call failed: status={}", res.statusCode());
                return "redirect:/login?oauthError=failed";
            }

            JsonNode json = objectMapper.readTree(res.body());
            String jwtToken = json.hasNonNull("token") ? json.get("token").asString("") : "";
            String refreshToken = json.hasNonNull("refreshToken") ? json.get("refreshToken").asString("") : "";
            String email = json.hasNonNull("email") ? json.get("email").asString(profile.email()) : profile.email();

            if (jwtToken.isBlank()) {
                log.warn("Google OAuth HomeEyeData response missing token");
                return "redirect:/login?oauthError=failed";
            }

            if (request.getSession(false) != null) {
                request.changeSessionId();
            }
            HttpSession authSession = request.getSession(true);
            authSession.setAttribute(SessionKeys.JWT_TOKEN, jwtToken);
            if (!refreshToken.isBlank()) {
                authSession.setAttribute(SessionKeys.REFRESH_TOKEN, refreshToken);
            }
            authSession.setAttribute(SessionKeys.USER_EMAIL, email.trim().toLowerCase(Locale.ROOT));
            authSession.setAttribute(SessionKeys.LOGIN_PROVIDER, "GOOGLE");
            authSession.setAttribute(SessionKeys.GOOGLE_DRIVE_ENABLED, authResult.driveScopeGranted());
            if (authResult.accessToken() != null && !authResult.accessToken().isBlank()) {
                authSession.setAttribute(SessionKeys.GOOGLE_ACCESS_TOKEN, authResult.accessToken());
                authSession.setAttribute(SessionKeys.GOOGLE_TOKEN_EXPIRES_AT, authResult.expiresAtEpochSeconds());
            }
            if (authResult.refreshToken() != null && !authResult.refreshToken().isBlank()) {
                authSession.setAttribute(SessionKeys.GOOGLE_REFRESH_TOKEN, authResult.refreshToken());
            }
            SessionHardening.bindAuthenticatedSession(authSession, request);

            return "redirect:/";
        } catch (Exception e) {
            log.error("Google OAuth callback failed", e);
            return "redirect:/login?oauthError=failed";
        }
    }

    private void applyNoStoreHeaders(HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0");
        response.setHeader("Pragma", "no-cache");
    }

    private String consumeSessionString(HttpSession session, String key) {
        if (session == null) {
            return null;
        }
        Object val = session.getAttribute(key);
        session.removeAttribute(key);
        return val instanceof String s ? s : null;
    }

    private Long consumeSessionLong(HttpSession session, String key) {
        if (session == null) {
            return null;
        }
        Object val = session.getAttribute(key);
        session.removeAttribute(key);
        return val instanceof Long l ? l : null;
    }

    /**
     * Host Header Injection / Open Redirect 방어를 위해 redirect_uri의 스킴과 호스트를 검증합니다.
     * - localhost/127.0.0.1은 http/https 허용, 그 외 외부 호스트는 https만 허용
     */
    String resolveSafeRedirectUri(HttpServletRequest request) {
        String configured = googleOAuthService.getConfiguredRedirectUri();
        String candidate;
        if (configured != null && !configured.isBlank()) {
            candidate = configured;
        } else {
            String scheme = request.getScheme();
            String serverName = request.getServerName();
            int port = request.getServerPort();
            boolean isDefaultPort = ("http".equalsIgnoreCase(scheme) && port == 80)
                    || ("https".equalsIgnoreCase(scheme) && port == 443);

            StringBuilder uri = new StringBuilder();
            uri.append(scheme).append("://").append(serverName);
            if (!isDefaultPort) {
                uri.append(':').append(port);
            }
            uri.append(request.getContextPath()).append(CALLBACK_PATH);
            candidate = uri.toString();
        }

        if (candidate.contains("\r") || candidate.contains("\n")) {
            return null;
        }
        try {
            URI parsed = URI.create(candidate);
            String scheme = parsed.getScheme();
            String host = parsed.getHost();
            if (scheme == null || host == null || parsed.getUserInfo() != null) {
                return null;
            }
            boolean isLocal = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host);
            if ("https".equalsIgnoreCase(scheme)) {
                return parsed.toString();
            }
            if ("http".equalsIgnoreCase(scheme) && isLocal) {
                return parsed.toString();
            }
            return null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private String resolveClientIp(HttpServletRequest request) {
        String raw;
        String cfIp = request.getHeader("CF-Connecting-IP");
        if (cfIp != null && !cfIp.isBlank()) {
            raw = cfIp.trim();
        } else {
            String xff = request.getHeader("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                raw = xff.split(",")[0].trim();
            } else {
                raw = request.getRemoteAddr();
            }
        }
        if (raw == null) {
            return "";
        }
        String sanitized = raw.replaceAll("[\\r\\n\\t]", "").trim();
        return sanitized.length() > 64 ? sanitized.substring(0, 64) : sanitized;
    }

    private String sanitizeForLog(String value) {
        return value == null ? "" : value.replaceAll("[\\r\\n]", "");
    }
}

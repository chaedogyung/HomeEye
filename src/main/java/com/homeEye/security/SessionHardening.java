package com.homeEye.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

/**
 * HomeEye 세션 하이재킹·쿠키 탈취·무한 세션 연장 방어 유틸리티입니다.
 * <ul>
 *     <li>User-Agent SHA-256 핑거프린트 바인딩(모바일 Wi-Fi ↔ LTE IP 전환은 허용하면서 타 브라우저/도구 쿠키 재사용 차단)</li>
 *     <li>세션 절대 최대 수명(14일) 강제</li>
 *     <li>로그아웃/침해 감지 시 세션 쿠키(HOMEEYE_SID) 즉시 만료(Max-Age=0)</li>
 * </ul>
 */
public final class SessionHardening {

    public static final String SESSION_COOKIE_NAME = "HOMEEYE_SID";
    public static final long ABSOLUTE_MAX_LIFETIME_MS = 14L * 24L * 60L * 60L * 1000L; // 14일

    private SessionHardening() {
    }

    public static void bindAuthenticatedSession(HttpSession session, HttpServletRequest request) {
        if (session == null) return;
        session.setAttribute(SessionKeys.UA_FINGERPRINT, computeUaHash(request));
        session.setAttribute(SessionKeys.CREATED_EPOCH_MS, System.currentTimeMillis());
    }

    public static boolean isSessionIntegrityValid(HttpSession session, HttpServletRequest request) {
        if (session == null) {
            return true;
        }
        Object jwt = session.getAttribute(SessionKeys.JWT_TOKEN);
        if (!(jwt instanceof String s) || s.isBlank()) {
            return true;
        }

        Object boundUa = session.getAttribute(SessionKeys.UA_FINGERPRINT);
        if (boundUa instanceof String expectedHash && !expectedHash.isBlank()) {
            String actualHash = computeUaHash(request);
            if (!MessageDigest.isEqual(
                    expectedHash.getBytes(StandardCharsets.UTF_8),
                    actualHash.getBytes(StandardCharsets.UTF_8))) {
                return false;
            }
        }

        Object createdObj = session.getAttribute(SessionKeys.CREATED_EPOCH_MS);
        if (createdObj instanceof Long createdMs) {
            if (System.currentTimeMillis() - createdMs > ABSOLUTE_MAX_LIFETIME_MS) {
                return false;
            }
        }
        return true;
    }

    public static void expireSessionCookie(HttpServletRequest request, HttpServletResponse response) {
        if (response == null) return;
        ResponseCookie expired = ResponseCookie.from(SESSION_COOKIE_NAME, "")
                .httpOnly(true)
                .secure(isHttps(request))
                .path("/")
                .sameSite("Lax")
                .maxAge(0)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, expired.toString());
    }

    public static boolean isHttps(HttpServletRequest request) {
        if (request == null) return false;
        if (request.isSecure()) return true;
        String proto = request.getHeader("X-Forwarded-Proto");
        return proto != null && "https".equalsIgnoreCase(proto.split(",")[0].trim());
    }

    public static String computeUaHash(HttpServletRequest request) {
        String ua = request != null ? request.getHeader("User-Agent") : null;
        String normalized = (ua == null ? "" : ua.trim());
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(normalized.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}

package com.homeEye.security;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * 기기 고유 ID를 브라우저 localStorage 대신 AES-256-GCM 암호화된 HttpOnly 쿠키(HE_DID)로 관리합니다.
 * JavaScript(document.cookie 등)에서는 기기 ID를 읽거나 변조할 수 없습니다.
 */
@Component
@RequiredArgsConstructor
public class DeviceCookieManager {

    public static final String COOKIE_NAME = "HE_DID";
    private static final Duration COOKIE_MAX_AGE = Duration.ofDays(365);

    private final CryptoUtil cryptoUtil;

    public Optional<String> resolveDeviceId(HttpServletRequest request) {
        if (request == null || request.getCookies() == null) {
            return Optional.empty();
        }
        for (Cookie cookie : request.getCookies()) {
            if (COOKIE_NAME.equals(cookie.getName()) && cookie.getValue() != null && !cookie.getValue().isBlank()) {
                return cryptoUtil.tryDecrypt(cookie.getValue())
                        .filter(id -> !id.isBlank() && id.length() <= 100);
            }
        }
        return Optional.empty();
    }

    public String resolveOrCreateDeviceId(HttpServletRequest request, HttpServletResponse response, String legacyDeviceId) {
        Optional<String> existing = resolveDeviceId(request);
        if (existing.isPresent()) {
            return existing.get();
        }

        // 기존 localStorage에 저장되어 있던 기기 ID가 있으면 1회 마이그레이션하여 암호화 HttpOnly 쿠키로 이전
        String deviceId;
        if (legacyDeviceId != null && !legacyDeviceId.isBlank() && legacyDeviceId.length() <= 100) {
            deviceId = legacyDeviceId.trim();
        } else {
            deviceId = UUID.randomUUID().toString();
        }

        writeCookie(request, response, deviceId);
        return deviceId;
    }

    private void writeCookie(HttpServletRequest request, HttpServletResponse response, String deviceId) {
        String encrypted = cryptoUtil.encrypt(deviceId);
        ResponseCookie cookie = ResponseCookie.from(COOKIE_NAME, encrypted)
                .httpOnly(true)
                .secure(SessionHardening.isHttps(request))
                .path("/")
                .sameSite("Lax")
                .maxAge(COOKIE_MAX_AGE)
                .build();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }
}

package com.homeEye.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import jakarta.servlet.http.HttpSession;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CCTV 스트리밍 및 BFF API 보호 필터입니다.
 * 1. /bff/** 상태 변경(POST) 요청에 대해 Origin/Referer 동일 출처 검증 + Sec-Fetch-Site 교차 사이트 차단을 수행해 CSRF를 방어합니다.
 * 2. /camera, /viewer, /add-camera, /bff/** 응답에 Cache-Control: no-store 및 Permissions-Policy / COOP 보안 헤더를 적용합니다.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class StreamSecurityFilter extends OncePerRequestFilter {

    private static final int MAX_AUTH_ATTEMPTS_PER_MINUTE = 10;
    private static final long RATE_WINDOW_MS = 60_000L;

    private static final List<String> BLOCKED_SCANNER_PATHS = List.of(
            "/.env", "/.git", "/wp-admin", "/wp-login", "/phpmyadmin",
            "/actuator", "/rtsp", "/onvif", "/cgi-bin", "/boaform", "/shell", ".."
    );

    private static final List<String> BLOCKED_SCANNER_UAS = List.of(
            "sqlmap", "nikto", "nmap", "masscan", "zgrab", "shodan", "censys", "dirbuster", "gobuster"
    );

    private final ConcurrentHashMap<String, Deque<Long>> authAttemptsByIp = new ConcurrentHashMap<>();

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String uri = request.getRequestURI();

        // 0. 자동 IP/CCTV 스캐너 봇 및 취약 경로 탐색 즉시 차단
        if (isScannerOrProbeRequest(uri, request.getHeader("User-Agent"))) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN, "Blocked automated scanner request");
            return;
        }

        // 0-1. 로그인·회원가입 브루트포스 방어 (IP별 분당 10회 제한)
        if ("POST".equalsIgnoreCase(request.getMethod())
                && ("/bff/auth/login".equals(uri) || "/bff/auth/signup".equals(uri))) {
            if (!allowAuthAttempt(extractClientIp(request))) {
                response.setStatus(429);
                response.setContentType("application/json; charset=UTF-8");
                response.getWriter().write("{\"message\":\"인증 요청이 너무 많습니다. 잠시 후 다시 시도해 주세요.\"}");
                return;
            }
        }

        // 공통 브라우저 보안 헤더 (권한 정책 및 교차 출처 격리)
        response.setHeader("Permissions-Policy", "camera=(self), microphone=(self), display-capture=(self), geolocation=(), payment=()");
        response.setHeader("Cross-Origin-Opener-Policy", "same-origin");
        response.setHeader("X-Content-Type-Options", "nosniff");

        // 민감한 CCTV 화면 및 BFF 응답은 브라우저/중간 프록시 캐시에 절대 저장하지 않음
        if (isSensitivePath(uri)) {
            response.setHeader("Cache-Control", "no-store, no-cache, must-revalidate, private, max-age=0");
            response.setHeader("Pragma", "no-cache");
            response.setHeader("Expires", "0");
        }

        // 세션 하이재킹(User-Agent 핑거프린트 불일치) 및 절대 수명(14일) 검증
        HttpSession existingSession = request.getSession(false);
        if (existingSession != null && !SessionHardening.isSessionIntegrityValid(existingSession, request)) {
            existingSession.invalidate();
            SessionHardening.expireSessionCookie(request, response);
            if (uri != null && uri.startsWith("/bff/")) {
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                response.setContentType("application/json; charset=UTF-8");
                response.getWriter().write("{\"message\":\"세션 보안 검증에 실패했습니다. 다시 로그인해 주세요.\"}");
            } else {
                response.sendRedirect("/login");
            }
            return;
        }

        // /bff/** 요청에 대한 동일 출처(Same-Origin) 강제 검증 (CSRF 방어)
        if (uri != null && uri.startsWith("/bff/") && !"GET".equalsIgnoreCase(request.getMethod())) {
            String secFetchSite = request.getHeader("Sec-Fetch-Site");
            if (secFetchSite != null && "cross-site".equalsIgnoreCase(secFetchSite.trim())) {
                response.sendError(HttpServletResponse.SC_FORBIDDEN, "Cross-site request blocked");
                return;
            }

            String origin = request.getHeader("Origin");
            String referer = request.getHeader("Referer");
            if (origin != null && !origin.isBlank()) {
                if (!isSameOrigin(origin, request)) {
                    response.sendError(HttpServletResponse.SC_FORBIDDEN, "Invalid request origin");
                    return;
                }
            } else if (referer != null && !referer.isBlank()) {
                if (!isSameOrigin(referer, request)) {
                    response.sendError(HttpServletResponse.SC_FORBIDDEN, "Invalid request referer");
                    return;
                }
            }
        }

        HttpServletResponse targetResponse = SessionHardening.isHttps(request)
                ? new SecureCookieResponseWrapper(response)
                : response;

        filterChain.doFilter(request, targetResponse);
    }

    private static class SecureCookieResponseWrapper extends HttpServletResponseWrapper {
        SecureCookieResponseWrapper(HttpServletResponse response) {
            super(response);
        }

        @Override
        public void addHeader(String name, String value) {
            super.addHeader(name, enforceSecureFlag(name, value));
        }

        @Override
        public void setHeader(String name, String value) {
            super.setHeader(name, enforceSecureFlag(name, value));
        }

        private String enforceSecureFlag(String name, String value) {
            if (HttpHeaders.SET_COOKIE.equalsIgnoreCase(name) && value != null
                    && !value.toLowerCase().contains("; secure")) {
                return value + "; Secure";
            }
            return value;
        }
    }

    private boolean isSensitivePath(String uri) {
        if (uri == null) return false;
        return uri.equals("/camera")
                || uri.equals("/viewer")
                || uri.equals("/add-camera")
                || uri.startsWith("/bff/");
    }

    public static boolean isSameOrigin(String originOrReferer, HttpServletRequest request) {
        try {
            URI sourceUri = URI.create(originOrReferer.trim());
            String sourceHost = sourceUri.getHost();
            if (sourceHost == null || sourceHost.isBlank()) {
                return false;
            }
            int sourcePort = normalizePort(sourceUri.getScheme(), sourceUri.getPort());

            String expectedHostHeader = request.getHeader("X-Forwarded-Host");
            if (expectedHostHeader == null || expectedHostHeader.isBlank()) {
                expectedHostHeader = request.getHeader("Host");
            }
            if (expectedHostHeader == null || expectedHostHeader.isBlank()) {
                return sourceHost.equalsIgnoreCase(request.getServerName());
            }

            // 콤마로 여러 값이 온 경우 첫 번째 값 사용
            String firstHost = expectedHostHeader.split(",")[0].trim();
            String expectedScheme = request.getHeader("X-Forwarded-Proto");
            if (expectedScheme == null || expectedScheme.isBlank()) {
                expectedScheme = request.getScheme();
            } else {
                expectedScheme = expectedScheme.split(",")[0].trim();
            }

            URI expectedUri = URI.create(expectedScheme + "://" + firstHost);
            String expectedHost = expectedUri.getHost();
            int expectedPort = normalizePort(expectedScheme, expectedUri.getPort());

            if (expectedHost == null || !sourceHost.equalsIgnoreCase(expectedHost)) {
                return false;
            }

            // HTTPS 터널(Cloudflare 등) 뒤에서 X-Forwarded-Proto가 https면 포트 일치 확인
            if (sourcePort != expectedPort) {
                return false;
            }

            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static int normalizePort(String scheme, int port) {
        if (port > 0) return port;
        if ("https".equalsIgnoreCase(scheme) || "wss".equalsIgnoreCase(scheme)) {
            return 443;
        }
        return 80;
    }

    public static boolean isScannerOrProbeRequest(String uri, String userAgent) {
        if (uri != null) {
            String lowerUri = uri.toLowerCase(Locale.ROOT);
            for (String blocked : BLOCKED_SCANNER_PATHS) {
                if (lowerUri.contains(blocked)) {
                    return true;
                }
            }
        }
        if (userAgent != null && !userAgent.isBlank()) {
            String lowerUa = userAgent.toLowerCase(Locale.ROOT);
            for (String bot : BLOCKED_SCANNER_UAS) {
                if (lowerUa.contains(bot)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean allowAuthAttempt(String ip) {
        long now = System.currentTimeMillis();
        Deque<Long> deque = authAttemptsByIp.computeIfAbsent(ip, k -> new ArrayDeque<>());
        synchronized (deque) {
            while (!deque.isEmpty() && now - deque.peekFirst() > RATE_WINDOW_MS) {
                deque.pollFirst();
            }
            if (deque.size() >= MAX_AUTH_ATTEMPTS_PER_MINUTE) {
                return false;
            }
            deque.addLast(now);
            return true;
        }
    }

    private static String extractClientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr() != null ? request.getRemoteAddr() : "unknown";
    }

    public void resetRateLimits() {
        authAttemptsByIp.clear();
    }
}

package com.homeEye.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.util.Locale;

/**
 * CCTV 스트리밍 및 BFF API 보호 필터입니다.
 * 1. /bff/** 상태 변경(POST) 요청에 대해 Origin/Referer 동일 출처 검증 + Sec-Fetch-Site 교차 사이트 차단을 수행해 CSRF를 방어합니다.
 * 2. /camera, /viewer, /add-camera, /bff/** 응답에 Cache-Control: no-store 및 Permissions-Policy / COOP 보안 헤더를 적용합니다.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class StreamSecurityFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String uri = request.getRequestURI();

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

        filterChain.doFilter(request, response);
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
}

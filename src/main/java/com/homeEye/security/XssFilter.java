package com.homeEye.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;

/**
 * 모든 HTTP 요청에 대해 {@link XssRequestWrapper} 및 {@link XssDecode} 를 적용하여
 * 쿼리 파라미터 및 JSON 입력의 XSS 스크립트 공격을 차단하는 서블릿 필터입니다.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class XssFilter extends OncePerRequestFilter {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path == null) {
            return false;
        }
        return path.startsWith("/css/")
                || path.startsWith("/js/")
                || path.startsWith("/images/")
                || path.equals("/favicon.ico");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        XssRequestWrapper wrappedRequest = new XssRequestWrapper(request, objectMapper);
        filterChain.doFilter(wrappedRequest, response);
    }
}

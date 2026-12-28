package com.homeEye.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.*;

class SessionHardeningTest {

    private final StreamSecurityFilter streamSecurityFilter = new StreamSecurityFilter();

    @Test
    @DisplayName("HomeEye 세션 하이재킹 방어: 다른 User-Agent로 세션 쿠키 재사용 시 401 차단 및 HOMEEYE_SID 즉시 만료")
    void hijackedSessionBlockedAndCookieExpired() throws Exception {
        MockHttpServletRequest loginReq = new MockHttpServletRequest("POST", "/bff/auth/login");
        loginReq.addHeader("User-Agent", "Mozilla/5.0 Android Mobile Chrome");
        var session = loginReq.getSession(true);
        session.setAttribute(SessionKeys.JWT_TOKEN, "jwt-token");
        SessionHardening.bindAuthenticatedSession(session, loginReq);

        // 동일 User-Agent + 다른 IP(Wi-Fi -> LTE 이동)는 정상 허용
        MockHttpServletRequest lteReq = new MockHttpServletRequest("POST", "/bff/session/keepalive");
        lteReq.setSession(session);
        lteReq.setRemoteAddr("211.100.200.1");
        lteReq.addHeader("User-Agent", "Mozilla/5.0 Android Mobile Chrome");
        lteReq.addHeader("Host", "localhost:8080");
        lteReq.addHeader("Origin", "http://localhost:8080");
        MockHttpServletResponse lteRes = new MockHttpServletResponse();
        streamSecurityFilter.doFilter(lteReq, lteRes, new MockFilterChain());
        assertEquals(200, lteRes.getStatus());

        // 공격자가 쿠키를 탈취해 다른 User-Agent로 재사용 -> 401 차단 + 쿠키 Max-Age=0
        MockHttpServletRequest attackReq = new MockHttpServletRequest("POST", "/bff/session/keepalive");
        attackReq.setSession(session);
        attackReq.addHeader("User-Agent", "Python-urllib/3.12");
        attackReq.addHeader("Host", "localhost:8080");
        attackReq.addHeader("Origin", "http://localhost:8080");
        MockHttpServletResponse attackRes = new MockHttpServletResponse();
        streamSecurityFilter.doFilter(attackReq, attackRes, new MockFilterChain());

        assertEquals(401, attackRes.getStatus());
        String setCookie = attackRes.getHeader("Set-Cookie");
        assertNotNull(setCookie);
        assertTrue(setCookie.contains("HOMEEYE_SID="));
        assertTrue(setCookie.contains("Max-Age=0"));
    }

    @Test
    @DisplayName("HomeEye HTTPS(X-Forwarded-Proto: https) 환경에서 Set-Cookie에 Secure 플래그 자동 적용")
    void httpsProxyEnforcesSecureCookieFlag() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/");
        req.addHeader("X-Forwarded-Proto", "https");
        MockHttpServletResponse res = new MockHttpServletResponse();

        streamSecurityFilter.doFilter(req, res, (r, resp) ->
                ((jakarta.servlet.http.HttpServletResponse) resp).addHeader("Set-Cookie", "HOMEEYE_SID=abc; Path=/; HttpOnly"));

        String cookie = res.getHeader("Set-Cookie");
        assertNotNull(cookie);
        assertTrue(cookie.contains("; Secure"));
    }

    @Test
    @DisplayName("HomeEye 자동 스캐너·취약 경로 탐색(.env, /onvif, Shodan) 즉시 403 차단")
    void scannerAndProbeRequestsBlocked() throws Exception {
        MockHttpServletRequest probeReq = new MockHttpServletRequest("GET", "/onvif/device_service");
        MockHttpServletResponse probeRes = new MockHttpServletResponse();
        streamSecurityFilter.doFilter(probeReq, probeRes, new MockFilterChain());
        assertEquals(403, probeRes.getStatus());

        MockHttpServletRequest botReq = new MockHttpServletRequest("GET", "/");
        botReq.addHeader("User-Agent", "Mozilla/5.0 (compatible; Shodan/1.0)");
        MockHttpServletResponse botRes = new MockHttpServletResponse();
        streamSecurityFilter.doFilter(botReq, botRes, new MockFilterChain());
        assertEquals(403, botRes.getStatus());
    }

    @Test
    @DisplayName("HomeEye 로그인 API 브루트포스(분당 10회 초과) 429 차단")
    void homeEyeLoginRateLimited() throws Exception {
        streamSecurityFilter.resetRateLimits();
        for (int i = 0; i < 10; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/bff/auth/login");
            req.setRemoteAddr("198.51.100.77");
            req.addHeader("Host", "localhost:8080");
            req.addHeader("Origin", "http://localhost:8080");
            MockHttpServletResponse res = new MockHttpServletResponse();
            streamSecurityFilter.doFilter(req, res, new MockFilterChain());
            assertEquals(200, res.getStatus());
        }

        MockHttpServletRequest blocked = new MockHttpServletRequest("POST", "/bff/auth/login");
        blocked.setRemoteAddr("198.51.100.77");
        blocked.addHeader("Host", "localhost:8080");
        blocked.addHeader("Origin", "http://localhost:8080");
        MockHttpServletResponse blockedRes = new MockHttpServletResponse();
        streamSecurityFilter.doFilter(blocked, blockedRes, new MockFilterChain());
        assertEquals(429, blockedRes.getStatus());
    }
}

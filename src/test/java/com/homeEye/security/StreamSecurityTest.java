package com.homeEye.security;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StreamSecurityTest {

    @Test
    void wsTicketIsOneTimeAndStrictlyBound() {
        WsTicketManager manager = new WsTicketManager();
        String ticket = manager.issueTicket("sess-1", "User@Example.com", "dev-1", "CAMERA", "1.2.3.4");

        // 역할/IP/기기 불일치 시 거부되며 티켓은 1회 소비됨
        assertTrue(manager.consumeAndValidate(ticket, "sess-1", "user@example.com", "dev-1", "VIEWER", "1.2.3.4").isEmpty());
        // 재사용(Replay) 시도 차단
        assertTrue(manager.consumeAndValidate(ticket, "sess-1", "user@example.com", "dev-1", "CAMERA", "1.2.3.4").isEmpty());

        String ticket2 = manager.issueTicket("sess-2", "User@Example.com", "dev-2", "VIEWER", "5.6.7.8");
        assertTrue(manager.consumeAndValidate(ticket2, "sess-2", "user@example.com", "dev-2", "VIEWER", "5.6.7.8").isPresent());
        // 2번째 사용 차단
        assertTrue(manager.consumeAndValidate(ticket2, "sess-2", "user@example.com", "dev-2", "VIEWER", "5.6.7.8").isEmpty());
    }

    @Test
    void sameOriginValidationBlocksCrossSiteAndAllowsTunnel() {
        MockHttpServletRequest localReq = new MockHttpServletRequest();
        localReq.setScheme("http");
        localReq.setServerName("localhost");
        localReq.setServerPort(8080);
        localReq.addHeader("Host", "localhost:8080");

        assertTrue(StreamSecurityFilter.isSameOrigin("http://localhost:8080", localReq));
        assertFalse(StreamSecurityFilter.isSameOrigin("https://evil-attacker.com", localReq));
        assertFalse(StreamSecurityFilter.isSameOrigin("http://localhost:9999", localReq));

        MockHttpServletRequest tunnelReq = new MockHttpServletRequest();
        tunnelReq.setScheme("http");
        tunnelReq.setServerName("localhost");
        tunnelReq.setServerPort(8080);
        tunnelReq.addHeader("X-Forwarded-Proto", "https");
        tunnelReq.addHeader("X-Forwarded-Host", "demo-homeeye.trycloudflare.com");

        assertTrue(StreamSecurityFilter.isSameOrigin("https://demo-homeeye.trycloudflare.com", tunnelReq));
        assertFalse(StreamSecurityFilter.isSameOrigin("https://other.trycloudflare.com", tunnelReq));
    }
}

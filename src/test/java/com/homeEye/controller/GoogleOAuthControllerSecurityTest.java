package com.homeEye.controller;

import com.homeEye.security.DeviceCookieManager;
import com.homeEye.security.SessionKeys;
import com.homeEye.service.DataApiClient;
import com.homeEye.service.GoogleOAuthService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class GoogleOAuthControllerSecurityTest {

    @Mock
    private GoogleOAuthService googleOAuthService;

    @Mock
    private DataApiClient dataApiClient;

    @Mock
    private DeviceCookieManager deviceCookieManager;

    private GoogleOAuthController controller;

    @BeforeEach
    void setUp() {
        controller = new GoogleOAuthController(googleOAuthService, dataApiClient, deviceCookieManager);
    }

    @Test
    void rejectsCsrfStateMismatchAndClearsSessionState() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_STATE, "expected-state");
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_VERIFIER, "verifier-1");
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_NONCE, "nonce-1");
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_EXPIRES_AT, System.currentTimeMillis() + 60_000);
        request.setSession(session);
        MockHttpServletResponse response = new MockHttpServletResponse();

        String view = controller.handleGoogleCallback("valid-code", "attacker-state", null, request, response);

        assertEquals("redirect:/login?oauthError=invalid_state", view);
        assertNull(session.getAttribute(GoogleOAuthController.SESSION_OAUTH_STATE));
        assertNull(session.getAttribute(GoogleOAuthController.SESSION_OAUTH_VERIFIER));
        assertNull(session.getAttribute(GoogleOAuthController.SESSION_OAUTH_NONCE));
        assertTrue(response.getHeader("Cache-Control").contains("no-store"));
        verifyNoInteractions(googleOAuthService, dataApiClient);
    }

    @Test
    void rejectsExpiredOAuthState() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_STATE, "valid-state");
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_VERIFIER, "verifier-1");
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_NONCE, "nonce-1");
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_EXPIRES_AT, System.currentTimeMillis() - 1_000);
        request.setSession(session);
        MockHttpServletResponse response = new MockHttpServletResponse();

        String view = controller.handleGoogleCallback("valid-code", "valid-state", null, request, response);

        assertEquals("redirect:/login?oauthError=invalid_state", view);
        verifyNoInteractions(googleOAuthService, dataApiClient);
    }

    @Test
    void rejectsReplayOfAlreadyConsumedState() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_STATE, "one-time-state");
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_VERIFIER, "verifier-1");
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_NONCE, "nonce-1");
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_REDIRECT_URI, "http://localhost:8080/oauth2/callback/google");
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_EXPIRES_AT, System.currentTimeMillis() + 60_000);
        request.setSession(session);

        when(googleOAuthService.authenticateWithTokens("code-1", "http://localhost:8080/oauth2/callback/google", "verifier-1", "nonce-1"))
                .thenReturn(new GoogleOAuthService.GoogleAuthResult(
                        new GoogleOAuthService.GoogleUserProfile("sub-1", "user@gmail.com", "User"),
                        "google-access-token",
                        "google-refresh-token",
                        9999999999L,
                        true
                ));
        when(deviceCookieManager.resolveOrCreateDeviceId(any(), any(), isNull())).thenReturn("dev-1");
        when(dataApiClient.postInternal(eq("/users/oauth/google"), any()))
                .thenReturn(new DataApiClient.ApiResult(200, "{\"token\":\"jwt-1\",\"refreshToken\":\"rt-1\",\"email\":\"user@gmail.com\"}"));

        String firstResult = controller.handleGoogleCallback("code-1", "one-time-state", null, request, new MockHttpServletResponse());
        assertEquals("redirect:/", firstResult);
        assertEquals("GOOGLE", session.getAttribute(SessionKeys.LOGIN_PROVIDER));
        assertEquals(Boolean.TRUE, session.getAttribute(SessionKeys.GOOGLE_DRIVE_ENABLED));
        assertEquals("google-access-token", session.getAttribute(SessionKeys.GOOGLE_ACCESS_TOKEN));
        assertEquals("google-refresh-token", session.getAttribute(SessionKeys.GOOGLE_REFRESH_TOKEN));

        // 동일 state로 재전송(Replay 공격)
        String replayResult = controller.handleGoogleCallback("code-1", "one-time-state", null, request, new MockHttpServletResponse());
        assertEquals("redirect:/login?oauthError=invalid_state", replayResult);
    }

    @Test
    void rejectsOversizedCodeParameter() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_STATE, "s1");
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_VERIFIER, "v1");
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_NONCE, "n1");
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_EXPIRES_AT, System.currentTimeMillis() + 60_000);
        request.setSession(session);

        String hugeCode = "a".repeat(3000);
        String view = controller.handleGoogleCallback(hugeCode, "s1", null, request, new MockHttpServletResponse());

        assertEquals("redirect:/login?oauthError=invalid_state", view);
        verifyNoInteractions(googleOAuthService);
    }

    @Test
    void rejectsUnsafeExternalHttpRedirectUri() {
        when(googleOAuthService.getConfiguredRedirectUri()).thenReturn("");
        MockHttpServletRequest evilRequest = new MockHttpServletRequest();
        evilRequest.setScheme("http");
        evilRequest.setServerName("evil.example.com");
        evilRequest.setServerPort(80);

        assertNull(controller.resolveSafeRedirectUri(evilRequest));

        MockHttpServletRequest httpsRequest = new MockHttpServletRequest();
        httpsRequest.setScheme("https");
        httpsRequest.setServerName("homeeye.example.com");
        httpsRequest.setServerPort(443);

        assertEquals("https://homeeye.example.com/oauth2/callback/google",
                controller.resolveSafeRedirectUri(httpsRequest));
    }

    @Test
    void handlesAccountConflictWithoutCreatingAuthSession() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_STATE, "s1");
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_VERIFIER, "v1");
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_NONCE, "n1");
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_REDIRECT_URI, "http://localhost:8080/oauth2/callback/google");
        session.setAttribute(GoogleOAuthController.SESSION_OAUTH_EXPIRES_AT, System.currentTimeMillis() + 60_000);
        request.setSession(session);

        when(googleOAuthService.authenticateWithTokens(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new GoogleOAuthService.GoogleAuthResult(
                        new GoogleOAuthService.GoogleUserProfile("sub-attacker", "admin@gmail.com", "Attacker"),
                        "google-access-token",
                        "",
                        9999999999L,
                        true
                ));
        when(deviceCookieManager.resolveOrCreateDeviceId(any(), any(), isNull())).thenReturn("dev-1");
        when(dataApiClient.postInternal(eq("/users/oauth/google"), any()))
                .thenReturn(new DataApiClient.ApiResult(409, "{\"message\":\"관리자 계정은 자동 소셜 연동을 지원하지 않습니다.\"}"));

        String view = controller.handleGoogleCallback("code-1", "s1", null, request, new MockHttpServletResponse());

        assertEquals("redirect:/login?oauthError=account_conflict", view);
        assertNull(session.getAttribute(SessionKeys.JWT_TOKEN));
    }
}

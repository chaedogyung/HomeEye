package com.homeEye.service;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class GoogleOAuthServiceTest {

    private static final String CLIENT_ID = "test-client-id";

    @Test
    void isConfiguredRequiresBothClientIdAndSecret() {
        assertFalse(new GoogleOAuthService("", "", "").isConfigured());
        assertFalse(new GoogleOAuthService(CLIENT_ID, "", "").isConfigured());
        assertTrue(new GoogleOAuthService(CLIENT_ID, "client-secret", "").isConfigured());
    }

    @Test
    void buildAuthorizationUrlIncludesPkceStateAndNonceParameters() {
        GoogleOAuthService service = new GoogleOAuthService(CLIENT_ID, "test-secret", "");
        String verifier = service.generateRandomToken();
        String challenge = service.generateCodeChallenge(verifier);
        String state = service.generateRandomToken();
        String nonce = service.generateRandomToken();

        String url = service.buildAuthorizationUrl(
                "http://localhost:8080/oauth2/callback/google", state, challenge, nonce);

        assertTrue(url.startsWith("https://accounts.google.com/o/oauth2/v2/auth?"));
        assertTrue(url.contains("client_id=" + CLIENT_ID));
        assertTrue(url.contains("response_type=code"));
        assertTrue(url.contains("code_challenge_method=S256"));
        assertTrue(url.contains("state=" + state));
        assertTrue(url.contains("nonce=" + nonce));
        assertTrue(url.contains("code_challenge=" + challenge));
        assertTrue(url.contains("redirect_uri=http%3A%2F%2Flocalhost%3A8080%2Foauth2%2Fcallback%2Fgoogle"));
        assertTrue(url.contains("drive.file"));
        assertTrue(url.contains("access_type=offline"));
    }

    @Test
    void hasDriveFileScopeDetectsLeastPrivilegeDriveScope() {
        GoogleOAuthService service = new GoogleOAuthService(CLIENT_ID, "test-secret", "");
        assertTrue(service.hasDriveFileScope("openid email profile https://www.googleapis.com/auth/drive.file"));
        assertFalse(service.hasDriveFileScope("openid email profile"));
        assertFalse(service.hasDriveFileScope(""));
        assertFalse(service.hasDriveFileScope(null));
    }

    @Test
    void verifyIdTokenClaimsAcceptsValidToken() {
        GoogleOAuthService service = new GoogleOAuthService(CLIENT_ID, "test-secret", "");
        long futureExp = Instant.now().getEpochSecond() + 3600;
        String token = buildFakeJwt(
                "{\"iss\":\"https://accounts.google.com\",\"aud\":\"test-client-id\",\"nonce\":\"nonce-123\","
                        + "\"sub\":\"sub-123\",\"email_verified\":true,\"exp\":" + futureExp + "}");

        assertDoesNotThrow(() -> service.verifyIdTokenClaims(token, "nonce-123", "sub-123"));
    }

    @Test
    void verifyIdTokenClaimsRejectsTamperedIssuerAudienceNonceSubUnverifiedAndExpired() {
        GoogleOAuthService service = new GoogleOAuthService(CLIENT_ID, "test-secret", "");
        long futureExp = Instant.now().getEpochSecond() + 3600;
        long pastExp = Instant.now().getEpochSecond() - 60;

        // 1. 위조된 발급자(iss)
        String badIss = buildFakeJwt("{\"iss\":\"https://evil.example.com\",\"aud\":\"test-client-id\",\"nonce\":\"n1\",\"sub\":\"s1\",\"email_verified\":true,\"exp\":" + futureExp + "}");
        assertThrows(IllegalStateException.class, () -> service.verifyIdTokenClaims(badIss, "n1", "s1"));

        // 2. 타 앱용 토큰(aud 불일치 - Confused Deputy 공격)
        String badAud = buildFakeJwt("{\"iss\":\"https://accounts.google.com\",\"aud\":\"other-app-id\",\"nonce\":\"n1\",\"sub\":\"s1\",\"email_verified\":true,\"exp\":" + futureExp + "}");
        assertThrows(IllegalStateException.class, () -> service.verifyIdTokenClaims(badAud, "n1", "s1"));

        // 3. nonce 불일치 (Replay 공격)
        String badNonce = buildFakeJwt("{\"iss\":\"https://accounts.google.com\",\"aud\":\"test-client-id\",\"nonce\":\"wrong-nonce\",\"sub\":\"s1\",\"email_verified\":true,\"exp\":" + futureExp + "}");
        assertThrows(IllegalStateException.class, () -> service.verifyIdTokenClaims(badNonce, "n1", "s1"));

        // 4. sub 불일치
        String badSub = buildFakeJwt("{\"iss\":\"https://accounts.google.com\",\"aud\":\"test-client-id\",\"nonce\":\"n1\",\"sub\":\"attacker-sub\",\"email_verified\":true,\"exp\":" + futureExp + "}");
        assertThrows(IllegalStateException.class, () -> service.verifyIdTokenClaims(badSub, "n1", "s1"));

        // 5. 이메일 미인증 계정
        String unverified = buildFakeJwt("{\"iss\":\"https://accounts.google.com\",\"aud\":\"test-client-id\",\"nonce\":\"n1\",\"sub\":\"s1\",\"email_verified\":false,\"exp\":" + futureExp + "}");
        assertThrows(IllegalStateException.class, () -> service.verifyIdTokenClaims(unverified, "n1", "s1"));

        // 6. 만료된 토큰
        String expired = buildFakeJwt("{\"iss\":\"https://accounts.google.com\",\"aud\":\"test-client-id\",\"nonce\":\"n1\",\"sub\":\"s1\",\"email_verified\":true,\"exp\":" + pastExp + "}");
        assertThrows(IllegalStateException.class, () -> service.verifyIdTokenClaims(expired, "n1", "s1"));
    }

    private String buildFakeJwt(String payloadJson) {
        String header = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"RS256\"}".getBytes(StandardCharsets.UTF_8));
        String payload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        return header + "." + payload + ".signature";
    }
}

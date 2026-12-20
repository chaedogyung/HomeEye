package com.homeEye.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Google OAuth 2.0 (Authorization Code + PKCE S256) 인증 처리 서비스입니다.
 */
@Service
public class GoogleOAuthService {

    private static final String GOOGLE_AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth";
    private static final String GOOGLE_TOKEN_URL = "https://oauth2.googleapis.com/token";
    private static final String GOOGLE_USERINFO_URL = "https://openidconnect.googleapis.com/v1/userinfo";
    public static final String DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file";
    private static final String OAUTH_SCOPES = "openid email profile " + DRIVE_FILE_SCOPE;

    private final String clientId;
    private final String clientSecret;
    private final String configuredRedirectUri;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final SecureRandom secureRandom = new SecureRandom();

    public record GoogleUserProfile(String sub, String email, String name) {
    }

    public record GoogleAuthResult(
            GoogleUserProfile profile,
            String accessToken,
            String refreshToken,
            long expiresAtEpochSeconds,
            boolean driveScopeGranted) {
    }

    public record RefreshedToken(String accessToken, long expiresAtEpochSeconds) {
    }

    private record TokenExchangeResult(
            String accessToken,
            String idToken,
            String refreshToken,
            long expiresAtEpochSeconds,
            String scope) {
    }

    public GoogleOAuthService(
            @Value("${homeeye.oauth.google.client-id:}") String clientId,
            @Value("${homeeye.oauth.google.client-secret:}") String clientSecret,
            @Value("${homeeye.oauth.google.redirect-uri:}") String configuredRedirectUri) {
        this.clientId = clientId != null ? clientId.trim() : "";
        this.clientSecret = clientSecret != null ? clientSecret.trim() : "";
        this.configuredRedirectUri = configuredRedirectUri != null ? configuredRedirectUri.trim() : "";
        this.httpClient = buildHttpClient();
    }

    /**
     * Java 기본 cacerts와 Windows 시스템 루트 인증서(Windows-ROOT)를 함께 신뢰하는 HttpClient를 생성합니다.
     * 사내 보안 프록시 환경에서도 SSL 검증을 우회하지 않고 안전하게 Google OAuth API와 통신합니다.
     */
    private HttpClient buildHttpClient() {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10));
        SSLContext sslContext = createCompositeSslContext();
        if (sslContext != null) {
            builder.sslContext(sslContext);
        }
        return builder.build();
    }

    private SSLContext createCompositeSslContext() {
        try {
            List<X509TrustManager> trustManagers = new ArrayList<>();
            X509TrustManager defaultTm = loadX509TrustManager(null);
            if (defaultTm != null) {
                trustManagers.add(defaultTm);
            }

            try {
                KeyStore windowsRoot = KeyStore.getInstance("Windows-ROOT");
                windowsRoot.load(null, null);
                X509TrustManager windowsTm = loadX509TrustManager(windowsRoot);
                if (windowsTm != null) {
                    trustManagers.add(windowsTm);
                }
            } catch (Exception ignored) {
                // Linux/macOS 등 Windows-ROOT가 없는 환경에서는 기본 cacerts만 사용
            }

            if (trustManagers.size() <= 1) {
                return null;
            }

            X509TrustManager compositeTm = new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                    CertificateException lastError = null;
                    for (X509TrustManager tm : trustManagers) {
                        try {
                            tm.checkClientTrusted(chain, authType);
                            return;
                        } catch (CertificateException e) {
                            lastError = e;
                        }
                    }
                    throw lastError != null ? lastError : new CertificateException("Client certificate not trusted");
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                    CertificateException lastError = null;
                    for (X509TrustManager tm : trustManagers) {
                        try {
                            tm.checkServerTrusted(chain, authType);
                            return;
                        } catch (CertificateException e) {
                            lastError = e;
                        }
                    }
                    throw lastError != null ? lastError : new CertificateException("Server certificate not trusted");
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    List<X509Certificate> issuers = new ArrayList<>();
                    for (X509TrustManager tm : trustManagers) {
                        issuers.addAll(Arrays.asList(tm.getAcceptedIssuers()));
                    }
                    return issuers.toArray(new X509Certificate[0]);
                }
            };

            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{compositeTm}, null);
            return context;
        } catch (Exception e) {
            return null;
        }
    }

    private X509TrustManager loadX509TrustManager(KeyStore keyStore) throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(keyStore);
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager x509) {
                return x509;
            }
        }
        return null;
    }

    public boolean isConfigured() {
        return !clientId.isBlank() && !clientSecret.isBlank();
    }

    public String getConfiguredRedirectUri() {
        return configuredRedirectUri;
    }

    /**
     * Windows-ROOT + 기본 cacerts 신뢰 설정이 적용된 공용 HttpClient를 반환합니다.
     */
    public HttpClient getHttpClient() {
        return httpClient;
    }

    public String generateRandomToken() {
        byte[] bytes = new byte[32];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public String generateCodeChallenge(String codeVerifier) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(codeVerifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(hashed);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }

    public String buildAuthorizationUrl(String redirectUri, String state, String codeChallenge, String nonce) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("client_id", clientId);
        params.put("redirect_uri", redirectUri);
        params.put("response_type", "code");
        params.put("scope", OAUTH_SCOPES);
        params.put("access_type", "offline");
        params.put("include_granted_scopes", "true");
        params.put("state", state);
        params.put("nonce", nonce);
        params.put("code_challenge", codeChallenge);
        params.put("code_challenge_method", "S256");
        params.put("prompt", "select_account consent");

        return GOOGLE_AUTH_URL + "?" + toFormUrlEncoded(params);
    }

    public GoogleUserProfile authenticate(String authorizationCode,
                                          String redirectUri,
                                          String codeVerifier,
                                          String expectedNonce) {
        return authenticateWithTokens(authorizationCode, redirectUri, codeVerifier, expectedNonce).profile();
    }

    /**
     * Google OAuth 인증 코드 교환, id_token 보안 검증 및 Google Drive 업로드용 토큰 정보를 함께 반환합니다.
     */
    public GoogleAuthResult authenticateWithTokens(String authorizationCode,
                                                   String redirectUri,
                                                   String codeVerifier,
                                                   String expectedNonce) {
        TokenExchangeResult tokens = exchangeCodeForTokens(authorizationCode, redirectUri, codeVerifier);
        GoogleUserProfile profile = fetchUserProfile(tokens.accessToken());
        verifyIdTokenClaims(tokens.idToken(), expectedNonce, profile.sub());
        boolean driveGranted = hasDriveFileScope(tokens.scope());
        return new GoogleAuthResult(
                profile,
                tokens.accessToken(),
                tokens.refreshToken(),
                tokens.expiresAtEpochSeconds(),
                driveGranted
        );
    }

    /**
     * Google OAuth refresh_token으로 만료된 액세스 토큰을 갱신합니다.
     */
    public RefreshedToken refreshAccessToken(String refreshToken) {
        if (refreshToken == null || refreshToken.isBlank()) {
            throw new IllegalStateException("Google refresh_token is missing");
        }
        try {
            Map<String, String> form = new LinkedHashMap<>();
            form.put("client_id", clientId);
            form.put("client_secret", clientSecret);
            form.put("refresh_token", refreshToken);
            form.put("grant_type", "refresh_token");

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(GOOGLE_TOKEN_URL))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(toFormUrlEncoded(form), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("Google token refresh failed with status " + response.statusCode());
            }

            JsonNode json = objectMapper.readTree(response.body());
            String accessToken = json.hasNonNull("access_token") ? json.get("access_token").asString("") : "";
            long expiresIn = json.hasNonNull("expires_in") ? json.get("expires_in").asLong(3600L) : 3600L;
            if (accessToken.isBlank()) {
                throw new IllegalStateException("Google token refresh response missing access_token");
            }
            long expiresAt = Instant.now().getEpochSecond() + Math.max(60L, expiresIn);
            return new RefreshedToken(accessToken, expiresAt);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Google token refresh error", e);
        }
    }

    public boolean hasDriveFileScope(String grantedScope) {
        if (grantedScope == null || grantedScope.isBlank()) {
            return false;
        }
        for (String token : grantedScope.trim().split("\\s+")) {
            if (DRIVE_FILE_SCOPE.equals(token) || "https://www.googleapis.com/auth/drive".equals(token)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Google Token Endpoint(TLS)에서 직접 발급받은 OIDC id_token의 핵심 보안 클레임을 교차 검증합니다.
     * - iss(발급자), aud(우리 client_id), nonce(세션 1회용 난수), sub(userinfo 일치), email_verified, exp(만료)
     */
    void verifyIdTokenClaims(String idToken, String expectedNonce, String expectedSub) {
        if (idToken == null || idToken.isBlank()) {
            throw new IllegalStateException("Google id_token is missing");
        }
        String[] parts = idToken.split("\\.");
        if (parts.length != 3) {
            throw new IllegalStateException("Invalid Google id_token format");
        }
        try {
            byte[] payloadBytes = Base64.getUrlDecoder().decode(parts[1]);
            JsonNode claims = objectMapper.readTree(payloadBytes);

            String iss = claims.hasNonNull("iss") ? claims.get("iss").asString("") : "";
            if (!"https://accounts.google.com".equals(iss) && !"accounts.google.com".equals(iss)) {
                throw new IllegalStateException("Invalid id_token issuer");
            }

            String aud = claims.hasNonNull("aud") ? claims.get("aud").asString("") : "";
            if (!constantTimeEquals(aud, clientId)) {
                throw new IllegalStateException("Invalid id_token audience");
            }

            String nonce = claims.hasNonNull("nonce") ? claims.get("nonce").asString("") : "";
            if (expectedNonce == null || expectedNonce.isBlank() || !constantTimeEquals(nonce, expectedNonce)) {
                throw new IllegalStateException("Invalid id_token nonce");
            }

            String sub = claims.hasNonNull("sub") ? claims.get("sub").asString("") : "";
            if (expectedSub == null || expectedSub.isBlank() || !constantTimeEquals(sub, expectedSub)) {
                throw new IllegalStateException("id_token sub mismatch");
            }

            boolean emailVerified = claims.hasNonNull("email_verified") && claims.get("email_verified").asBoolean(false);
            if (!emailVerified) {
                throw new IllegalStateException("id_token email not verified");
            }

            long exp = claims.hasNonNull("exp") ? claims.get("exp").asLong(0L) : 0L;
            if (exp <= Instant.now().getEpochSecond()) {
                throw new IllegalStateException("id_token has expired");
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to verify Google id_token", e);
        }
    }

    private boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8)
        );
    }

    private TokenExchangeResult exchangeCodeForTokens(String authorizationCode, String redirectUri, String codeVerifier) {
        try {
            Map<String, String> form = new LinkedHashMap<>();
            form.put("code", authorizationCode);
            form.put("client_id", clientId);
            form.put("client_secret", clientSecret);
            form.put("redirect_uri", redirectUri);
            form.put("grant_type", "authorization_code");
            form.put("code_verifier", codeVerifier);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(GOOGLE_TOKEN_URL))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(toFormUrlEncoded(form), StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("Google token exchange failed with status " + response.statusCode());
            }

            JsonNode json = objectMapper.readTree(response.body());
            String accessToken = json.hasNonNull("access_token") ? json.get("access_token").asString("") : "";
            String idToken = json.hasNonNull("id_token") ? json.get("id_token").asString("") : "";
            String refreshToken = json.hasNonNull("refresh_token") ? json.get("refresh_token").asString("") : "";
            long expiresIn = json.hasNonNull("expires_in") ? json.get("expires_in").asLong(3600L) : 3600L;
            String scope = json.hasNonNull("scope") ? json.get("scope").asString("") : "";
            if (accessToken.isBlank() || idToken.isBlank()) {
                throw new IllegalStateException("Google token response missing access_token or id_token");
            }
            long expiresAt = Instant.now().getEpochSecond() + Math.max(60L, expiresIn);
            return new TokenExchangeResult(accessToken, idToken, refreshToken, expiresAt, scope);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Google token exchange error", e);
        }
    }

    private GoogleUserProfile fetchUserProfile(String accessToken) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(GOOGLE_USERINFO_URL))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + accessToken)
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("Google userinfo request failed with status " + response.statusCode());
            }

            JsonNode json = objectMapper.readTree(response.body());
            String sub = json.hasNonNull("sub") ? json.get("sub").asString("").trim() : "";
            String email = json.hasNonNull("email") ? json.get("email").asString("").trim() : "";
            boolean emailVerified = json.hasNonNull("email_verified") && json.get("email_verified").asBoolean(false);
            String name = json.hasNonNull("name") ? json.get("name").asString("").trim() : "";

            if (sub.isBlank() || email.isBlank() || !emailVerified) {
                throw new IllegalStateException("Google account does not have a verified email");
            }

            return new GoogleUserProfile(sub, email, name);
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Google userinfo fetch error", e);
        }
    }

    private String toFormUrlEncoded(Map<String, String> params) {
        return params.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)
                        + "=" + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }
}

package com.homeEye.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 브라우저가 내부 데이터 서버(:8081)에 직접 접근하거나 JWT를 보유하지 않도록
 * HomeEye 백엔드에서 HomeEyeData API를 대신 호출하는 내부 클라이언트입니다.
 */
@Service
public class DataApiClient {

    private final String baseUrl;
    private final String internalApiSecret;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ExecutorService asyncLogExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "homeeye-access-log");
        t.setDaemon(true);
        return t;
    });

    public record ApiResult(int statusCode, String body) {
        public boolean isOk() {
            return statusCode >= 200 && statusCode < 300;
        }
    }

    public record RegisteredDeviceInfo(String deviceId, String deviceName, String deviceRole) {
    }

    public DataApiClient(
            @Value("${homeeye.data-api.url}") String baseUrl,
            @Value("${homeeye.internal-api.secret:}") String internalApiSecret) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.internalApiSecret = internalApiSecret;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    public ApiResult postPublic(String path, Object payload) {
        return sendPost(path, null, null, payload);
    }

    public ApiResult postAuthorized(String path, String jwtToken, Object payload) {
        return sendPost(path, jwtToken, null, payload);
    }

    public ApiResult postInternal(String path, Object payload) {
        return sendPost(path, null, internalApiSecret, payload);
    }

    public ApiResult getPublic(String path) {
        return sendGet(path, null);
    }

    public ApiResult getAuthorized(String path, String jwtToken) {
        return sendGet(path, jwtToken);
    }

    public void recordAccessLogAsync(String jwtToken,
                                     String deviceId,
                                     String deviceName,
                                     String eventType,
                                     String connectionMode,
                                     String clientIp) {
        if (jwtToken == null || jwtToken.isBlank() || eventType == null || eventType.isBlank()) {
            return;
        }
        Map<String, Object> payload = new HashMap<>();
        payload.put("deviceId", deviceId);
        payload.put("deviceName", deviceName);
        payload.put("eventType", eventType);
        payload.put("connectionMode", connectionMode);
        payload.put("clientIp", clientIp);

        asyncLogExecutor.submit(() -> {
            try {
                postAuthorized("/api/logs", jwtToken, payload);
            } catch (Exception ignored) {
            }
        });
    }

    public java.util.Optional<RegisteredDeviceInfo> fetchRegisteredDevice(String jwtToken, String deviceId) {
        if (jwtToken == null || jwtToken.isBlank() || deviceId == null || deviceId.isBlank()) {
            return java.util.Optional.empty();
        }
        try {
            ApiResult res = postAuthorized("/api/devices/check", jwtToken, Map.of("deviceId", deviceId));
            if (res.isOk() && res.body() != null && !res.body().isBlank()) {
                JsonNode node = objectMapper.readTree(res.body());
                String name = node.hasNonNull("deviceName") ? node.get("deviceName").asString("") : "";
                String role = node.hasNonNull("deviceRole") ? node.get("deviceRole").asString("") : "";
                return java.util.Optional.of(new RegisteredDeviceInfo(deviceId, name, role));
            }
        } catch (Exception ignored) {
        }
        return java.util.Optional.empty();
    }

    public String fetchDeviceName(String jwtToken, String deviceId) {
        return fetchRegisteredDevice(jwtToken, deviceId)
                .map(RegisteredDeviceInfo::deviceName)
                .filter(name -> name != null && !name.isBlank())
                .orElse("카메라");
    }

    private ApiResult sendPost(String path, String jwtToken, String internalSecret, Object payload) {
        try {
            String json = payload == null ? "{}" : objectMapper.writeValueAsString(payload);
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));

            if (jwtToken != null && !jwtToken.isBlank()) {
                builder.header("Authorization", "Bearer " + jwtToken);
            }
            if (internalSecret != null && !internalSecret.isBlank()) {
                builder.header("X-HomeEye-Internal-Secret", internalSecret);
            }

            HttpResponse<String> response = httpClient.send(
                    builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
            );
            return new ApiResult(response.statusCode(), response.body());
        } catch (Exception e) {
            return new ApiResult(502, "데이터 서버 연결에 실패했습니다.");
        }
    }

    private ApiResult sendGet(String path, String jwtToken) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(10))
                    .header("Accept", "application/json")
                    .GET();

            if (jwtToken != null && !jwtToken.isBlank()) {
                builder.header("Authorization", "Bearer " + jwtToken);
            }

            HttpResponse<String> response = httpClient.send(
                    builder.build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
            );
            return new ApiResult(response.statusCode(), response.body());
        } catch (Exception e) {
            return new ApiResult(502, "데이터 서버 연결에 실패했습니다.");
        }
    }
}

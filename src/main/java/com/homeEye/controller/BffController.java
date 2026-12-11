package com.homeEye.controller;

import com.homeEye.security.CryptoUtil;
import com.homeEye.security.DeviceCookieManager;
import com.homeEye.security.SessionKeys;
import com.homeEye.service.DataApiClient;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 브라우저가 JWT 토큰, 사용자 이메일, 원본 deviceId, 내부 API 서버 주소(:8081)를
 * 직접 보유하거나 노출하지 않도록 중계하는 BFF(Backend-For-Frontend) 컨트롤러입니다.
 * - 인증 상태/계정 정보: 서버 HttpSession 으로 관리 (HttpOnly JSESSIONID)
 * - 기기 식별자: AES-256-GCM 암호화된 HttpOnly 쿠키(HE_DID)로 관리
 * - 화면에 어쩔 수 없이 전달되는 기기 식별자: AES-256-GCM 암호화 토큰(deviceToken)으로 변환
 */
@RestController
@RequestMapping("/bff")
@RequiredArgsConstructor
public class BffController {

    private final DataApiClient dataApiClient;
    private final DeviceCookieManager deviceCookieManager;
    private final CryptoUtil cryptoUtil;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${homeeye.webrtc.turn-url}")
    private String turnUrl;

    @Value("${homeeye.webrtc.turn-username}")
    private String turnUsername;

    @Value("${homeeye.webrtc.turn-credential}")
    private String turnCredential;

    @PostMapping("/auth/signup")
    public ResponseEntity<String> signup(@RequestBody Map<String, Object> body) {
        Map<String, Object> forward = new HashMap<>();
        forward.put("nickname", body.get("nickname"));
        forward.put("email", body.get("email"));
        forward.put("password", body.get("password"));

        DataApiClient.ApiResult res = dataApiClient.postPublic("/users/new", forward);
        return ResponseEntity.status(res.statusCode()).body(res.body());
    }

    @PostMapping("/auth/login")
    public ResponseEntity<?> login(@RequestBody Map<String, Object> body,
                                   HttpServletRequest request,
                                   HttpServletResponse response) {
        String email = body.get("email") != null ? String.valueOf(body.get("email")).trim() : "";
        String password = body.get("password") != null ? String.valueOf(body.get("password")) : "";
        String legacyDeviceId = body.get("legacyDeviceId") != null ? String.valueOf(body.get("legacyDeviceId")) : null;

        DataApiClient.ApiResult res = dataApiClient.postPublic("/users/login", Map.of(
                "email", email,
                "password", password
        ));

        if (!res.isOk()) {
            return ResponseEntity.status(res.statusCode())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(res.body());
        }

        try {
            JsonNode json = objectMapper.readTree(res.body());
            String jwtToken = json.hasNonNull("token") ? json.get("token").asText() : null;
            if (jwtToken == null || jwtToken.isBlank()) {
                return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                        .body(Map.of("message", "인증 토큰 발급 처리에 실패했습니다."));
            }

            // 세션 고정 공격 방지: 기존 세션이 있으면 세션 ID 재발급
            HttpSession existing = request.getSession(false);
            if (existing != null) {
                request.changeSessionId();
            }
            HttpSession session = request.getSession(true);
            session.setAttribute(SessionKeys.JWT_TOKEN, jwtToken);
            session.setAttribute(SessionKeys.USER_EMAIL, email);

            // 기기 ID도 암호화 HttpOnly 쿠키로 보장
            deviceCookieManager.resolveOrCreateDeviceId(request, response, legacyDeviceId);

            // 브라우저에는 JWT나 이메일을 내려주지 않음
            return ResponseEntity.ok(Map.of("message", "로그인 성공"));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("message", "로그인 처리 중 오류가 발생했습니다."));
        }
    }

    @PostMapping("/auth/logout")
    public ResponseEntity<Map<String, String>> logout(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        return ResponseEntity.ok(Map.of("message", "로그아웃 되었습니다."));
    }

    @PostMapping("/session/init")
    public ResponseEntity<Map<String, Object>> initSession(@RequestBody(required = false) Map<String, Object> body,
                                                           HttpServletRequest request,
                                                           HttpServletResponse response) {
        String legacyDeviceId = (body != null && body.get("legacyDeviceId") != null)
                ? String.valueOf(body.get("legacyDeviceId")) : null;

        // 비로그인 상태라도 기기 쿠키는 미리 암호화 HttpOnly 쿠키로 발급/마이그레이션
        String myDeviceId = deviceCookieManager.resolveOrCreateDeviceId(request, response, legacyDeviceId);

        HttpSession session = request.getSession(false);
        String jwtToken = getSessionJwt(session);
        if (jwtToken == null) {
            return ResponseEntity.ok(Map.of("authenticated", false));
        }

        DataApiClient.ApiResult res = dataApiClient.postAuthorized("/api/devices/list", jwtToken, null);
        if (res.statusCode() == 401) {
            session.invalidate();
            return ResponseEntity.ok(Map.of("authenticated", false));
        }
        if (!res.isOk()) {
            return ResponseEntity.status(res.statusCode()).body(Map.of(
                    "authenticated", true,
                    "devices", List.of()
            ));
        }

        List<Map<String, Object>> sanitizedDevices = sanitizeDeviceList(res.body(), myDeviceId);
        Map<String, Object> currentDevice = sanitizedDevices.stream()
                .filter(d -> Boolean.TRUE.equals(d.get("current")))
                .findFirst()
                .orElse(null);

        Map<String, Object> result = new HashMap<>();
        result.put("authenticated", true);
        result.put("currentDevice", currentDevice);
        result.put("devices", sanitizedDevices);
        return ResponseEntity.ok(result);
    }

    @PostMapping("/devices/list")
    public ResponseEntity<?> listDevices(@RequestBody(required = false) Map<String, Object> body,
                                         HttpServletRequest request,
                                         HttpServletResponse response) {
        HttpSession session = request.getSession(false);
        String jwtToken = getSessionJwt(session);
        if (jwtToken == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }

        String legacyDeviceId = (body != null && body.get("legacyDeviceId") != null)
                ? String.valueOf(body.get("legacyDeviceId")) : null;
        String myDeviceId = deviceCookieManager.resolveOrCreateDeviceId(request, response, legacyDeviceId);

        DataApiClient.ApiResult res = dataApiClient.postAuthorized("/api/devices/list", jwtToken, null);
        if (res.statusCode() == 401) {
            session.invalidate();
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }
        if (!res.isOk()) {
            return ResponseEntity.status(res.statusCode()).body(res.body());
        }

        return ResponseEntity.ok(sanitizeDeviceList(res.body(), myDeviceId));
    }

    @PostMapping("/devices/register")
    public ResponseEntity<String> registerDevice(@RequestBody Map<String, Object> body,
                                                 HttpServletRequest request,
                                                 HttpServletResponse response) {
        HttpSession session = request.getSession(false);
        String jwtToken = getSessionJwt(session);
        if (jwtToken == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }

        String legacyDeviceId = body.get("legacyDeviceId") != null ? String.valueOf(body.get("legacyDeviceId")) : null;
        String myDeviceId = deviceCookieManager.resolveOrCreateDeviceId(request, response, legacyDeviceId);

        Map<String, Object> forward = new HashMap<>();
        forward.put("deviceId", myDeviceId);
        forward.put("deviceName", body.get("deviceName"));
        forward.put("deviceRole", body.get("deviceRole"));
        forward.put("forceReplace", Boolean.TRUE.equals(body.get("forceReplace")));

        DataApiClient.ApiResult res = dataApiClient.postAuthorized("/api/devices", jwtToken, forward);
        if (res.statusCode() == 401) {
            session.invalidate();
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }
        return ResponseEntity.status(res.statusCode()).body(res.body());
    }

    @PostMapping("/devices/delete")
    public ResponseEntity<String> deleteDevice(@RequestBody Map<String, Object> body,
                                               HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        String jwtToken = getSessionJwt(session);
        if (jwtToken == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }

        String deviceToken = body.get("deviceToken") != null ? String.valueOf(body.get("deviceToken")) : null;
        Optional<String> rawDeviceIdOpt = cryptoUtil.tryDecrypt(deviceToken);
        if (rawDeviceIdOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body("유효하지 않은 기기 토큰입니다.");
        }

        DataApiClient.ApiResult res = dataApiClient.postAuthorized(
                "/api/devices/delete",
                jwtToken,
                Map.of("deviceId", rawDeviceIdOpt.get())
        );
        if (res.statusCode() == 401) {
            session.invalidate();
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }
        return ResponseEntity.status(res.statusCode()).body(res.body());
    }

    /**
     * 특정 카메라 클릭 시 URL 쿼리스트링(?cameraId=...) 대신
     * 서버 세션에 포커스 대상을 저장하여 기기 ID가 주소창에 노출되지 않도록 합니다.
     */
    @PostMapping("/viewer/focus")
    public ResponseEntity<String> setViewerFocus(@RequestBody Map<String, Object> body,
                                                 HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        String jwtToken = getSessionJwt(session);
        if (jwtToken == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }

        String deviceToken = body.get("deviceToken") != null ? String.valueOf(body.get("deviceToken")) : null;
        Optional<String> rawDeviceIdOpt = cryptoUtil.tryDecrypt(deviceToken);
        if (rawDeviceIdOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body("유효하지 않은 기기 토큰입니다.");
        }

        session.setAttribute(SessionKeys.FOCUS_CAMERA_ID, rawDeviceIdOpt.get());
        return ResponseEntity.ok("OK");
    }

    /**
     * 인증된 세션 사용자에게만 WebRTC ICE/TURN 서버 설정을 내려줍니다.
     */
    @PostMapping("/webrtc/config")
    public ResponseEntity<?> getWebRtcConfig(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        String jwtToken = getSessionJwt(session);
        if (jwtToken == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }

        List<Map<String, Object>> iceServers = List.of(
                Map.of("urls", "stun:stun.l.google.com:19302"),
                Map.of("urls", "stun:stun1.l.google.com:19302"),
                Map.of(
                        "urls", turnUrl,
                        "username", turnUsername,
                        "credential", turnCredential
                )
        );

        Map<String, Object> payload = new HashMap<>();
        payload.put("iceServers", iceServers);

        deviceCookieManager.resolveDeviceId(request).ifPresent(deviceId -> {
            String name = dataApiClient.fetchDeviceName(jwtToken, deviceId);
            payload.put("deviceName", name);
        });

        return ResponseEntity.ok(payload);
    }

    private String getSessionJwt(HttpSession session) {
        if (session == null) return null;
        Object token = session.getAttribute(SessionKeys.JWT_TOKEN);
        return (token instanceof String s && !s.isBlank()) ? s : null;
    }

    private List<Map<String, Object>> sanitizeDeviceList(String rawJson, String myDeviceId) {
        List<Map<String, Object>> sanitized = new ArrayList<>();
        if (rawJson == null || rawJson.isBlank()) {
            return sanitized;
        }
        try {
            JsonNode root = objectMapper.readTree(rawJson);
            if (!root.isArray()) return sanitized;

            for (JsonNode node : root) {
                String rawDeviceId = node.hasNonNull("deviceId") ? node.get("deviceId").asText() : null;
                if (rawDeviceId == null || rawDeviceId.isBlank()) continue;

                Map<String, Object> item = new HashMap<>();
                // 원본 deviceId 대신 AES-256-GCM 암호화 토큰만 브라우저로 전달
                item.put("deviceToken", cryptoUtil.encrypt(rawDeviceId));
                item.put("deviceName", node.hasNonNull("deviceName") ? node.get("deviceName").asText() : "기기");
                item.put("deviceRole", node.hasNonNull("deviceRole") ? node.get("deviceRole").asText() : "UNASSIGNED");
                item.put("current", rawDeviceId.equals(myDeviceId));
                sanitized.add(item);
            }
        } catch (Exception ignored) {
        }
        return sanitized;
    }
}

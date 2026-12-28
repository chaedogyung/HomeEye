package com.homeEye.controller;

import com.homeEye.handler.SignalingHandler;
import com.homeEye.security.CryptoUtil;
import com.homeEye.security.DeviceCookieManager;
import com.homeEye.security.SessionHardening;
import com.homeEye.security.SessionKeys;
import com.homeEye.security.WsTicketManager;
import com.homeEye.security.XssDecode;
import com.homeEye.service.DataApiClient;
import com.homeEye.service.GoogleDriveService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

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
    private final SignalingHandler signalingHandler;
    private final WsTicketManager wsTicketManager;
    private final GoogleDriveService googleDriveService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${homeeye.drive.segment-seconds:60}")
    private int driveSegmentSeconds;

    @Value("${homeeye.webrtc.stun-urls:stun:stun.l.google.com:19302,stun:stun1.l.google.com:19302}")
    private String stunUrls;

    @Value("${homeeye.webrtc.turn-urls:}")
    private String turnUrls;

    @Value("${homeeye.webrtc.turn-url:}")
    private String turnUrl;

    @Value("${homeeye.webrtc.turn-username:}")
    private String turnUsername;

    @Value("${homeeye.webrtc.turn-credential:}")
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

        // 기기 ID를 먼저 확정하여 기기별 리프레시 토큰 테이블(user_refresh_token)에 정확히 매핑
        String myDeviceId = deviceCookieManager.resolveOrCreateDeviceId(request, response, legacyDeviceId);
        String clientIp = resolveClientIp(request);

        Map<String, Object> loginPayload = new HashMap<>();
        loginPayload.put("email", email);
        loginPayload.put("password", password);
        loginPayload.put("deviceId", myDeviceId);
        loginPayload.put("clientIp", clientIp);

        DataApiClient.ApiResult res = dataApiClient.postPublic("/users/login", loginPayload);

        if (!res.isOk()) {
            return ResponseEntity.status(res.statusCode())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(res.body());
        }

        try {
            JsonNode json = objectMapper.readTree(res.body());
            String jwtToken = json.hasNonNull("token") ? json.get("token").asString("") : null;
            String refreshToken = json.hasNonNull("refreshToken") ? json.get("refreshToken").asString("") : null;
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
            if (refreshToken != null && !refreshToken.isBlank()) {
                session.setAttribute(SessionKeys.REFRESH_TOKEN, refreshToken);
            }
            session.setAttribute(SessionKeys.USER_EMAIL, email.trim().toLowerCase(Locale.ROOT));
            session.setAttribute(SessionKeys.LOGIN_PROVIDER, "LOCAL");
            session.setAttribute(SessionKeys.GOOGLE_DRIVE_ENABLED, false);
            session.removeAttribute(SessionKeys.GOOGLE_DRIVE_OPT_IN);
            session.removeAttribute(SessionKeys.GOOGLE_ACCESS_TOKEN);
            session.removeAttribute(SessionKeys.GOOGLE_REFRESH_TOKEN);
            session.removeAttribute(SessionKeys.GOOGLE_TOKEN_EXPIRES_AT);
            SessionHardening.bindAuthenticatedSession(session, request);

            // 브라우저에는 JWT·리프레시 토큰·이메일을 내려주지 않음
            return ResponseEntity.ok(Map.of("message", "로그인 성공"));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("message", "로그인 처리 중 오류가 발생했습니다."));
        }
    }

    @PostMapping("/auth/logout")
    public ResponseEntity<Map<String, String>> logout(HttpServletRequest request, HttpServletResponse response) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            String jwtToken = getSessionJwt(session);
            String refreshToken = getSessionRefreshToken(session);
            String email = getSessionEmail(session);
            if (jwtToken != null) {
                Map<String, Object> payload = new HashMap<>();
                if (refreshToken != null) {
                    payload.put("refreshToken", refreshToken);
                }
                dataApiClient.postAuthorized("/api/auth/logout", jwtToken, payload);
            }
            deviceCookieManager.resolveDeviceId(request)
                    .ifPresent(deviceId -> signalingHandler.disconnectDeviceSessions(email, deviceId));
            session.invalidate();
        }
        SessionHardening.expireSessionCookie(request, response);
        return ResponseEntity.ok(Map.of("message", "로그아웃 되었습니다."));
    }

    /**
     * 계정에 로그인된 모든 기기의 토큰을 DB에서 즉시 무효화하고 활성 WebSocket 연결을 종료합니다.
     */
    @PostMapping("/auth/logout-all")
    public ResponseEntity<?> logoutAll(HttpServletRequest request, HttpServletResponse response) {
        HttpSession session = request.getSession(false);
        if (getSessionJwt(session) == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "로그인이 필요합니다."));
        }

        String email = getSessionEmail(session);
        String myDeviceId = deviceCookieManager.resolveDeviceId(request).orElse(null);
        DataApiClient.ApiResult res = postAuthorizedWithRefresh(session, request, myDeviceId, "/api/auth/logout-all", null);

        signalingHandler.disconnectUserSessions(email);
        session.invalidate();
        SessionHardening.expireSessionCookie(request, response);

        if (res.statusCode() == 401) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "이미 만료된 세션입니다."));
        }
        return ResponseEntity.ok(Map.of("message", "모든 기기에서 원격 로그아웃되었습니다."));
    }

    /**
     * 특정 기기(분실/외부 기기)의 토큰을 즉시 원격 무효화하고 실시간 스트리밍 연결을 끊습니다.
     */
    @PostMapping("/auth/logout-device")
    public ResponseEntity<?> logoutDevice(@RequestBody Map<String, Object> body,
                                          HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (getSessionJwt(session) == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }

        String deviceToken = body.get("deviceToken") != null ? String.valueOf(body.get("deviceToken")) : null;
        Optional<String> rawDeviceIdOpt = cryptoUtil.tryDecrypt(deviceToken);
        if (rawDeviceIdOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body("유효하지 않은 기기 토큰입니다.");
        }

        String targetDeviceId = rawDeviceIdOpt.get();
        String myDeviceId = deviceCookieManager.resolveDeviceId(request).orElse(null);
        DataApiClient.ApiResult res = postAuthorizedWithRefresh(
                session, request, myDeviceId, "/api/auth/logout-device", Map.of("deviceId", targetDeviceId));
        if (res.statusCode() == 401) {
            session.invalidate();
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }

        signalingHandler.disconnectDeviceSessions(getSessionEmail(session), targetDeviceId);
        return ResponseEntity.status(res.statusCode()).body(res.body());
    }

    /**
     * 암호화된 deviceToken을 복호화하여 해당 기기의 이름을 안전하게 변경합니다.
     */
    @PostMapping("/devices/rename")
    public ResponseEntity<?> renameDevice(@RequestBody Map<String, Object> body,
                                          HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (getSessionJwt(session) == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "로그인이 필요합니다."));
        }
        String deviceToken = body != null && body.get("deviceToken") != null ? String.valueOf(body.get("deviceToken")) : null;
        String rawName = body != null && body.get("deviceName") != null ? String.valueOf(body.get("deviceName")) : null;
        Optional<String> rawDeviceIdOpt = cryptoUtil.tryDecrypt(deviceToken);
        if (rawDeviceIdOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("message", "유효하지 않은 기기 토큰입니다."));
        }
        String cleanName = XssDecode.cleanXss(rawName);
        if (cleanName == null || cleanName.isBlank() || cleanName.length() > 60) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("message", "기기 이름은 1~60자 사이로 입력해 주세요."));
        }

        String myDeviceId = deviceCookieManager.resolveDeviceId(request).orElse(null);
        DataApiClient.ApiResult res = postAuthorizedWithRefresh(
                session, request, myDeviceId, "/api/devices/rename",
                Map.of("deviceId", rawDeviceIdOpt.get(), "deviceName", cleanName));
        if (res.statusCode() == 401) {
            session.invalidate();
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "세션이 만료되었습니다."));
        }
        return ResponseEntity.status(res.statusCode())
                .contentType(MediaType.APPLICATION_JSON)
                .body(res.body());
    }

    /**
     * 일반 계정 비밀번호 변경 — 변경 성공 시 모든 기기 WebSocket 및 세션을 즉시 종료하여 보안을 강화합니다.
     */
    @PostMapping("/auth/change-password")
    public ResponseEntity<?> changePassword(@RequestBody Map<String, String> body,
                                            HttpServletRequest request,
                                            HttpServletResponse response) {
        HttpSession session = request.getSession(false);
        if (getSessionJwt(session) == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("message", "로그인이 필요합니다."));
        }
        String currentPassword = body != null ? body.get("currentPassword") : null;
        String newPassword = body != null ? body.get("newPassword") : null;
        if (currentPassword == null || currentPassword.isBlank() || newPassword == null || newPassword.isBlank()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("message", "현재 비밀번호와 새 비밀번호를 모두 입력해 주세요."));
        }

        String email = getSessionEmail(session);
        String myDeviceId = deviceCookieManager.resolveDeviceId(request).orElse(null);
        DataApiClient.ApiResult res = postAuthorizedWithRefresh(
                session, request, myDeviceId, "/api/auth/change-password",
                Map.of("currentPassword", currentPassword, "newPassword", newPassword));

        if (res.isOk()) {
            signalingHandler.disconnectUserSessions(email);
            session.invalidate();
            SessionHardening.expireSessionCookie(request, response);
        }
        return ResponseEntity.status(res.statusCode())
                .contentType(MediaType.APPLICATION_JSON)
                .body(res.body());
    }

    /**
     * HomeEyeAdmin에서 게시한 공지사항·사용법 가이드·FAQ 목록을 조회합니다.
     */
    @GetMapping("/support/notices")
    public ResponseEntity<String> getSupportNotices() {
        DataApiClient.ApiResult res = dataApiClient.getPublic("/api/support/notices");
        return ResponseEntity.status(res.statusCode())
                .contentType(MediaType.APPLICATION_JSON)
                .body(res.body());
    }

    /**
     * 로그인한 사용자가 접수한 고객 문의/민원 내역과 관리자 답변을 조회합니다.
     */
    @GetMapping("/support/tickets/my")
    public ResponseEntity<String> getMySupportTickets(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        String jwt = getSessionJwt(session);
        if (jwt == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("{\"message\":\"로그인이 필요합니다.\"}");
        }
        DataApiClient.ApiResult res = dataApiClient.getAuthorized("/api/support/tickets/my", jwt);
        return ResponseEntity.status(res.statusCode())
                .contentType(MediaType.APPLICATION_JSON)
                .body(res.body());
    }

    /**
     * 고객 문제제기·사용법 문의·불만사항·기능 요구사항·민원을 접수합니다.
     */
    @PostMapping("/support/tickets")
    public ResponseEntity<String> submitSupportTicket(@RequestBody Map<String, String> body,
                                                      HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (getSessionJwt(session) == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("{\"message\":\"로그인이 필요합니다.\"}");
        }
        String title = body != null ? XssDecode.cleanXss(body.get("title")) : null;
        String content = body != null ? XssDecode.cleanXss(body.get("content")) : null;
        if (title == null || title.length() < 2 || title.length() > 200) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("{\"message\":\"제목은 2자 이상 200자 이하로 입력해 주세요.\"}");
        }
        if (content == null || content.length() < 5 || content.length() > 5000) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body("{\"message\":\"상세 내용은 5자 이상 5,000자 이하로 입력해 주세요.\"}");
        }

        Map<String, String> payload = new HashMap<>();
        payload.put("category", body.getOrDefault("category", "ETC"));
        payload.put("priority", body.getOrDefault("priority", "NORMAL"));
        payload.put("title", title);
        payload.put("content", content);
        payload.put("deviceInfo", XssDecode.cleanXss(body.getOrDefault("deviceInfo", "")));
        payload.put("clientIp", resolveClientIp(request));

        String myDeviceId = deviceCookieManager.resolveDeviceId(request).orElse(null);
        DataApiClient.ApiResult res = postAuthorizedWithRefresh(
                session, request, myDeviceId, "/api/support/tickets", payload);
        return ResponseEntity.status(res.statusCode())
                .contentType(MediaType.APPLICATION_JSON)
                .body(res.body());
    }

    /**
     * 집에 거치된 카메라나 외부 뷰어가 장시간 접속해 있을 때 HTTP 세션 및 토큰 유효성을 유지/갱신합니다.
     */
    @PostMapping("/session/keepalive")
    public ResponseEntity<Map<String, Object>> keepAliveSession(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (getSessionJwt(session) == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("authenticated", false));
        }

        String myDeviceId = deviceCookieManager.resolveDeviceId(request).orElse(null);
        DataApiClient.ApiResult res = postAuthorizedWithRefresh(session, request, myDeviceId, "/api/auth/validate", null);
        if (res.statusCode() == 401) {
            session.invalidate();
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("authenticated", false));
        }
        return ResponseEntity.ok(Map.of("authenticated", true));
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
        if (getSessionJwt(session) == null) {
            return ResponseEntity.ok(Map.of("authenticated", false));
        }

        DataApiClient.ApiResult res = postAuthorizedWithRefresh(session, request, myDeviceId, "/api/devices/list", null);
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

        Set<String> onlineCameraIds = signalingHandler.getOnlineCameraDeviceIds(getSessionEmail(session));
        List<Map<String, Object>> sanitizedDevices = sanitizeDeviceList(res.body(), myDeviceId, onlineCameraIds);
        Map<String, Object> currentDevice = sanitizedDevices.stream()
                .filter(d -> Boolean.TRUE.equals(d.get("current")))
                .findFirst()
                .orElse(null);

        Map<String, Object> result = new HashMap<>();
        result.put("authenticated", true);
        result.put("currentDevice", currentDevice);
        result.put("devices", sanitizedDevices);
        result.put("onlineCameraCount", onlineCameraIds.size());
        return ResponseEntity.ok(result);
    }

    @PostMapping("/devices/list")
    public ResponseEntity<?> listDevices(@RequestBody(required = false) Map<String, Object> body,
                                         HttpServletRequest request,
                                         HttpServletResponse response) {
        HttpSession session = request.getSession(false);
        if (getSessionJwt(session) == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }

        String legacyDeviceId = (body != null && body.get("legacyDeviceId") != null)
                ? String.valueOf(body.get("legacyDeviceId")) : null;
        String myDeviceId = deviceCookieManager.resolveOrCreateDeviceId(request, response, legacyDeviceId);

        DataApiClient.ApiResult res = postAuthorizedWithRefresh(session, request, myDeviceId, "/api/devices/list", null);
        if (res.statusCode() == 401) {
            session.invalidate();
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }
        if (!res.isOk()) {
            return ResponseEntity.status(res.statusCode()).body(res.body());
        }

        Set<String> onlineCameraIds = signalingHandler.getOnlineCameraDeviceIds(getSessionEmail(session));
        return ResponseEntity.ok(sanitizeDeviceList(res.body(), myDeviceId, onlineCameraIds));
    }

    @PostMapping("/devices/register")
    public ResponseEntity<String> registerDevice(@RequestBody Map<String, Object> body,
                                                 HttpServletRequest request,
                                                 HttpServletResponse response) {
        HttpSession session = request.getSession(false);
        if (getSessionJwt(session) == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }

        String legacyDeviceId = body.get("legacyDeviceId") != null ? String.valueOf(body.get("legacyDeviceId")) : null;
        String myDeviceId = deviceCookieManager.resolveOrCreateDeviceId(request, response, legacyDeviceId);

        String rawDeviceName = body.get("deviceName") != null ? String.valueOf(body.get("deviceName")) : "";
        String cleanDeviceName = XssDecode.cleanXss(rawDeviceName);
        if (cleanDeviceName == null || cleanDeviceName.isBlank()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body("유효한 기기 이름을 입력해 주세요.");
        }

        Map<String, Object> forward = new HashMap<>();
        forward.put("deviceId", myDeviceId);
        forward.put("deviceName", cleanDeviceName);
        forward.put("deviceRole", body.get("deviceRole"));
        forward.put("forceReplace", Boolean.TRUE.equals(body.get("forceReplace")));

        DataApiClient.ApiResult res = postAuthorizedWithRefresh(session, request, myDeviceId, "/api/devices", forward);
        if (res.statusCode() == 401) {
            session.invalidate();
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }
        if (res.isOk() && "CAMERA".equalsIgnoreCase(String.valueOf(body.get("deviceRole")))) {
            Object optInObj = body.get("driveUploadEnabled");
            if (optInObj instanceof Boolean optIn) {
                session.setAttribute(SessionKeys.GOOGLE_DRIVE_OPT_IN, optIn);
            }
        }
        return ResponseEntity.status(res.statusCode()).body(res.body());
    }

    @PostMapping("/devices/delete")
    public ResponseEntity<String> deleteDevice(@RequestBody Map<String, Object> body,
                                               HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (getSessionJwt(session) == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }

        String deviceToken = body.get("deviceToken") != null ? String.valueOf(body.get("deviceToken")) : null;
        Optional<String> rawDeviceIdOpt = cryptoUtil.tryDecrypt(deviceToken);
        if (rawDeviceIdOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body("유효하지 않은 기기 토큰입니다.");
        }

        String targetDeviceId = rawDeviceIdOpt.get();
        String myDeviceId = deviceCookieManager.resolveDeviceId(request).orElse(null);
        DataApiClient.ApiResult res = postAuthorizedWithRefresh(
                session,
                request,
                myDeviceId,
                "/api/devices/delete",
                Map.of("deviceId", targetDeviceId)
        );
        if (res.statusCode() == 401) {
            session.invalidate();
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }
        if (res.isOk()) {
            signalingHandler.disconnectDeviceSessions(getSessionEmail(session), targetDeviceId);
        }
        return ResponseEntity.status(res.statusCode()).body(res.body());
    }

    /**
     * 로그인된 계정의 최근 CCTV 카메라 송출 / 뷰어 접속 이력(device_access_log)을 반환합니다.
     */
    @PostMapping("/logs/recent")
    public ResponseEntity<?> getRecentAccessLogs(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (getSessionJwt(session) == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }

        String myDeviceId = deviceCookieManager.resolveDeviceId(request).orElse(null);
        DataApiClient.ApiResult res = postAuthorizedWithRefresh(session, request, myDeviceId, "/api/logs/recent", null);
        if (res.statusCode() == 401) {
            session.invalidate();
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }
        if (!res.isOk()) {
            return ResponseEntity.status(res.statusCode()).body(res.body());
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(res.body());
    }

    /**
     * 특정 카메라 클릭 시 URL 쿼리스트링(?cameraId=...) 대신
     * 서버 세션에 포커스 대상을 저장하여 기기 ID가 주소창에 노출되지 않도록 합니다.
     */
    @PostMapping("/viewer/focus")
    public ResponseEntity<String> setViewerFocus(@RequestBody Map<String, Object> body,
                                                 HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (getSessionJwt(session) == null) {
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
     * 인증된 세션 사용자에게만 서로 다른 네트워크(집 Wi-Fi <-> 외부 LTE/5G) 간 연결용
     * WebRTC STUN/TURN(UDP/TCP/TLS) 설정, 서버 중계 폴백 지원 여부 및
     * WebSocket 핸드셰이크 1회용 보안 티켓(wsTicket)을 내려줍니다.
     */
    @PostMapping("/webrtc/config")
    public ResponseEntity<?> getWebRtcConfig(@RequestBody(required = false) Map<String, Object> body,
                                             HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (getSessionJwt(session) == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }

        String myDeviceId = deviceCookieManager.resolveDeviceId(request).orElse(null);
        if (myDeviceId == null || myDeviceId.isBlank()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("message", "등록되지 않은 기기입니다."));
        }

        DataApiClient.ApiResult authCheck = postAuthorizedWithRefresh(session, request, myDeviceId, "/api/auth/validate", null);
        if (authCheck.statusCode() == 401) {
            session.invalidate();
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("Unauthorized");
        }

        String requestedRole = (body != null && body.get("role") != null)
                ? String.valueOf(body.get("role")).trim().toUpperCase(Locale.ROOT)
                : "";
        if (!"CAMERA".equals(requestedRole) && !"VIEWER".equals(requestedRole)) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("message", "유효한 연결 역할이 필요합니다."));
        }

        String activeJwt = getSessionJwt(session);
        Optional<DataApiClient.RegisteredDeviceInfo> registeredOpt =
                dataApiClient.fetchRegisteredDevice(activeJwt, myDeviceId);
        if (registeredOpt.isEmpty()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "계정에 등록된 기기만 CCTV 화면에 접근할 수 있습니다."));
        }

        DataApiClient.RegisteredDeviceInfo registered = registeredOpt.get();
        String expectedDbRole = "CAMERA".equals(requestedRole) ? "CAMERA" : "MONITOR";
        if (!expectedDbRole.equalsIgnoreCase(registered.deviceRole())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("message", "이 기기의 등록된 역할과 요청한 화면 모드가 일치하지 않습니다."));
        }

        String wsTicket = wsTicketManager.issueTicket(
                session.getId(),
                getSessionEmail(session),
                myDeviceId,
                requestedRole,
                resolveClientIp(request)
        );

        Map<String, Object> payload = new HashMap<>();
        payload.put("iceServers", buildIceServers());
        payload.put("iceCandidatePoolSize", 4);
        payload.put("relaySupported", true);
        payload.put("e2eeRequired", true);
        payload.put("wsTicket", wsTicket);

        String safeName = XssDecode.decodeSafe(registered.deviceName());
        payload.put("deviceName", (safeName == null || safeName.isBlank())
                ? ("CAMERA".equals(requestedRole) ? "카메라" : "뷰어")
                : safeName);

        if ("CAMERA".equals(requestedRole)) {
            boolean googleLogin = "GOOGLE".equals(session.getAttribute(SessionKeys.LOGIN_PROVIDER));
            boolean driveReady = googleDriveService.isDriveReady(session);
            Object optInAttr = session.getAttribute(SessionKeys.GOOGLE_DRIVE_OPT_IN);
            boolean driveOptIn = !(optInAttr instanceof Boolean b) || b;
            payload.put("googleLogin", googleLogin);
            payload.put("driveRecordingEnabled", driveReady);
            payload.put("driveOptIn", driveOptIn);
            payload.put("driveSegmentSeconds", Math.max(15, Math.min(300, driveSegmentSeconds)));
        }

        return ResponseEntity.ok(payload);
    }

    private List<Map<String, Object>> buildIceServers() {
        List<Map<String, Object>> iceServers = new ArrayList<>();

        Set<String> stuns = parseCsvUrls(stunUrls);
        if (stuns.isEmpty()) {
            stuns.add("stun:stun.l.google.com:19302");
            stuns.add("stun:stun1.l.google.com:19302");
        }
        for (String stun : stuns) {
            iceServers.add(Map.of("urls", stun));
        }

        Set<String> turns = new LinkedHashSet<>();
        turns.addAll(parseCsvUrls(turnUrl));
        turns.addAll(parseCsvUrls(turnUrls));

        if (!turns.isEmpty()) {
            Map<String, Object> turnEntry = new HashMap<>();
            turnEntry.put("urls", new ArrayList<>(turns));
            if (turnUsername != null && !turnUsername.isBlank()) {
                turnEntry.put("username", turnUsername.trim());
            }
            if (turnCredential != null && !turnCredential.isBlank()) {
                turnEntry.put("credential", turnCredential.trim());
            }
            iceServers.add(turnEntry);
        }

        return iceServers;
    }

    private Set<String> parseCsvUrls(String raw) {
        Set<String> urls = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            return urls;
        }
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                urls.add(trimmed);
            }
        }
        return urls;
    }

    /**
     * 내부 데이터 API 호출 시 액세스 JWT 가 만료(401)되었더라도 유효한 리프레시 토큰이 있으면
     * 자동으로 회전 재발급(Rotation) 후 1회 재시도합니다.
     * 원격 로그아웃으로 DB 에서 무효화된 토큰이라면 재발급도 401로 거부됩니다.
     */
    private DataApiClient.ApiResult postAuthorizedWithRefresh(HttpSession session,
                                                              HttpServletRequest request,
                                                              String deviceId,
                                                              String path,
                                                              Object payload) {
        String jwtToken = getSessionJwt(session);
        if (jwtToken == null) {
            return new DataApiClient.ApiResult(401, "Unauthorized");
        }

        DataApiClient.ApiResult first = dataApiClient.postAuthorized(path, jwtToken, payload);
        if (first.statusCode() != 401) {
            return first;
        }

        String refreshToken = getSessionRefreshToken(session);
        if (refreshToken == null) {
            return first;
        }

        Map<String, Object> refreshPayload = new HashMap<>();
        refreshPayload.put("refreshToken", refreshToken);
        if (deviceId != null && !deviceId.isBlank()) {
            refreshPayload.put("deviceId", deviceId);
        }
        refreshPayload.put("clientIp", resolveClientIp(request));

        DataApiClient.ApiResult refreshRes = dataApiClient.postPublic("/users/refresh", refreshPayload);
        if (!refreshRes.isOk()) {
            return first;
        }

        try {
            JsonNode json = objectMapper.readTree(refreshRes.body());
            String newAccess = json.hasNonNull("token") ? json.get("token").asString("") : null;
            String newRefresh = json.hasNonNull("refreshToken") ? json.get("refreshToken").asString("") : null;
            if (newAccess == null || newAccess.isBlank()) {
                return first;
            }
            session.setAttribute(SessionKeys.JWT_TOKEN, newAccess);
            if (newRefresh != null && !newRefresh.isBlank()) {
                session.setAttribute(SessionKeys.REFRESH_TOKEN, newRefresh);
            }
            return dataApiClient.postAuthorized(path, newAccess, payload);
        } catch (Exception ignored) {
            return first;
        }
    }

    private String resolveClientIp(HttpServletRequest req) {
        String cfIp = req.getHeader("CF-Connecting-IP");
        if (cfIp != null && !cfIp.isBlank()) {
            return XssDecode.cleanXss(cfIp.trim());
        }
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            return XssDecode.cleanXss(xff.split(",")[0].trim());
        }
        return XssDecode.cleanXss(req.getRemoteAddr());
    }

    private String getSessionJwt(HttpSession session) {
        if (session == null) return null;
        Object token = session.getAttribute(SessionKeys.JWT_TOKEN);
        return (token instanceof String s && !s.isBlank()) ? s : null;
    }

    private String getSessionRefreshToken(HttpSession session) {
        if (session == null) return null;
        Object token = session.getAttribute(SessionKeys.REFRESH_TOKEN);
        return (token instanceof String s && !s.isBlank()) ? s : null;
    }

    private String getSessionEmail(HttpSession session) {
        if (session == null) return null;
        Object email = session.getAttribute(SessionKeys.USER_EMAIL);
        return (email instanceof String s && !s.isBlank()) ? s : null;
    }

    private List<Map<String, Object>> sanitizeDeviceList(String rawJson,
                                                         String myDeviceId,
                                                         Set<String> onlineCameraIds) {
        List<Map<String, Object>> sanitized = new ArrayList<>();
        if (rawJson == null || rawJson.isBlank()) {
            return sanitized;
        }
        Set<String> onlineSet = onlineCameraIds != null ? onlineCameraIds : Collections.emptySet();
        try {
            JsonNode root = objectMapper.readTree(rawJson);
            if (!root.isArray()) return sanitized;

            for (JsonNode node : root) {
                String rawDeviceId = node.hasNonNull("deviceId") ? node.get("deviceId").asString("") : null;
                if (rawDeviceId == null || rawDeviceId.isBlank()) continue;

                String role = node.hasNonNull("deviceRole") ? node.get("deviceRole").asString("UNASSIGNED") : "UNASSIGNED";
                Map<String, Object> item = new HashMap<>();
                String rawName = node.hasNonNull("deviceName") ? node.get("deviceName").asString("기기") : "기기";
                String safeName = XssDecode.decodeSafe(rawName);
                // 원본 deviceId 대신 AES-256-GCM 암호화 토큰만 브라우저로 전달
                item.put("deviceToken", cryptoUtil.encrypt(rawDeviceId));
                item.put("deviceName", (safeName == null || safeName.isBlank()) ? "기기" : safeName);
                item.put("deviceRole", role);
                item.put("current", rawDeviceId.equals(myDeviceId));
                item.put("online", "CAMERA".equals(role) && onlineSet.contains(rawDeviceId));
                sanitized.add(item);
            }
        } catch (Exception ignored) {
        }
        return sanitized;
    }
}

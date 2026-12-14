package com.homeEye.handler;

import com.homeEye.security.DeviceCookieManager;
import com.homeEye.security.SessionKeys;
import com.homeEye.security.StreamSecurityFilter;
import com.homeEye.security.WsTicketManager;
import com.homeEye.security.XssDecode;
import com.homeEye.service.DataApiClient;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * WebSocket 핸드셰이크 보안 인터셉터입니다.
 * 1. Origin 동일 출처 검증으로 교차 사이트 WebSocket 하이재킹(CSWSH)을 차단합니다.
 * 2. 서버 HttpSession + 원격 로그아웃 DB 토큰 검증 + 암호화 HttpOnly 쿠키(HE_DID)를 확인합니다.
 * 3. /bff/webrtc/config 에서 발급된 1회용 단기 티켓(wsTicket)을 소비/검증합니다.
 * 4. 계정에 실제 등록된 기기인지 및 역할(CAMERA <-> CAMERA, VIEWER <-> MONITOR)이 일치하는지 DB에서 검증합니다.
 */
@Component
@RequiredArgsConstructor
public class SignalingHandshakeInterceptor implements HandshakeInterceptor {

    public static final String ATTR_ROOM_ID = "roomId";
    public static final String ATTR_DEVICE_ID = "deviceId";
    public static final String ATTR_ROLE = "role";
    public static final String ATTR_DEVICE_NAME = "deviceName";
    public static final String ATTR_FOCUS_CAMERA_ID = "focusCameraId";
    public static final String ATTR_JWT_TOKEN = "jwtToken";
    public static final String ATTR_CLIENT_IP = "clientIp";

    private final DeviceCookieManager deviceCookieManager;
    private final DataApiClient dataApiClient;
    private final WsTicketManager wsTicketManager;

    @Override
    public boolean beforeHandshake(ServerHttpRequest request,
                                   ServerHttpResponse response,
                                   WebSocketHandler wsHandler,
                                   Map<String, Object> attributes) {
        if (!(request instanceof ServletServerHttpRequest servletRequest)) {
            response.setStatusCode(HttpStatus.BAD_REQUEST);
            return false;
        }

        HttpServletRequest httpReq = servletRequest.getServletRequest();

        // 1. Origin 동일 출처 강제 검증 (CSWSH 차단)
        String origin = httpReq.getHeader("Origin");
        if (origin == null || origin.isBlank() || !StreamSecurityFilter.isSameOrigin(origin, httpReq)) {
            response.setStatusCode(HttpStatus.FORBIDDEN);
            return false;
        }

        // 2. 서버 HttpSession 인증 확인
        HttpSession session = httpReq.getSession(false);
        if (session == null) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }

        Object jwtObj = session.getAttribute(SessionKeys.JWT_TOKEN);
        Object emailObj = session.getAttribute(SessionKeys.USER_EMAIL);
        if (!(jwtObj instanceof String jwtToken) || jwtToken.isBlank()
                || !(emailObj instanceof String userEmail) || userEmail.isBlank()) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }

        // 3. 원격 로그아웃 등으로 무효화된 토큰은 WebSocket 연결 즉시 거부
        DataApiClient.ApiResult authCheck = dataApiClient.postAuthorized("/api/auth/validate", jwtToken, null);
        if (authCheck.statusCode() == 401) {
            session.invalidate();
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }

        // 4. 암호화 HttpOnly 기기 쿠키(HE_DID) 검증
        Optional<String> deviceIdOpt = deviceCookieManager.resolveDeviceId(httpReq);
        if (deviceIdOpt.isEmpty()) {
            response.setStatusCode(HttpStatus.FORBIDDEN);
            return false;
        }

        // 5. 요청 역할 및 1회용 WebSocket 티켓(wsTicket) 소비·검증
        String role = extractQueryParam(request, "role").toUpperCase(Locale.ROOT);
        if (!"CAMERA".equals(role) && !"VIEWER".equals(role)) {
            response.setStatusCode(HttpStatus.BAD_REQUEST);
            return false;
        }

        String deviceId = deviceIdOpt.get();
        String clientIp = resolveClientIp(httpReq);
        String ticket = extractQueryParam(request, "ticket");
        Optional<WsTicketManager.TicketInfo> ticketOpt = wsTicketManager.consumeAndValidate(
                ticket,
                session.getId(),
                userEmail,
                deviceId,
                role,
                clientIp
        );
        if (ticketOpt.isEmpty()) {
            response.setStatusCode(HttpStatus.FORBIDDEN);
            return false;
        }

        // 6. 계정에 실제 등록된 기기인지 및 역할 일치 여부 DB 검증 (미등록/타 역할 기기의 스트림 탈취 차단)
        Optional<DataApiClient.RegisteredDeviceInfo> registeredOpt =
                dataApiClient.fetchRegisteredDevice(jwtToken, deviceId);
        if (registeredOpt.isEmpty()) {
            response.setStatusCode(HttpStatus.FORBIDDEN);
            return false;
        }
        DataApiClient.RegisteredDeviceInfo registered = registeredOpt.get();
        String expectedDbRole = "CAMERA".equals(role) ? "CAMERA" : "MONITOR";
        if (!expectedDbRole.equalsIgnoreCase(registered.deviceRole())) {
            response.setStatusCode(HttpStatus.FORBIDDEN);
            return false;
        }

        String normalizedRoomId = userEmail.trim().toLowerCase(Locale.ROOT);
        attributes.put(ATTR_ROOM_ID, normalizedRoomId);
        attributes.put(ATTR_DEVICE_ID, deviceId);
        attributes.put(ATTR_ROLE, role);
        attributes.put(ATTR_JWT_TOKEN, jwtToken);
        attributes.put(ATTR_CLIENT_IP, clientIp);

        String safeName = XssDecode.decodeSafe(registered.deviceName());
        if ("CAMERA".equals(role)) {
            attributes.put(ATTR_DEVICE_NAME, (safeName == null || safeName.isBlank()) ? "카메라" : safeName);
        } else {
            attributes.put(ATTR_DEVICE_NAME,
                    (safeName == null || safeName.isBlank() || "카메라".equals(safeName)) ? "뷰어" : safeName);
            Object focusObj = session.getAttribute(SessionKeys.FOCUS_CAMERA_ID);
            if (focusObj instanceof String focusCameraId && !focusCameraId.isBlank()) {
                attributes.put(ATTR_FOCUS_CAMERA_ID, focusCameraId);
                session.removeAttribute(SessionKeys.FOCUS_CAMERA_ID);
            }
        }

        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request,
                               ServerHttpResponse response,
                               WebSocketHandler wsHandler,
                               Exception exception) {
        // no-op
    }

    private String resolveClientIp(HttpServletRequest req) {
        String cfIp = req.getHeader("CF-Connecting-IP");
        if (cfIp != null && !cfIp.isBlank()) {
            return XssDecode.cleanXss(cfIp.trim());
        }
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            String first = xff.split(",")[0].trim();
            return XssDecode.cleanXss(first);
        }
        return XssDecode.cleanXss(req.getRemoteAddr());
    }

    private String extractQueryParam(ServerHttpRequest request, String targetKey) {
        if (request.getURI() == null || request.getURI().getRawQuery() == null) {
            return "";
        }
        for (String param : request.getURI().getRawQuery().split("&")) {
            int idx = param.indexOf('=');
            if (idx > 0) {
                String key = URLDecoder.decode(param.substring(0, idx), StandardCharsets.UTF_8);
                if (targetKey.equals(key)) {
                    return URLDecoder.decode(param.substring(idx + 1), StandardCharsets.UTF_8);
                }
            }
        }
        return "";
    }
}

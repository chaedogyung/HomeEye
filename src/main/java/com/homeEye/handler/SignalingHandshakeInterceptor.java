package com.homeEye.handler;

import com.homeEye.security.DeviceCookieManager;
import com.homeEye.security.SessionKeys;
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
 * WebSocket 핸드셰이크 시 브라우저 쿼리스트링에서 이메일(roomId)이나 원본 deviceId를 받지 않고,
 * 서버 HttpSession 과 암호화된 HttpOnly 쿠키(HE_DID)에서 직접 검증/복호화하여 세션 속성에 주입합니다.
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

        // 원격 로그아웃 등으로 무효화된 토큰은 WebSocket 연결도 즉시 거부
        DataApiClient.ApiResult authCheck = dataApiClient.postAuthorized("/api/auth/validate", jwtToken, null);
        if (authCheck.statusCode() == 401) {
            session.invalidate();
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }

        Optional<String> deviceIdOpt = deviceCookieManager.resolveDeviceId(httpReq);
        if (deviceIdOpt.isEmpty()) {
            response.setStatusCode(HttpStatus.BAD_REQUEST);
            return false;
        }

        String role = extractQueryParam(request, "role").toUpperCase(Locale.ROOT);
        if (!"CAMERA".equals(role) && !"VIEWER".equals(role)) {
            response.setStatusCode(HttpStatus.BAD_REQUEST);
            return false;
        }

        String deviceId = deviceIdOpt.get();
        String normalizedRoomId = userEmail.trim().toLowerCase(Locale.ROOT);
        attributes.put(ATTR_ROOM_ID, normalizedRoomId);
        attributes.put(ATTR_DEVICE_ID, deviceId);
        attributes.put(ATTR_ROLE, role);
        attributes.put(ATTR_JWT_TOKEN, jwtToken);
        attributes.put(ATTR_CLIENT_IP, resolveClientIp(httpReq));

        if ("CAMERA".equals(role)) {
            String deviceName = XssDecode.decodeSafe(dataApiClient.fetchDeviceName(jwtToken, deviceId));
            attributes.put(ATTR_DEVICE_NAME, (deviceName == null || deviceName.isBlank()) ? "카메라" : deviceName);
        } else {
            String viewerName = XssDecode.decodeSafe(dataApiClient.fetchDeviceName(jwtToken, deviceId));
            attributes.put(ATTR_DEVICE_NAME,
                    (viewerName == null || viewerName.isBlank() || "카메라".equals(viewerName)) ? "뷰어" : viewerName);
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

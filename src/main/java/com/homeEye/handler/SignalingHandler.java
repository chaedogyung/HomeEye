package com.homeEye.handler;

import com.homeEye.security.CryptoUtil;
import com.homeEye.security.XssDecode;
import com.homeEye.service.DataApiClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

@Component
@RequiredArgsConstructor
public class SignalingHandler extends TextWebSocketHandler {

    private static final String ROLE_CAMERA = "CAMERA";
    private static final String ROLE_VIEWER = "VIEWER";

    private final CryptoUtil cryptoUtil;
    private final DataApiClient dataApiClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    // roomId(이메일 소문자 정규화 - 서버 내부 전용) -> (sessionId -> PeerSession)
    private final Map<String, Map<String, PeerSession>> rooms = new ConcurrentHashMap<>();
    // sessionId -> PeerSession
    private final Map<String, PeerSession> sessionIndex = new ConcurrentHashMap<>();

    /**
     * 같은 계정(userEmail)에서 현재 실시간 송출 중인 카메라의 deviceId 집합을 반환합니다.
     */
    public Set<String> getOnlineCameraDeviceIds(String userEmail) {
        if (userEmail == null || userEmail.isBlank()) {
            return Collections.emptySet();
        }
        Map<String, PeerSession> room = rooms.get(userEmail.trim().toLowerCase(Locale.ROOT));
        if (room == null || room.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> onlineIds = new HashSet<>();
        for (PeerSession peer : room.values()) {
            if (ROLE_CAMERA.equals(peer.role) && peer.session.isOpen()) {
                onlineIds.add(peer.deviceId);
            }
        }
        return onlineIds;
    }

    /**
     * 모든 기기 원격 로그아웃 시 해당 계정의 모든 실시간 WebSocket 연결을 즉시 종료합니다.
     */
    public void disconnectUserSessions(String userEmail) {
        if (userEmail == null || userEmail.isBlank()) return;
        Map<String, PeerSession> room = rooms.get(userEmail.trim().toLowerCase(Locale.ROOT));
        if (room == null || room.isEmpty()) return;

        for (PeerSession peer : room.values()) {
            closeQuietly(peer.session);
        }
    }

    /**
     * 특정 기기 원격 로그아웃 또는 기기 삭제 시 해당 기기의 WebSocket 연결을 즉시 종료합니다.
     */
    public void disconnectDeviceSessions(String userEmail, String deviceId) {
        if (userEmail == null || userEmail.isBlank() || deviceId == null || deviceId.isBlank()) return;
        Map<String, PeerSession> room = rooms.get(userEmail.trim().toLowerCase(Locale.ROOT));
        if (room == null || room.isEmpty()) return;

        for (PeerSession peer : room.values()) {
            if (deviceId.equals(peer.deviceId)) {
                closeQuietly(peer.session);
            }
        }
    }

    private void closeQuietly(WebSocketSession ws) {
        if (ws != null && ws.isOpen()) {
            try {
                ws.close(CloseStatus.POLICY_VIOLATION);
            } catch (IOException ignored) {
            }
        }
    }

    private static class PeerSession {
        final WebSocketSession session;
        final String roomId;
        final String deviceId;
        final String peerToken; // 브라우저에 노출되는 AES-256-GCM 암호화 식별자
        final String role;
        final String deviceName;
        final String jwtToken;
        final String clientIp;

        PeerSession(WebSocketSession session,
                    String roomId,
                    String deviceId,
                    String peerToken,
                    String role,
                    String deviceName,
                    String jwtToken,
                    String clientIp) {
            this.session = session;
            this.roomId = roomId;
            this.deviceId = deviceId;
            this.peerToken = peerToken;
            this.role = role;
            this.deviceName = deviceName;
            this.jwtToken = jwtToken;
            this.clientIp = clientIp;
        }
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        Map<String, Object> attrs = session.getAttributes();
        String rawRoomId = asString(attrs.get(SignalingHandshakeInterceptor.ATTR_ROOM_ID));
        String deviceId = asString(attrs.get(SignalingHandshakeInterceptor.ATTR_DEVICE_ID));
        String role = asString(attrs.get(SignalingHandshakeInterceptor.ATTR_ROLE));
        String deviceName = asString(attrs.get(SignalingHandshakeInterceptor.ATTR_DEVICE_NAME));
        String focusCameraId = asString(attrs.get(SignalingHandshakeInterceptor.ATTR_FOCUS_CAMERA_ID));
        String jwtToken = asString(attrs.get(SignalingHandshakeInterceptor.ATTR_JWT_TOKEN));
        String clientIp = asString(attrs.get(SignalingHandshakeInterceptor.ATTR_CLIENT_IP));

        if (rawRoomId == null || deviceId == null || role == null) {
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        String roomId = rawRoomId.trim().toLowerCase(Locale.ROOT);
        deviceName = XssDecode.decodeSafe(deviceName);
        if (deviceName == null || deviceName.isBlank()) {
            deviceName = ROLE_CAMERA.equals(role) ? "카메라" : "뷰어";
        }

        // 브라우저에는 원본 deviceId 대신 AES-256-GCM 암호화된 peerToken만 전달
        String peerToken = cryptoUtil.encrypt(deviceId);
        PeerSession peer = new PeerSession(session, roomId, deviceId, peerToken, role, deviceName, jwtToken, clientIp);
        Map<String, PeerSession> room = rooms.computeIfAbsent(roomId, k -> new ConcurrentHashMap<>());

        // 동일 deviceId + role 의 이전 세션이 남아있다면 정리 (새로고침 등)
        for (PeerSession existing : room.values()) {
            if (existing.deviceId.equals(deviceId) && existing.role.equals(role)
                    && !existing.session.getId().equals(session.getId())) {
                room.remove(existing.session.getId());
                sessionIndex.remove(existing.session.getId());
                if (existing.session.isOpen()) {
                    try {
                        existing.session.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }

        room.put(session.getId(), peer);
        sessionIndex.put(session.getId(), peer);

        // 접속/송출 이력 비동기 DB 기록 (device_access_log)
        dataApiClient.recordAccessLogAsync(
                peer.jwtToken,
                peer.deviceId,
                peer.deviceName,
                ROLE_CAMERA.equals(role) ? "CAMERA_ON" : "VIEWER_JOIN",
                "SIGNALING",
                peer.clientIp
        );

        if (ROLE_CAMERA.equals(role)) {
            // 접속 중인 모든 뷰어에게 새 카메라 등장 알림 (암호화된 peerToken만 전송)
            ObjectNode readyMsg = objectMapper.createObjectNode();
            readyMsg.put("type", "camera_ready");
            readyMsg.put("fromPeerToken", peer.peerToken);
            readyMsg.put("deviceName", peer.deviceName);
            String payload = objectMapper.writeValueAsString(readyMsg);

            for (PeerSession other : room.values()) {
                if (ROLE_VIEWER.equals(other.role) && !other.session.getId().equals(session.getId())) {
                    sendText(other.session, payload);
                }
            }
        } else if (ROLE_VIEWER.equals(role)) {
            // 1) 뷰어에게 현재 온라인 카메라 목록 전달 (암호화된 peerToken + 선택 포커스 토큰)
            ObjectNode listMsg = objectMapper.createObjectNode();
            listMsg.put("type", "camera_list");
            ArrayNode cameras = objectMapper.createArrayNode();
            String focusPeerToken = null;

            for (PeerSession other : room.values()) {
                if (ROLE_CAMERA.equals(other.role) && other.session.isOpen()) {
                    ObjectNode camNode = objectMapper.createObjectNode();
                    camNode.put("peerToken", other.peerToken);
                    camNode.put("deviceName", other.deviceName);
                    cameras.add(camNode);

                    if (focusCameraId != null && focusCameraId.equals(other.deviceId)) {
                        focusPeerToken = other.peerToken;
                    }
                }
            }
            listMsg.set("cameras", cameras);
            if (focusPeerToken != null) {
                listMsg.put("focusPeerToken", focusPeerToken);
            }
            sendText(session, objectMapper.writeValueAsString(listMsg));

            // 2) 온라인 상태인 모든 카메라에게 뷰어 접속 알림 (각 카메라가 이 뷰어에게 offer 전송)
            ObjectNode viewerReadyMsg = objectMapper.createObjectNode();
            viewerReadyMsg.put("type", "viewer_ready");
            viewerReadyMsg.put("fromPeerToken", peer.peerToken);
            String viewerReadyPayload = objectMapper.writeValueAsString(viewerReadyMsg);

            for (PeerSession other : room.values()) {
                if (ROLE_CAMERA.equals(other.role) && other.session.isOpen()) {
                    sendText(other.session, viewerReadyPayload);
                }
            }
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        PeerSession sender = sessionIndex.get(session.getId());
        if (sender == null) return;

        Map<String, PeerSession> room = rooms.get(sender.roomId);
        if (room == null) return;

        JsonNode parsed;
        try {
            parsed = objectMapper.readTree(message.getPayload());
        } catch (Exception e) {
            return;
        }
        if (!parsed.isObject()) return;

        ObjectNode obj = (ObjectNode) parsed;
        String type = obj.hasNonNull("type") ? obj.get("type").asString("") : "";

        // 외부망(LTE/5G/터널) 유휴 연결 끊김 방지를 위한 하트비트 응답
        if ("ping".equals(type)) {
            sendText(session, "{\"type\":\"pong\"}");
            return;
        }

        // 허용된 시그널링 메시지 타입만 중계
        if (!Set.of("camera_ready", "viewer_ready", "offer", "answer", "candidate",
                "ice_restart", "relay_start", "relay_stop", "relay_frame").contains(type)) {
            return;
        }

        String targetPeerToken = obj.hasNonNull("targetPeerToken") ? obj.get("targetPeerToken").asString("") : null;

        // 서버 중계 스트리밍(relay_frame / relay_start / relay_stop)은 반드시 1:1 대상 지정 및 역할/이미지 XSS 검증
        if ("relay_frame".equals(type)) {
            if (!ROLE_CAMERA.equals(sender.role) || targetPeerToken == null || targetPeerToken.isBlank()) {
                return;
            }
            String frameData = obj.hasNonNull("data") ? obj.get("data").asString("") : null;
            if (!XssDecode.isSafeRelayImageDataUrl(frameData)) {
                return;
            }
        } else if ("relay_start".equals(type) || "relay_stop".equals(type)) {
            if (!ROLE_VIEWER.equals(sender.role) || targetPeerToken == null || targetPeerToken.isBlank()) {
                return;
            }
            if ("relay_start".equals(type)) {
                dataApiClient.recordAccessLogAsync(
                        sender.jwtToken,
                        sender.deviceId,
                        sender.deviceName,
                        "RELAY_FALLBACK",
                        "SERVER_RELAY",
                        sender.clientIp
                );
            }
        }

        // 발신자 식별은 서버에서 암호화된 peerToken으로 강제 주입 (클라이언트 위변조 차단)
        obj.remove("fromDeviceId");
        obj.remove("targetDeviceId");
        obj.remove("targetPeerToken");
        obj.put("fromPeerToken", sender.peerToken);
        if (ROLE_CAMERA.equals(sender.role)) {
            obj.put("deviceName", sender.deviceName);
        }

        String outgoing = objectMapper.writeValueAsString(obj);

        // targetPeerToken이 지정된 경우 서버에서 복호화하여 같은 계정 방의 해당 기기(상대 역할)에만 1:1 전달
        if (targetPeerToken != null && !targetPeerToken.isBlank()) {
            Optional<String> targetDeviceIdOpt = cryptoUtil.tryDecrypt(targetPeerToken);
            if (targetDeviceIdOpt.isEmpty()) {
                return; // 변조되거나 잘못된 토큰은 무시
            }
            String targetDeviceId = targetDeviceIdOpt.get();
            for (PeerSession target : room.values()) {
                if (!target.session.getId().equals(session.getId())
                        && !sender.role.equals(target.role)
                        && targetDeviceId.equals(target.deviceId)) {
                    sendText(target.session, outgoing);
                }
            }
            return;
        }

        // targetPeerToken이 없는 알림성 메시지는 같은 계정 방의 상대 역할에만 전달
        String targetRole = null;
        if ("camera_ready".equals(type) || ROLE_CAMERA.equals(sender.role)) {
            targetRole = ROLE_VIEWER;
        } else if ("viewer_ready".equals(type) || ROLE_VIEWER.equals(sender.role)) {
            targetRole = ROLE_CAMERA;
        }

        for (PeerSession other : room.values()) {
            if (other.session.getId().equals(session.getId())) continue;
            if (targetRole == null || targetRole.equals(other.role)) {
                sendText(other.session, outgoing);
            }
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
        PeerSession removed = sessionIndex.remove(session.getId());
        if (removed == null) return;

        Map<String, PeerSession> room = rooms.get(removed.roomId);
        if (room == null) return;

        PeerSession actuallyRemoved = room.remove(session.getId());
        if (actuallyRemoved == null) return;

        dataApiClient.recordAccessLogAsync(
                removed.jwtToken,
                removed.deviceId,
                removed.deviceName,
                ROLE_CAMERA.equals(removed.role) ? "CAMERA_OFF" : "VIEWER_LEAVE",
                "SIGNALING",
                removed.clientIp
        );

        if (room.isEmpty()) {
            rooms.remove(removed.roomId);
        } else {
            boolean hasSamePeer = room.values().stream()
                    .anyMatch(p -> p.deviceId.equals(removed.deviceId) && p.role.equals(removed.role));

            if (!hasSamePeer) {
                if (ROLE_CAMERA.equals(removed.role)) {
                    ObjectNode msg = objectMapper.createObjectNode();
                    msg.put("type", "camera_disconnected");
                    msg.put("fromPeerToken", removed.peerToken);
                    String payload = objectMapper.writeValueAsString(msg);
                    for (PeerSession other : room.values()) {
                        if (ROLE_VIEWER.equals(other.role)) {
                            sendText(other.session, payload);
                        }
                    }
                } else if (ROLE_VIEWER.equals(removed.role)) {
                    ObjectNode msg = objectMapper.createObjectNode();
                    msg.put("type", "viewer_disconnected");
                    msg.put("fromPeerToken", removed.peerToken);
                    String payload = objectMapper.writeValueAsString(msg);
                    for (PeerSession other : room.values()) {
                        if (ROLE_CAMERA.equals(other.role)) {
                            sendText(other.session, payload);
                        }
                    }
                }
            }
        }
    }

    private void sendText(WebSocketSession session, String payload) {
        if (session == null || !session.isOpen()) return;
        synchronized (session) {
            if (!session.isOpen()) return;
            try {
                session.sendMessage(new TextMessage(payload));
            } catch (IOException ignored) {
            }
        }
    }

    private String asString(Object value) {
        return (value instanceof String s && !s.isBlank()) ? s : null;
    }
}



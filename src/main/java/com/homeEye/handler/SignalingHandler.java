package com.homeEye.handler;

import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class SignalingHandler extends TextWebSocketHandler {

    private static final String ROLE_CAMERA = "CAMERA";
    private static final String ROLE_VIEWER = "VIEWER";

    private final ObjectMapper objectMapper = new ObjectMapper();

    // roomId -> (sessionId -> PeerSession)
    private final Map<String, Map<String, PeerSession>> rooms = new ConcurrentHashMap<>();
    // sessionId -> PeerSession
    private final Map<String, PeerSession> sessionIndex = new ConcurrentHashMap<>();

    private static class PeerSession {
        final WebSocketSession session;
        final String roomId;
        final String deviceId;
        final String role;
        final String deviceName;

        PeerSession(WebSocketSession session, String roomId, String deviceId, String role, String deviceName) {
            this.session = session;
            this.roomId = roomId;
            this.deviceId = deviceId;
            this.role = role;
            this.deviceName = deviceName;
        }
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        Map<String, String> params = parseQueryParams(session);
        String roomId = params.get("roomId");
        if (roomId == null || roomId.isBlank()) {
            session.close();
            return;
        }

        String deviceId = params.getOrDefault("deviceId", session.getId());
        if (deviceId.isBlank()) {
            deviceId = session.getId();
        }
        String role = params.getOrDefault("role", "UNKNOWN").toUpperCase();
        String deviceName = params.getOrDefault("deviceName", "카메라");

        PeerSession peer = new PeerSession(session, roomId, deviceId, role, deviceName);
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
        System.out.println("WebSocket Connected: " + session.getId()
                + " | room=" + roomId + " | role=" + role + " | deviceId=" + deviceId);

        if (ROLE_CAMERA.equals(role)) {
            // 접속 중인 모든 뷰어에게 새 카메라 등장 알림
            ObjectNode readyMsg = objectMapper.createObjectNode();
            readyMsg.put("type", "camera_ready");
            readyMsg.put("fromDeviceId", peer.deviceId);
            readyMsg.put("deviceName", peer.deviceName);
            String payload = objectMapper.writeValueAsString(readyMsg);

            for (PeerSession other : room.values()) {
                if (ROLE_VIEWER.equals(other.role) && !other.session.getId().equals(session.getId())) {
                    sendText(other.session, payload);
                }
            }
        } else if (ROLE_VIEWER.equals(role)) {
            // 1) 뷰어에게 현재 온라인 카메라 목록 전달
            ObjectNode listMsg = objectMapper.createObjectNode();
            listMsg.put("type", "camera_list");
            ArrayNode cameras = objectMapper.createArrayNode();

            // 2) 온라인 상태인 모든 카메라에게 뷰어 접속 알림 (각 카메라가 이 뷰어에게 offer 전송)
            ObjectNode viewerReadyMsg = objectMapper.createObjectNode();
            viewerReadyMsg.put("type", "viewer_ready");
            viewerReadyMsg.put("fromDeviceId", peer.deviceId);
            String viewerReadyPayload = objectMapper.writeValueAsString(viewerReadyMsg);

            for (PeerSession other : room.values()) {
                if (ROLE_CAMERA.equals(other.role) && other.session.isOpen()) {
                    ObjectNode camNode = objectMapper.createObjectNode();
                    camNode.put("deviceId", other.deviceId);
                    camNode.put("deviceName", other.deviceName);
                    cameras.add(camNode);
                }
            }
            listMsg.set("cameras", cameras);
            sendText(session, objectMapper.writeValueAsString(listMsg));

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
        obj.put("fromDeviceId", sender.deviceId);
        obj.put("fromRole", sender.role);
        if (ROLE_CAMERA.equals(sender.role) && !obj.has("deviceName")) {
            obj.put("deviceName", sender.deviceName);
        }

        String targetDeviceId = obj.hasNonNull("targetDeviceId") ? obj.get("targetDeviceId").asText() : null;
        String type = obj.hasNonNull("type") ? obj.get("type").asText() : "";
        String outgoing = objectMapper.writeValueAsString(obj);

        // targetDeviceId가 지정된 경우 해당 기기에만 1:1 전달
        if (targetDeviceId != null && !targetDeviceId.isBlank()) {
            for (PeerSession target : room.values()) {
                if (!target.session.getId().equals(session.getId())
                        && targetDeviceId.equals(target.deviceId)) {
                    sendText(target.session, outgoing);
                }
            }
            return;
        }

        // targetDeviceId가 없는 알림성 메시지는 상대 역할에만 전달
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

        if (room.isEmpty()) {
            rooms.remove(removed.roomId);
        } else {
            // 동일 deviceId+role의 다른 활성 세션이 없는 경우에만 종료 알림 전송
            boolean hasSamePeer = room.values().stream()
                    .anyMatch(p -> p.deviceId.equals(removed.deviceId) && p.role.equals(removed.role));

            if (!hasSamePeer) {
                if (ROLE_CAMERA.equals(removed.role)) {
                    ObjectNode msg = objectMapper.createObjectNode();
                    msg.put("type", "camera_disconnected");
                    msg.put("fromDeviceId", removed.deviceId);
                    String payload = objectMapper.writeValueAsString(msg);
                    for (PeerSession other : room.values()) {
                        if (ROLE_VIEWER.equals(other.role)) {
                            sendText(other.session, payload);
                        }
                    }
                } else if (ROLE_VIEWER.equals(removed.role)) {
                    ObjectNode msg = objectMapper.createObjectNode();
                    msg.put("type", "viewer_disconnected");
                    msg.put("fromDeviceId", removed.deviceId);
                    String payload = objectMapper.writeValueAsString(msg);
                    for (PeerSession other : room.values()) {
                        if (ROLE_CAMERA.equals(other.role)) {
                            sendText(other.session, payload);
                        }
                    }
                }
            }
        }

        System.out.println("WebSocket Closed: " + session.getId()
                + " | role=" + removed.role + " | deviceId=" + removed.deviceId);
    }

    private void sendText(WebSocketSession session, String payload) {
        if (session == null || !session.isOpen()) return;
        synchronized (session) {
            if (!session.isOpen()) return;
            try {
                session.sendMessage(new TextMessage(payload));
            } catch (IOException e) {
                System.err.println("WebSocket send error (" + session.getId() + "): " + e.getMessage());
            }
        }
    }

    private Map<String, String> parseQueryParams(WebSocketSession session) {
        Map<String, String> params = new HashMap<>();
        if (session.getUri() == null || session.getUri().getRawQuery() == null) {
            return params;
        }
        String query = session.getUri().getRawQuery();
        for (String param : query.split("&")) {
            int idx = param.indexOf('=');
            if (idx > 0) {
                String key = URLDecoder.decode(param.substring(0, idx), StandardCharsets.UTF_8);
                String value = URLDecoder.decode(param.substring(idx + 1), StandardCharsets.UTF_8);
                params.put(key, value);
            }
        }
        return params;
    }
}


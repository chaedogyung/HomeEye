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
import java.util.regex.Pattern;

/**
 * HomeEye 실시간 WebRTC 시그널링 및 E2EE 암호화 중계 핸들러입니다.
 *
 * 보안 방어 계층:
 * 1. peerToken을 (roomId | sessionId | deviceId)로 AES-256-GCM 바인딩하여 타 계정/타 세션 토큰 재사용 차단
 * 2. WebRTC Offer/Answer SDP에서 DTLS-SRTP(a=fingerprint:sha-256) 필수 검증 및 비암호화 SDES 다운그레이드 차단
 * 3. 평문 relay_frame 전면 차단 — 오직 ECDH+AES-256-GCM 종단간 암호화(relay_frame_e2ee)만 중계
 * 4. 스트리밍 중 주기적 토큰 재검증(/api/auth/validate)으로 원격 로그아웃/만료 세션 즉시 절단
 * 5. 세션별 초당 메시지 빈도 제한(Rate Limit)으로 시그널링 플러딩 방어
 */
@Component
@RequiredArgsConstructor
public class SignalingHandler extends TextWebSocketHandler {

    private static final String ROLE_CAMERA = "CAMERA";
    private static final String ROLE_VIEWER = "VIEWER";
    private static final long REVALIDATE_INTERVAL_MS = 60_000L;
    private static final int MAX_MESSAGES_PER_SECOND = 45;
    private static final int MAX_ENCRYPTED_FRAME_B64_LEN = 420_000;
    private static final Pattern BASE64_PATTERN = Pattern.compile("^[A-Za-z0-9+/=_-]+$");

    private static final Set<String> ALLOWED_TYPES = Set.of(
            "camera_ready", "viewer_ready", "offer", "answer", "candidate",
            "ice_restart", "relay_start", "relay_stop", "e2ee_key", "relay_frame_e2ee"
    );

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
        final String peerToken; // (roomId|sessionId|deviceId) AES-256-GCM 암호화 식별자
        final String role;
        final String deviceName;
        final String jwtToken;
        final String clientIp;
        volatile long lastValidatedAt;
        long rateWindowStartMs;
        int rateWindowCount;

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
            this.lastValidatedAt = System.currentTimeMillis();
            this.rateWindowStartMs = this.lastValidatedAt;
            this.rateWindowCount = 0;
        }

        synchronized boolean allowMessage() {
            long now = System.currentTimeMillis();
            if (now - rateWindowStartMs >= 1000L) {
                rateWindowStartMs = now;
                rateWindowCount = 1;
                return true;
            }
            rateWindowCount++;
            return rateWindowCount <= MAX_MESSAGES_PER_SECOND;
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

        // 방 + 세션 + 기기 ID를 함께 묶어 AES-256-GCM 암호화 (타 세션/타 방 토큰 재사용 원천 차단)
        String peerToken = cryptoUtil.encrypt(roomId + "|" + session.getId() + "|" + deviceId);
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

        // 비정상 메시지 플러딩 차단
        if (!sender.allowMessage()) {
            return;
        }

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

        // 하트비트 + 주기적 토큰 유효성 재검증 (원격 로그아웃/만료 시 스트리밍 즉시 절단)
        if ("ping".equals(type)) {
            if (!revalidateSessionIfDue(sender)) {
                sendText(session, "{\"type\":\"session_revoked\"}");
                closeQuietly(session);
                return;
            }
            sendText(session, "{\"type\":\"pong\"}");
            return;
        }

        if (!ALLOWED_TYPES.contains(type)) {
            return;
        }

        String targetPeerToken = obj.hasNonNull("targetPeerToken") ? obj.get("targetPeerToken").asString("") : null;

        // 1. WebRTC Offer / Answer DTLS-SRTP 암호화 강제 검증 (비암호화 다운그레이드/MITM 차단)
        if ("offer".equals(type) || "answer".equals(type)) {
            if (targetPeerToken == null || targetPeerToken.isBlank() || !isValidEncryptedSdp(obj.get("sdp"))) {
                return;
            }
        }

        // 2. ECDH P-256 종단간 암호화 공개키 교환(e2ee_key) 엄격 검증
        if ("e2ee_key".equals(type)) {
            if (targetPeerToken == null || targetPeerToken.isBlank()) {
                return;
            }
            ObjectNode cleanJwk = sanitizeEcPublicJwk(obj.get("jwk"));
            if (cleanJwk == null) {
                return;
            }
            obj.set("jwk", cleanJwk);
        }

        // 3. 종단간 암호화 서버 중계 프레임(relay_frame_e2ee) 검증 — 평문 이미지 전송 완전 불가
        if ("relay_frame_e2ee".equals(type)) {
            if (!ROLE_CAMERA.equals(sender.role) || targetPeerToken == null || targetPeerToken.isBlank()) {
                return;
            }
            if (!isValidEncryptedRelayFrame(obj)) {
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
                        "SERVER_RELAY_E2EE",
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

        // targetPeerToken이 지정된 경우 서버에서 복호화하여 (방 + 세션ID + 기기ID) 정확 일치 대상에만 1:1 전달
        if (targetPeerToken != null && !targetPeerToken.isBlank()) {
            Optional<String> decryptedOpt = cryptoUtil.tryDecrypt(targetPeerToken);
            if (decryptedOpt.isEmpty()) {
                return;
            }
            String[] parts = decryptedOpt.get().split("\\|", 3);
            if (parts.length != 3 || !sender.roomId.equals(parts[0])) {
                return; // 타 방 토큰 또는 변조 토큰 차단
            }
            String targetSessionId = parts[1];
            String targetDeviceId = parts[2];

            PeerSession target = room.get(targetSessionId);
            if (target != null
                    && !target.session.getId().equals(session.getId())
                    && !sender.role.equals(target.role)
                    && targetDeviceId.equals(target.deviceId)) {
                sendText(target.session, outgoing);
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

    private boolean revalidateSessionIfDue(PeerSession peer) {
        long now = System.currentTimeMillis();
        if (now - peer.lastValidatedAt < REVALIDATE_INTERVAL_MS) {
            return true;
        }
        peer.lastValidatedAt = now;
        if (peer.jwtToken == null || peer.jwtToken.isBlank()) {
            return false;
        }
        DataApiClient.ApiResult check = dataApiClient.postAuthorized("/api/auth/validate", peer.jwtToken, null);
        return check.statusCode() != 401;
    }

    /**
     * WebRTC SDP에 DTLS-SRTP 지문(a=fingerprint:sha-256)이 반드시 존재하고
     * 취약한 구형 평문 키교환(a=crypto:)이 없는지 검증합니다.
     */
    private boolean isValidEncryptedSdp(JsonNode sdpNode) {
        if (sdpNode == null || !sdpNode.isObject()) {
            return false;
        }
        String sdpText = sdpNode.hasNonNull("sdp") ? sdpNode.get("sdp").asString("") : "";
        if (sdpText.isBlank() || sdpText.length() > 64_000) {
            return false;
        }
        String lower = sdpText.toLowerCase(Locale.ROOT);
        if (!lower.contains("a=fingerprint:sha-256 ")) {
            return false;
        }
        if (lower.contains("\na=crypto:") || lower.startsWith("a=crypto:")) {
            return false;
        }
        return true;
    }

    /**
     * ECDH P-256 공개키(JWK)의 필수 필드(kty, crv, x, y)만 추출해 위변조 필드를 제거합니다.
     */
    private ObjectNode sanitizeEcPublicJwk(JsonNode jwkNode) {
        if (jwkNode == null || !jwkNode.isObject()) {
            return null;
        }
        String kty = jwkNode.hasNonNull("kty") ? jwkNode.get("kty").asString("") : "";
        String crv = jwkNode.hasNonNull("crv") ? jwkNode.get("crv").asString("") : "";
        String x = jwkNode.hasNonNull("x") ? jwkNode.get("x").asString("") : "";
        String y = jwkNode.hasNonNull("y") ? jwkNode.get("y").asString("") : "";

        if (!"EC".equals(kty) || !"P-256".equals(crv)) {
            return null;
        }
        if (x.length() < 32 || x.length() > 128 || y.length() < 32 || y.length() > 128) {
            return null;
        }
        if (!BASE64_PATTERN.matcher(x).matches() || !BASE64_PATTERN.matcher(y).matches()) {
            return null;
        }

        ObjectNode clean = objectMapper.createObjectNode();
        clean.put("kty", "EC");
        clean.put("crv", "P-256");
        clean.put("x", x);
        clean.put("y", y);
        return clean;
    }

    /**
     * 종단간 암호화된 중계 프레임(relay_frame_e2ee) 구조 검증.
     * 서버는 암호문(ct)을 복호화할 수 없으며 형식·크기·리플레이 시퀀스 구조만 검사합니다.
     */
    private boolean isValidEncryptedRelayFrame(ObjectNode obj) {
        String iv = obj.hasNonNull("iv") ? obj.get("iv").asString("") : "";
        String ct = obj.hasNonNull("ct") ? obj.get("ct").asString("") : "";
        long seq = obj.hasNonNull("seq") ? obj.get("seq").asLong(-1L) : -1L;

        if (seq <= 0) {
            return false;
        }
        if (iv.length() < 16 || iv.length() > 32 || !BASE64_PATTERN.matcher(iv).matches()) {
            return false;
        }
        if (ct.length() < 24 || ct.length() > MAX_ENCRYPTED_FRAME_B64_LEN || !BASE64_PATTERN.matcher(ct).matches()) {
            return false;
        }
        return true;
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

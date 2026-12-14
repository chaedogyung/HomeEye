package com.homeEye.security;

import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * WebSocket 핸드셰이크 전용 1회용 단기 인증 티켓(CSWSH 및 연결 가로채기 방어) 관리자입니다.
 * - 인증된 POST /bff/webrtc/config 요청에서만 발급됩니다.
 * - 세션 ID, 계정 이메일, 기기 ID, 역할(CAMERA/VIEWER), 클라이언트 IP에 엄격히 바인딩됩니다.
 * - 30초 TTL 및 1회 소비(One-Time Use)로 재전송(Replay) 및 교차 사이트 WebSocket 하이재킹을 차단합니다.
 */
@Component
public class WsTicketManager {

    private static final long TICKET_TTL_SECONDS = 30L;
    private static final int MAX_ACTIVE_TICKETS = 2000;

    private final SecureRandom secureRandom = new SecureRandom();
    private final Map<String, TicketInfo> tickets = new ConcurrentHashMap<>();

    public record TicketInfo(
            String sessionId,
            String userEmail,
            String deviceId,
            String role,
            String clientIp,
            Instant expiresAt
    ) {
        public boolean isExpired() {
            return Instant.now().isAfter(expiresAt);
        }
    }

    public String issueTicket(String sessionId,
                              String userEmail,
                              String deviceId,
                              String role,
                              String clientIp) {
        purgeExpired();

        byte[] randomBytes = new byte[32];
        secureRandom.nextBytes(randomBytes);
        String ticket = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);

        String normalizedEmail = userEmail == null ? "" : userEmail.trim().toLowerCase(Locale.ROOT);
        String normalizedRole = role == null ? "" : role.trim().toUpperCase(Locale.ROOT);
        String normalizedIp = clientIp == null ? "" : clientIp.trim();

        tickets.put(ticket, new TicketInfo(
                sessionId,
                normalizedEmail,
                deviceId,
                normalizedRole,
                normalizedIp,
                Instant.now().plusSeconds(TICKET_TTL_SECONDS)
        ));
        return ticket;
    }

    /**
     * 티켓을 1회 소비(삭제)하면서 세션/계정/기기/역할/IP 바인딩과 만료 여부를 검증합니다.
     */
    public Optional<TicketInfo> consumeAndValidate(String ticket,
                                                   String sessionId,
                                                   String userEmail,
                                                   String deviceId,
                                                   String role,
                                                   String clientIp) {
        if (ticket == null || ticket.isBlank()) {
            return Optional.empty();
        }
        TicketInfo info = tickets.remove(ticket);
        if (info == null || info.isExpired()) {
            return Optional.empty();
        }

        String normalizedEmail = userEmail == null ? "" : userEmail.trim().toLowerCase(Locale.ROOT);
        String normalizedRole = role == null ? "" : role.trim().toUpperCase(Locale.ROOT);
        String normalizedIp = clientIp == null ? "" : clientIp.trim();

        if (!info.sessionId().equals(sessionId)
                || !info.userEmail().equals(normalizedEmail)
                || !info.deviceId().equals(deviceId)
                || !info.role().equals(normalizedRole)) {
            return Optional.empty();
        }

        // 프록시/모바일 환경에서도 동일 IP 바인딩 검증 (둘 다 값이 있을 때 불일치 시 차단)
        if (!info.clientIp().isEmpty() && !normalizedIp.isEmpty() && !info.clientIp().equals(normalizedIp)) {
            return Optional.empty();
        }

        return Optional.of(info);
    }

    private void purgeExpired() {
        if (tickets.size() < MAX_ACTIVE_TICKETS / 2) {
            Instant now = Instant.now();
            tickets.entrySet().removeIf(entry -> now.isAfter(entry.getValue().expiresAt()));
            return;
        }
        Instant now = Instant.now();
        tickets.entrySet().removeIf(entry -> now.isAfter(entry.getValue().expiresAt()));
    }
}

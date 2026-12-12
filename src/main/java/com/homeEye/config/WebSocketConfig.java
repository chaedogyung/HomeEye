package com.homeEye.config;

import com.homeEye.handler.SignalingHandler;
import com.homeEye.handler.SignalingHandshakeInterceptor;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

@Configuration
@EnableWebSocket
@RequiredArgsConstructor
public class WebSocketConfig implements WebSocketConfigurer {

    private final SignalingHandler signalingHandler;
    private final SignalingHandshakeInterceptor signalingHandshakeInterceptor;

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(signalingHandler, "/signaling")
                .addInterceptors(signalingHandshakeInterceptor)
                .setAllowedOriginPatterns("*");
    }

    /**
     * 외부망(LTE/5G/타 Wi-Fi) 환경에서 WebRTC P2P/TURN이 차단될 때
     * 서버 WebSocket 중계 폴백(relay_frame)과 대형 SDP를 안정적으로 처리하기 위한 버퍼 설정입니다.
     */
    @Bean
    public ServletServerContainerFactoryBean createWebSocketContainer() {
        ServletServerContainerFactoryBean container = new ServletServerContainerFactoryBean();
        container.setMaxTextMessageBufferSize(512 * 1024);
        container.setMaxBinaryMessageBufferSize(512 * 1024);
        container.setMaxSessionIdleTimeout(120_000L);
        return container;
    }
}


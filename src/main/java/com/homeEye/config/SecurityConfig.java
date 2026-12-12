package com.homeEye.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private static final String CSP_POLICY = String.join("; ",
            "default-src 'self'",
            "script-src 'self' https://code.jquery.com",
            "style-src 'self' 'unsafe-inline' https://fonts.googleapis.com https://cdnjs.cloudflare.com",
            "font-src 'self' https://fonts.gstatic.com https://cdnjs.cloudflare.com data:",
            "img-src 'self' data: blob:",
            "media-src 'self' blob: mediastream:",
            "connect-src 'self' ws: wss:",
            "object-src 'none'",
            "base-uri 'self'",
            "frame-ancestors 'none'"
    );

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {

        http
                // 최신 Spring Security에서는 람다식(Lambda DSL) 사용을 권장합니다.
                // 개발 편의를 위해 CSRF 보안을 비활성화 (실제 서비스 시에는 활성화 필요)
                .csrf(csrf -> csrf.disable())

                // XSS 방어를 위한 브라우저 보안 헤더(CSP, nosniff, Clickjacking 차단)
                .headers(headers -> headers
                        .contentSecurityPolicy(csp -> csp.policyDirectives(CSP_POLICY))
                        .frameOptions(frame -> frame.deny())
                        .referrerPolicy(ref -> ref.policy(ReferrerPolicyHeaderWriter.ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN))
                )

                // HTTP 요청에 대한 권한 설정 (현재 화면 서버이므로 모두 허용하고, 실제 보안은 JS와 Data 서버에서 처리)
                .authorizeHttpRequests(auth -> auth
                        .anyRequest().permitAll()
                );

        // 설정을 빌드하여 반환합니다.
        return http.build();
    }


    @Bean
    public PasswordEncoder passwordEncoder(){
        return new BCryptPasswordEncoder();
    }
}
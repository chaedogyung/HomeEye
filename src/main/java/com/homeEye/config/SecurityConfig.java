package com.homeEye.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {

        http
                // 최신 Spring Security에서는 람다식(Lambda DSL) 사용을 권장합니다.
                // 개발 편의를 위해 CSRF 보안을 비활성화 (실제 서비스 시에는 활성화 필요)
                .csrf(csrf -> csrf.disable())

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
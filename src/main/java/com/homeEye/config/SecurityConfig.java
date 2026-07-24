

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

                // HTTP 요청에 대한 권한 설정
                .authorizeHttpRequests(auth -> auth
                        // 메인 페이지, 로그인, 회원가입 처리 URL 및 정적 리소스는 누구나 접근 가능하도록 허용
                        .requestMatchers("/", "/login", "/login/process", "/signup/process", "/css/**", "/js/**", "/images/**").permitAll()

                        // 그 외의 모든 요청(카메라, 뷰어 등)은 로그인한 사용자만 접근 가능
                        .anyRequest().authenticated()
                )

                // 폼 로그인 설정 (필요시 추가)
                .formLogin(form -> form
                        .loginPage("/login")               // 커스텀 로그인 페이지 URL
                        .loginProcessingUrl("/login/process") // 로그인 처리 URL (HTML 폼의 action과 일치)
                        .defaultSuccessUrl("/")            // 로그인 성공 시 이동할 기본 페이지
                        .permitAll()
                )

                // 로그아웃 설정
                .logout(logout -> logout
                        .logoutUrl("/logout")
                        .logoutSuccessUrl("/")
                        .permitAll()
                );

        // 설정을 빌드하여 반환합니다.
        return http.build();
    }


    @Bean
    public PasswordEncoder passwordEncoder(){
        return new BCryptPasswordEncoder();
    }
}
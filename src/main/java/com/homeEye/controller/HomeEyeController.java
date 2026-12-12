package com.homeEye.controller;

import com.homeEye.security.DeviceCookieManager;
import com.homeEye.security.SessionKeys;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * HomeEye 웹 화면(Thymeleaf 뷰) 라우팅 컨트롤러.
 *
 * 역할:
 * - 메인 화면(/), 로그인 화면(/login), 카메라 송출 화면(/camera), CCTV 뷰어 화면(/viewer)을 반환한다.
 * - 보호된 화면(/camera, /viewer) 진입 시 서버 HttpSession 내 JWT/Refresh Token 존재 여부를 검사해
 *   미인증 접근을 /login으로 리다이렉트한다.
 * - 기기 식별 쿠키(HttpOnly 암호화 쿠키)가 없는 경우 자동 발급한다.
 */
@Controller
@RequiredArgsConstructor
public class HomeEyeController {

    private final DeviceCookieManager deviceCookieManager;

    /**
     * 현재 HttpSession에 유효한 인증 토큰(JWT)이 저장되어 있는지 확인한다.
     *
     * @param session 현재 요청의 서버 세션
     * @return 로그인 상태이면 true
     */
    private boolean isAuthenticated(HttpSession session) {
        if (session == null) return false;
        Object jwt = session.getAttribute(SessionKeys.JWT_TOKEN);
        return jwt instanceof String s && !s.isBlank();
    }

    /**
     * 루트 URL ("/") 접속 시 메인 홈 화면 (index.html)을 보여줍니다.
     */
    @GetMapping("/")
    public String home() {
        return "index";
    }

    /**
     * 카메라 송출 화면 (서버 세션 인증 필수)
     */
    @GetMapping("/camera")
    public String cameraMode(HttpSession session, HttpServletRequest request, HttpServletResponse response) {
        if (!isAuthenticated(session)) {
            return "redirect:/login";
        }
        deviceCookieManager.resolveOrCreateDeviceId(request, response, null);
        return "camera";
    }

    /**
     * CCTV 멀티뷰 화면 (서버 세션 인증 필수)
     */
    @GetMapping("/viewer")
    public String viewerMode(HttpSession session, HttpServletRequest request, HttpServletResponse response) {
        if (!isAuthenticated(session)) {
            return "redirect:/login";
        }
        deviceCookieManager.resolveOrCreateDeviceId(request, response, null);
        return "viewer";
    }

    /**
     * 로그인 / 회원가입 화면
     */
    @GetMapping("/login")
    public String loginPage() {
        return "login";
    }

    /**
     * 카메라 기기 추가 화면 (서버 세션 인증 필수)
     */
    @GetMapping("/add-camera")
    public String addCameraPage(HttpSession session) {
        if (!isAuthenticated(session)) {
            return "redirect:/login";
        }
        return "add-camera";
    }
}
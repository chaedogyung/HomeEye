package com.homeEye.controller;

import com.homeEye.security.SessionKeys;
import jakarta.servlet.http.HttpSession;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
public class HomeEyeController {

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
    public String cameraMode(HttpSession session) {
        if (!isAuthenticated(session)) {
            return "redirect:/login";
        }
        return "camera";
    }

    /**
     * CCTV 멀티뷰 화면 (서버 세션 인증 필수)
     */
    @GetMapping("/viewer")
    public String viewerMode(HttpSession session) {
        if (!isAuthenticated(session)) {
            return "redirect:/login";
        }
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
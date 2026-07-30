package com.homeEye.controller;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
public class HomeEyeController {

    /**
     * 루트 URL ("/") 접속 시 메인 홈 화면 (index.html)을 보여줍니다.
     */
    @GetMapping("/")
    public String home() {
        // 뷰 리졸버(View Resolver)가 src/main/resources/templates/ 폴더 내의 index.html을 찾아
        // 렌더링합니다.
        return "index";
    }

    /**
     * '카메라로 사용하기' 버튼 클릭 시 이동할 페이지
     */
    @GetMapping("/camera")
    public String cameraMode() {
        // 추후 templates/camera.html 파일을 만들어야 합니다.
        return "camera";
    }

    /**
     * 'CCTV 모니터링하기' 버튼 클릭 시 이동할 페이지
     */
    @GetMapping("/viewer")
    public String viewerMode() {
        // 추후 templates/viewer.html 파일을 만들어야 합니다.
        return "viewer";
    }

    /**
     * '계정 연동 및 설정' 버튼 클릭 시 이동할 페이지
     */
    @GetMapping("/login")
    public String loginPage() {
        // 추후 templates/login.html 파일을 만들어야 합니다.
        return "login";
    }

    /**
     * '현재 기기를 카메라로 등록' 버튼 클릭 시 이동할 기기 추가 화면
     */
    @GetMapping("/add-camera")
    public String addCameraPage() {
        return "add-camera";
    }

}
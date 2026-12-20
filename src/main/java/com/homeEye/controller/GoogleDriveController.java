package com.homeEye.controller;

import com.homeEye.security.DeviceCookieManager;
import com.homeEye.security.SessionKeys;
import com.homeEye.security.XssDecode;
import com.homeEye.service.DataApiClient;
import com.homeEye.service.GoogleDriveService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Google 로그인 사용자의 카메라 기기에서 자동 녹화된 CCTV 영상 클립을
 * 서버 측 Google Drive API(drive.file)로 안전하게 중계 업로드하는 BFF 컨트롤러입니다.
 * - 브라우저에는 Google OAuth 토큰이 절대 노출되지 않습니다.
 * - DB에 CAMERA 역할로 등록된 기기만 업로드할 수 있으며, 폴더명도 DB에 등록된 카메라 이름을 사용합니다.
 */
@Slf4j
@RestController
@RequestMapping("/bff/drive")
@RequiredArgsConstructor
public class GoogleDriveController {

    private static final long MAX_UPLOAD_BYTES = 50L * 1024L * 1024L; // 50MB
    private static final Set<String> ALLOWED_VIDEO_TYPES = Set.of(
            "video/webm",
            "video/mp4",
            "video/x-matroska"
    );

    private final GoogleDriveService googleDriveService;
    private final DataApiClient dataApiClient;
    private final DeviceCookieManager deviceCookieManager;

    @Value("${homeeye.drive.segment-seconds:60}")
    private int driveSegmentSeconds;

    @PostMapping("/status")
    public ResponseEntity<Map<String, Object>> getDriveStatus(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (getSessionString(session, SessionKeys.JWT_TOKEN) == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("authenticated", false));
        }

        boolean googleLogin = "GOOGLE".equals(session.getAttribute(SessionKeys.LOGIN_PROVIDER));
        boolean driveReady = googleDriveService.isDriveReady(session);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("authenticated", true);
        body.put("googleLogin", googleLogin);
        body.put("driveReady", driveReady);
        body.put("segmentSeconds", resolveSegmentSeconds());
        return ResponseEntity.ok(body);
    }

    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> uploadRecording(
            @RequestParam("file") MultipartFile file,
            HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        String jwtToken = getSessionString(session, SessionKeys.JWT_TOKEN);
        if (jwtToken == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .body(Map.of("code", "UNAUTHORIZED", "message", "로그인이 필요합니다."));
        }

        if (!googleDriveService.isDriveReady(session)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("code", "DRIVE_AUTH_REQUIRED", "message", "Google Drive 저장 권한이 필요합니다."));
        }

        String myDeviceId = deviceCookieManager.resolveDeviceId(request).orElse(null);
        if (myDeviceId == null || myDeviceId.isBlank()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("code", "UNREGISTERED_DEVICE", "message", "등록되지 않은 기기입니다."));
        }

        Optional<DataApiClient.RegisteredDeviceInfo> registeredOpt =
                dataApiClient.fetchRegisteredDevice(jwtToken, myDeviceId);
        if (registeredOpt.isEmpty() || !"CAMERA".equalsIgnoreCase(registeredOpt.get().deviceRole())) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("code", "CAMERA_ONLY", "message", "카메라로 등록된 기기에서만 녹화 영상을 저장할 수 있습니다."));
        }

        if (file == null || file.isEmpty()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("code", "EMPTY_FILE", "message", "업로드할 영상 파일이 비어 있습니다."));
        }
        if (file.getSize() > MAX_UPLOAD_BYTES) {
            return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE)
                    .body(Map.of("code", "FILE_TOO_LARGE", "message", "영상 파일 크기가 제한(50MB)을 초과했습니다."));
        }

        String contentType = file.getContentType();
        String baseMimeType = (contentType != null && !contentType.isBlank())
                ? contentType.split(";")[0].trim().toLowerCase(Locale.ROOT)
                : "video/webm";
        if (!ALLOWED_VIDEO_TYPES.contains(baseMimeType)) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("code", "UNSUPPORTED_MEDIA", "message", "지원하지 않는 영상 형식입니다."));
        }

        String cameraName = XssDecode.decodeSafe(registeredOpt.get().deviceName());
        if (cameraName == null || cameraName.isBlank()) {
            cameraName = "카메라";
        }
        String userEmail = getSessionString(session, SessionKeys.USER_EMAIL);

        try {
            byte[] videoBytes = file.getBytes();
            GoogleDriveService.UploadResult result = googleDriveService.uploadCameraRecording(
                    session,
                    userEmail,
                    cameraName,
                    baseMimeType,
                    videoBytes
            );

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("saved", true);
            body.put("fileName", result.fileName());
            body.put("folderPath", result.folderPath());
            return ResponseEntity.ok(body);
        } catch (GoogleDriveService.DriveAuthRequiredException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("code", "DRIVE_AUTH_REQUIRED", "message", e.getMessage()));
        } catch (Exception e) {
            log.warn("Google Drive recording upload failed: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(Map.of("code", "UPLOAD_FAILED", "message", "Google Drive 업로드 중 오류가 발생했습니다."));
        }
    }

    private int resolveSegmentSeconds() {
        return Math.max(15, Math.min(300, driveSegmentSeconds));
    }

    private String getSessionString(HttpSession session, String key) {
        if (session == null) {
            return null;
        }
        Object val = session.getAttribute(key);
        return (val instanceof String s && !s.isBlank()) ? s : null;
    }
}
